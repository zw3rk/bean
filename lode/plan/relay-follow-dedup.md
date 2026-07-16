---
type: Plan
title: "Relay/sentry/node follow-path dedup — tech-debt backlog (#58)"
---

# Relay/sentry/node follow-path dedup — tech-debt backlog (#58)

A grounded reuse audit (during the light-relay build, #58) of the three+ "follow an upstream over
N2N" code paths. **The serve side is genuinely well-shared; the follow side is where duplication
concentrated.** This doc records the findings + ranked extraction candidates so nothing is lost.

> **Status (2026-06-30):** the **relay-side** of candidate #1 has LANDED (commits on `light-relay`:
> `0c977…` engine seam, `659433…` shell dedup). The **node-side** unification (migrating the
> consensus-critical `NodeFollower` onto the same engine) stays **OWNER-GATED** behind the
> replay/soak gate. See *§Landed* below for the seam the rest of the dedup now builds on.

## What is already well-shared (do NOT re-do)

- **`RelayServer`** (`network-protocols/.../relay/RelayServer.java`) — the hardened inbound accept
  loop (conn caps, per-IP cap, slow-loris timeouts, violation logging) is used by **both** the relay
  (`RelayService.java`) and the sentry (`SentryInbound.java`). It was consciously lifted into
  `network-protocols` and parameterized (`perPeerReader`, `onPeerConnected/Disconnected`, injected
  `TxConsumer`, `servePeerSharing`) to be shared.
- Every per-protocol client/server (`Handshake`/`ChainSync`/`BlockFetch`/`KeepAlive`/`TxSubmission2`/
  `PeerSharing`), `Mux`, and the `ChainReader` / `TxConsumer` / `TxProvider` seams — single-sourced.
- `LoggingChainReader`, the `peerselection` framework (`PeerSelectionLoop`/`ConnectionManager`/
  `MutablePeerMetrics`), `KeepAliveRtt`, and the `ChainDb.Block` value type — reused, not forked.

## Landed: the relay-side N2nFollowEngine extraction (#58 W2.3)

The forked follow loop was split into a shared **engine** + a shared **dial shell** + a shared
**keepalive runner**, with the relay's three shells reduced to thin wrappers. The only variable
parts are now a **sink** and a small **policy**:

