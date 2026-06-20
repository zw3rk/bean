---
type: Research
title: "Sentry stack — critical code review (findings + fixes)"
---

# Sentry stack — critical code review

_Review snapshot, 2026-06-20._ A read-through of the whole sentry/coordinator code and logic:
the dedup core (`CapturePolicy`, `BodyCaptureCoordinator`, `CapturingTxConsumer`,
`HttpCoordinatorClient`, `SeenCache`), both coordinators (JDK `CoordinatorServer` /
`LocalFsBodyStore` / `KnownBloomCache` and the CF Worker + `BloomDO`), the agent (`SentryAgent`), the
follower (`SentryFollower`), and the central `IngestServer`. Findings are unfixed as of this snapshot
— see [§priority](#priority-order). Cost/scaling of the bloom rebuild is covered separately in
[coordinator-bloom-cost.md](coordinator-bloom-cost.md).

## What's solid (the design holds up)

- **Non-contaminating capture seam** — there is no code path from a captured tx back onto the wire
  (no mempool, no provider in `CapturingTxConsumer`/`SentryFollower`); a captured tx physically
  cannot be re-emitted.
- **Bloom-as-pre-filter / claim-as-authority invariant** — a bloom hit skips the fetch; a miss falls
  through to `claim`, which is authoritative (`R2.head` / DO / store). So a *stale or lossy* bloom
  only ever costs an extra claim — never a lost or double-stored body. This is what makes the whole
  thing robust to staleness and partial failure.
- **Capture decoupled from upload** — the spool absorbs collector/coordinator outages; capture never
  blocks (design §6.2).
- **Byte-identical wire JDK↔TS** (cross-checked) and the **flat-cost DO bloom**.
- Defensive `byte[]` cloning, bounded caches, virtual-thread per mini-protocol.

## Correctness

### C1 — Ingest can silently lose a batch's events on a flush failure _(moderate)_ — ✅ FIXED (2026-06-20)
> Fixed: `IngestServer` now accepts → `flush()` → `dedup.record()` (was: record before flush).
> `EventIdDedup.firstSight` split into `contains` (check) + `record` (mark-after-flush); intra-batch
> dups handled via a per-batch set. Regression: `Regression_C1_ingest_flush_before_dedup`.

`IngestServer.handleBatch` orders `dedup.firstSight(eventId)` → `metadata.accept(event)` → (after the
loop) `metadata.flush()`. `firstSight` records the id as *seen* **before** `flush()` makes it durable.
If `flush()` throws (disk full) or any later record in the batch throws, the reply is 503 and the edge
retries — but those ids are now "seen", get deduped on retry, and are **never written**. This
contradicts the method's own contract ("makes the metadata durable *before* replying 200").
**Fix:** commit the dedup only *after* a successful flush (flush-then-mark), or make accept+flush+mark
atomic per batch.

### C2 — The incremental-bloom fix is CF-only; the JDK coordinator still does an O(N) full walk _(parity gap)_
`KnownBloomCache.rebuild()` (used by the intelligence-box `CoordinatorMain` on a timer) walks the
entire `BodyStore` every cycle. No dollar cost (local FS, not paid R2 LISTs), but the same **fixed-`m`
FPR saturation** and walk-time-at-scale we engineered away on Cloudflare (see the cost doc, Approach
C). If the JDK twin is ever a mainnet-scale production path, it needs the same incremental update (or
a rolling window).

## Resource / availability

### R1 — Body queue bounded by count, not bytes — OOM risk on the 256 MB VM _(moderate for small VMs)_ — ✅ FIXED (2026-06-20)
> Fixed: `BodyCaptureCoordinator` now also bounds the queue by **total bytes** (drop-oldest by bytes;
> `queuedBytes()` exposed). `SentryAgent` sizes the budget at ~25% of the heap (`-Xmx/4`, 8 MiB floor),
> so it auto-scales 256↔512 MB. Test: `boundsTheQueueByBytesDroppingOldest`.

`SentryAgent` hardcodes `new BodyCaptureCoordinator(client, 8192, 256)`. Block bodies are ~90 KB
(mainnet larger), so 8192 entries is a **~700 MB worst-case heap**, reachable during a coordinator
outage with `-Xmx96m`. Drop-oldest caps the *count*, not the *bytes*. **Fix:** bound the queue by
total bytes, or scale the capacity to the VM / `-Xmx`.

### R2 — JDK `CoordinatorServer` has no request-body size limit _(DoS if exposed)_ — ✅ FIXED (2026-06-20)
`handleClaim`/`handlePut` called `ex.getRequestBody().readAllBytes()` unbounded.
> Fixed: `CoordinatorConfig.maxBodyBytes` (default 16 MiB) + a bounded `readBody` on both routes →
> 413 over the cap. Test: `CoordinatorServerTest.oversizedBodyIsRejected`.

### R3 — No peer rotation; followers retry dead peers forever _(long-running fleet quality)_ — ✅ FIXED (2026-06-20)
> Fixed: `SentryFollower.follow()` abandons a peer after `MAX_CONSECUTIVE_FAILURES` (5) consecutive
> connect/handshake failures (reset on a successful handshake), emitting `peer_abandoned` and
> returning; `SentryAgent`'s `activeFollowers` is now an `AtomicInteger` decremented in a `finally`,
> so the governor reclaims the slot and rotates in a discovered peer. Test:
> `SentryFollowerReconnectTest.abandonsADeadPeerInsteadOfRetryingForever`.

`SentryFollower.follow()` reconnects with backoff *indefinitely*, and `SentryAgent.governorLoop` never
decrements `activeFollowers`. A permanently-dead seed peer therefore **holds a follow slot forever**,
and the live-follow count decays while the governor believes it is at target. **Fix:** cap reconnects
per peer → release the slot → let the governor substitute a PeerSharing-discovered peer.

## Security _(low severity, but real)_

### S1 — Non-constant-time secret comparison — ✅ FIXED (2026-06-20)
`CoordinatorServer.bearerOk` + the capability check, `IngestServer.authorized`, and the CF Worker
compared tokens with ordinary `equals`/`!==`.
> Fixed: JDK uses `MessageDigest.isEqual` (constant-time) for the bearer + the PUT capability; the
> Worker uses a `safeEqual` that XOR-accumulates over the SHA-256 digests of both sides (portable,
> length-agnostic, constant-time). Behaviour unchanged (covered by the existing 401/403 tests; live
> smoke still green).

### S2 — Empty token = fully open — ✅ FIXED (2026-06-20)
Every server treated an empty `authToken` as "no auth".
> Fixed: both `CoordinatorServer.start()` and the `IngestServer` constructor **refuse to start on a
> non-loopback bind with no token** (loopback behind caddy/mTLS stays open, the intended pattern).
> Tests: `CoordinatorServerTest.refusesToStartUnauthenticatedOnNonLoopback`,
> `IngestServerTest.refusesUnauthenticatedNonLoopback`.

## Performance _(minor)_

- **P1** — `SeenCache` keys on a freshly-allocated 64-char **hex String per announcement** under one
  global `synchronized` lock: allocation + contention on the hottest path. Key on wrapped bytes / a
  long hash; stripe the lock.
- **P2** — `CapturingTxConsumer`/`SentryFollower` call `MessageDigest.getInstance("SHA-256")` **per
  body** instead of reusing a thread-local digest.
- **P3** — Block bodies aren't bloom-pre-filtered before fetch (only locally deduped + claim-gated at
  upload), so each sentry fetches each block once. By-design and low-volume, but noted.

## Priority order

1. **C1** (event data loss) — before depending on zero-loss collection.
2. **R2 + S1 + S2** — before exposing the coordinator/ingest to the internet.
3. **R1** — before trusting the 256 MB VM under real (mainnet) block volume.
4. **R3** — before a long-running fleet.
5. **C2 / P\*** — before mainnet-scale, as throughput/FPR start to matter.