| Component | Location | Role |
|---|---|---|
| `FollowSink` | `node-app/.../node/follow/FollowSink.java` | the write/resume surface the engine drives (`addBlock`/`addHeader`/`rollbackTo`/`tip`/`headerCount`/`recentCheckpoints`). `WindowedChainReader` implements it as-is. |
| `FollowPolicy` | `node-app/.../node/follow/FollowPolicy.java` | the two varying knobs: `hotWindowBlocks` (#32 hot/cold body split) + `sharedWindow` (swarm no-intersection policy). `ingress()` / `swarm(n)` factories. |
| `N2nFollowEngine` | `node-app/.../node/follow/N2nFollowEngine.java` | the pipelined-ChainSync → batched-BlockFetch → sink loop — the **load-bearing AwaitReply accounting**, the resume ladder, the hot/cold split, the shared-window skip/catch-up policy, `unwrap`, `flushBatch`. The constants (`PIPELINE_DEPTH=100`, `FETCH_BATCH_BLOCKS=32`, `BLOCK_FETCH_ATTEMPTS=3`, `CHECKPOINT_LADDER=16`) live here. |
| `FollowSession.followOnce` + `FollowDial` | `node-app/.../node/follow/` | ONE initiator connection's worth of follow: dial → initiator handshake → keepalive vthread → optional tx-forward → `N2nFollowEngine.run`. `FollowDial` carries (magic, handshakeTimeout, keepAliveCookie, initialProbe). |
| `KeepAliveRunner` | `network-protocols/.../keepalive/KeepAliveRunner.java` | the periodic prober the three shells hand-rolled; a safe superset (post-sleep re-check + the `&& accepting` guard supplied as the condition). |

The three relay follow shells now are:

- **`RelayFollower.follow`** (Path A, producer-follow ingress) — reconnect loop + backoff around
  `FollowSession.followOnce(..., FollowPolicy.ingress(), txForward, ..)`. `syncInto` (both overloads)
  + `unwrap` are retained as thin shims over the engine for its callers/tests.
- **`RelaySwarm.startFollower`** (Path C, swarm peer-follow) — membership-guarded reconnect loop
  around `FollowSession.followOnce(..., FollowPolicy.swarm(HOT_WINDOW_BLOCKS), null, ..)`.
- **`RelayUpstreamListener.serve`** (Path D, accept + auth) — keeps its bespoke accept +
  `HandshakeServer.respond` + `RelayAuth.challengeAndVerify` bring-up (a genuinely different
  inversion) but drops its keepalive copy for `KeepAliveRunner` and follows via the `syncInto` shim.

Behavior-preserving by construction (the engine body moved verbatim; the shells pass the same
cookies / hot-window / sharedWindow / auth). Pinned green by the full relay suite + `RelayFollowerTest`
(6) + `RelaySwarmTest` + `NonArchivalBackfillSwarmIT` (4, incl. catch-up) + `RelayUpstreamListenerTest`
+ `RelayUpstreamClientTest` + `Regression_32/33/58/159`.

### Phasing (this slice = 0–3; the rest deferred/gated)

0. refresh this doc · 1. engine seam (`FollowSink`/`FollowPolicy`/`N2nFollowEngine`) · 2. shell dedup
(`FollowSession`/`KeepAliveRunner`, migrate A/C/D) · 3. validate + deploy + deterministic probe.
**4 (OWNER-GATED): `NodeFollower` → engine** · 5: `MultiPeerFollower` per-peer primitive · 6:
`FromGenesisSync` pipeline-math align · 7: sentry retire. (4–7 below.)

## Remaining extraction candidates (ranked by payoff)

### 1. `NodeFollower` onto `N2nFollowEngine`  *(highest remaining; OWNER-GATED — Phase 4)*

The relay-side is done. What remains is the headline win: the full node's follow loop
(`NodeFollower.follow`, pipeline `:~297-377`, `flushBatch`, same `target = max(1, min(PIPELINE_DEPTH,
tip - received))` + the same AwaitReply invariant) is still a **fork** of the engine. To collapse it,
build a `ChainDbFollowSink` adapter (validate CONS-1/2/3 → `ChainDb.addBlock` → `BlockSink.applyBlock`
→ mempool; `rollbackTo` rolls both stores) and a resume strategy for the ledger-aware `resumeStart`,
then run `N2nFollowEngine.run` in place of the hand-maintained loop. **Why gated:** it rewrites a
consensus-critical, battle-tested path, so it must land behind the replay/soak gate (the
synthetic-soak discipline), not as a casual refactor. Likely the moment to promote `node.follow` from
`node-app` down into `network-protocols` (needs a network-native block type or a storage dep edge —
decide then). Folds in #5's node copy.

### 2. The sentry's TWO capture loops are near-verbatim  *(sentry-scoped — Phase 7)*

`SentryFollower.followChain` and `CapturePeerConnection.followChain` are the same loop (so are
`peerTip`/`emitHeaderSeen`/`emitRollback`/`fetchAndEmitBody`/`periodicKeepAlive`);
`CapturePeerConnection` labels itself *"lifted from SentryFollower"*. Since `PeerSelectionOutbound` is
the replacement for the hand-rolled `PeerPool`+`SentryFollower` path, `SentryFollower` is
dead-code-in-waiting. **Cheap win:** retire `SentryFollower` once the framework path is proven, or
factor a `CaptureFollow` over the now-shared `KeepAliveRunner`. Separate module (sentry-protocol).

### 3. Shared await-change `VersionGate`  *(low risk)*

The monotone-version + `wait`/`notifyAll` "await change" idiom is hand-written 4×: `ChainDb.awaitTipChange`,
`WindowedChainReader.awaitTipChange`, `RelayTxForwarder.awaitChange`, `Mempool.awaitChange`. A tiny
`VersionGate` utility absorbs all four. Touches `storage` + `ledger-conway`, so a small cross-module
change — standalone.

### 4. `TxProvider.entriesFrom` snapshot-paging  *(OBSOLETE — the two impls diverged)*

**No longer extractable (RELAY-10 re-triage, 2026-07-16).** The two `entriesFrom` bodies are no
longer the same loop, so a shared default method on `TxProvider` can no longer absorb both:

- `MempoolTxProvider.entriesFrom` (`node-app/.../relay/MempoolTxProvider.java:~90`) is **txid-dedup
  + validation-gated**: it *intentionally ignores* `fromIndex` (de-duplicating by txid via an
  `announced` retain-set so a mempool drain cannot skip a freshly-submitted tx — DIFF-7/#127/#186),
  and withholds relayed txs while the mempool is relaxed (relaxed-local-only). Stateful and
  policy-bearing.
- `RelayTxForwarder.entriesFrom` (`node-app/.../relay/RelayTxForwarder.java:~130`) is **plain
  positional paging** — `for (int i = fromIndex; i < snapshot.size() && out.size() < max; i++)`,
  honouring `fromIndex`, no dedup, no validation.

One honours the cursor and the other deliberately discards it; one is validation/dedup-gated and the
other is not. A shared default would have to smuggle both policies behind a flag — more coupling than
the ~5 duplicated positional lines it would remove. Leave both as-is.

### 5. `periodicKeepAlive` copy-pasted  *(relay 3 copies DONE; node/sentry/from-genesis remain)*

The relay's three copies now share `KeepAliveRunner` (Phase 2). `NodeFollower`, `SentryFollower`,
`CapturePeerConnection`, `FromGenesisSync` (+ inline in `MultiPeerFollower`) still hand-roll it; they
adopt `KeepAliveRunner` as their respective phases land (it lives in `network-protocols`, so they
already can).

> **RELAY-10 note (2026-07-16): `FromGenesisSync` cannot swap onto `KeepAliveRunner` as a mechanical
> dedup — DEFERRED.** `FromGenesisSync.keepAliveLoop` probes **immediately at t=0** (cookie 0 before
> the first sleep), a behavior `KeepAliveRunner.runPeriodic` deliberately lacks (it sleeps *before*
> the first probe, re-checking `running` after). The immediate first probe is not incidental: it is a
> fix for a real RCA (2026-06-22 — a 20 s-late first probe leaves a fresh connection looking idle to
> the peer during its opening window) and is **pinned by a test**
> (`FromGenesisSyncTest.keepAliveProbesImmediatelyNotAfterTheInterval`). Swapping directly would
> reintroduce that bug and fail the test. A faithful adoption needs an *immediate-first-probe* variant
> added to `KeepAliveRunner` (so the sentry's `periodicKeepAlive`, which follows the same convention,
> can share it too) — a change to `network-protocols`' shared prober, best done as part of the §5
> node/sentry keepalive unification, not as a one-off from-genesis edit. See the Deferred section.

### 6. `WindowedChainReader` vs `ChainDb`'s volatile fragment  *(documented; mostly wontfix)*

`WindowedChainReader` re-implements `ChainDb`'s recent fragment (deque + by-hash + by-number,
link-checked append, FIFO eviction, `tipVersion`/`notifyAll`, `recentCheckpoints`). The relay's
header/body **split** genuinely differs (all headers in RAM at k+margin, bodies in a separate
`BodyStore` that can be off-heap/disk) from `ChainDb.recent` (headers+bodies in RAM for the volatile
k). The defensible shared move is to factor the volatile-ring into `storage` and have both sit on it;
the body store stays relay-specific. Lower priority than #1.

## Deferred (with rationale) — RELAY-10 cheap-win sweep (2026-07-16)

The RELAY-10 sweep landed the two genuinely mechanical, behavior-preserving wins — the shared `/64`
per-source cap key (`RelayServer.ipCapKey`, now `public static`, delegated to by
`RelayUpstreamListener.sourceCapKey`; only the key derivation is shared, each caller keeps its own cap
count/limit and map) and re-triaging §4 as obsolete. The larger candidates were **explicitly
deferred**, not forgotten; each needs more than a mechanical edit:

- **#1 `NodeFollower` → `N2nFollowEngine` (OWNER-GATED, Phase 4).** Consensus-critical: it rewrites a
  battle-tested forge/follow path, so per CLAUDE.md it must land behind a replay/soak gate (the
  synthetic-soak discipline), not a casual refactor. It also needs a new `ChainDbFollowSink` adapter
  (validate CONS-1/2/3 → `ChainDb.addBlock` → `BlockSink.applyBlock` → mempool; `rollbackTo` rolls
  both stores) plus a ledger-aware resume strategy — real design work, not a swap. Folds in the node
  copy of §5.
  - **Item "(b)" reanchor / `startFollower` fork dedup** folds into #1 (same engine seam). There is
    **no bug pressure** to force it: the RELAY-2 correctness issue it was once coupled to is
    **already fixed** (`479d946ee`), so it stays a pure structural dedup gated on the same Phase-4
    soak.
- **#2 `SentryFollower` dead-code retirement (sentry-scoped).** `SentryFollower` is
  dead-code-*in-waiting*: it is only safe to retire once `PeerSelectionOutbound` (its framework
  replacement) is **proven** to fully cover the hand-rolled `PeerPool`+`SentryFollower` path.
  Retiring it before that proof risks removing a still-live fallback. Sentry-module-scoped and
  outside this relay-focused sweep.
- **#3 `VersionGate` extraction (cross-module placement friction).** The 4 hand-rolled await-change
  sites span **storage** (`ChainDb`, `WindowedChainReader`), **ledger-conway** (`Mempool`), and
  **node-app** (`RelayTxForwarder`) — whose only common downstream module is `cbor`. A shared
  `VersionGate` utility therefore has **no natural home** without introducing a new commons/util
  module (or overloading `cbor` with an unrelated concurrency primitive). That module-placement
  decision makes it a dedicated REUSE task, not a cheap win.
- **§5 `FromGenesisSync` keepalive → `KeepAliveRunner`.** Deferred — the hand-rolled loop has an
  *immediate-first-probe* semantic (RCA 2026-06-22, test-pinned) that `KeepAliveRunner` lacks; a
  direct swap would reintroduce a fixed bug. Needs an immediate-first-probe variant added to the
  shared prober (a `network-protocols` change), best folded into the node/sentry keepalive
  unification. Full detail in §5 above.

## Body-store follow-ups (from the #58 cleanup)

- **Literal mmap.** `DiskBodyStore` uses positional `FileChannel` reads + the OS page cache. A literal
  `MemorySegment` mmap of the sealed segments (as the LSM does, ADR-0022) is a possible read-path
  optimization; not yet warranted.
- **Upstream-refetch alternative.** The `WindowedChainReader.BodyFetcher` hook is the *no-disk* way to
  bound body RAM; it needs a thread-safe upstream fetch (a dedicated BlockFetch connection) — deferred.
- **2-tier body cache.** A small RAM LRU in front of `DiskBodyStore` would save repeated page-cache
  reads of the hot tip under heavy fan-out. Optimization, not needed for correctness.
