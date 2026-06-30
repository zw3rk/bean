---
type: Plan
title: "bean-index: the road to 100k req/s"
---

<!--
Apache-2.0; Moritz Angermann <moritz@zw3rk.com>, zw3rk pte. ltd.
Scaling roadmap for the bean-index query server + detailed plan for the
concurrent-read change (step 1). Companion prototype: branch
feat/concurrent-index-reads.
-->

# bean-index — scaling to 100k req/s

Status: **plan + prototype**. The prototype for Step 1 lives on `feat/concurrent-index-reads`.

## Goal & honest framing

Serve ~**100,000 read req/s smoothly** across the query surfaces (Kupo HTTP,
Ogmios HTTP+WS, UtxoRPC, Rich). 100k of *real* address/asset queries — each a
secondary-index scan plus `2N` random point reads — is a **fleet** number, not a
single-process number. The realistic shape:

- A single node, once the read path is unlocked, lands in the **tens of
  thousands** req/s (transport- and CPU-bound).
- **100k smoothly requires both** concurrent reads **and** horizontal read
  replicas + hot-key caching.

## Current architecture (one-paragraph recap)

All five surfaces are virtual-thread-per-task over the JDK `HttpServer` (the
Ogmios WS firehose is a hand-rolled raw socket). Every index-backed read runs
under `synchronized(index)` on a single shared `index` object — the **same
monitor** held by the single follow-thread writer (`IndexIngestor.ingest`) and by
`RocksDbIndex.close()`. Projection reads (`/pools`, `/gov/*`, `/dex/*`) are
already lock-free. Block bytes come from a separate store (`ImmutableDb` / bounded
in-mem window). Backends: `snapshot`=`InMemoryIndex` (on-heap), `lsm`=off-heap
base + on-heap overlay, `rocksdb`=native JNI.

## The roadmap (smallest-change-first)

| Step | Change | Removes | Effort |
|---|---|---|---|
| **1** | **Concurrent reads** — replace the global read monitor with a read/write lock (readers share; writer + close exclusive) | the one-core serialization cap (~2–10k req/s) → core-scaled reads | **this doc / prototype** |
| 1b | RocksDB lock-free reads (MVCC snapshot / optimistic) | read-lock CAS contention at high core counts | follow-on |
| 2 | Incremental leaderboard cache for all backends; stop per-block full-scan rebuilds under the lock | a periodic global stall + `/tokens` tail-latency cliff | small |
| 3 | Replace JDK `com.sun.net.httpserver` with HTTP/2 + keep-alive; real gRPC/Netty for UtxoRPC; large accept backlog | the transport ceiling (HTTP/1.1, reference-grade) | medium |
| 4 | Horizontal scale-out — RocksDB **secondary** read replicas (or replicated LSM base) behind an LB; hot-key response cache; writer node separate | single-process ceiling | medium-large |
| 5 | Trim per-request allocation (reusable key buffers, streamed JSON, primitive coin paths) | GC-driven p99 at target RPS | small-medium |

Step 1 is the prerequisite for everything else: until reads run concurrently,
adding cores, a faster transport, or replicas does nothing for a single node.

---

# Step 1 — Concurrent reads (detailed plan)

## 1.1 Problem

`KupoHttpServer.readIndex` / `RichHttpServer.readIndex` (and `UtxoRpcService`,
`OgmiosRpc.handleRequest`) each do `synchronized(index)`; the native `db.get` /
iterator / HashMap lookup + decode + sort runs **inside** that monitor, and the
same monitor is the writer's (`IndexIngestor.ingest`, `synchronized(index)`) and
`close()`'s. Result: **all reads across all surfaces serialize onto one core** —
throughput ≈ `1 / (mean critical-section time)` regardless of core count.

## 1.2 Per-backend safety analysis (why the monitor exists, and what replaces it)

| Backend | Read thread-safety without a lock | Needs a read lock? |
|---|---|---|
| `RocksDbIndex` (native) | `Get`/iterators are natively thread-safe | Only for the **close guard** (don't free handles mid-read). Data needs no lock. |
| `InMemoryIndex` (plain `HashMap`) | **Unsafe** with a concurrent writer (rehash can corrupt/loop a reader) — documented at `InMemoryIndex.java:56` | Yes — a **shared read lock** that excludes the writer. |
| `LayeredLsmIndex` (off-heap base + on-heap overlay) | base (mmap) is safe; **overlay** is a `HashMap` reassigned in `clearOverlay` | Yes — same as InMemory; plus make `overlay` `volatile`. |
| `OffHeapIndex` (read-only mmap) | thread-safe | No (it's the immutable base). |

**Key invariant that makes a single `ReadWriteLock` correct for all backends:**
multiple concurrent readers of a `HashMap` are safe **iff no writer runs
concurrently**. A `ReadWriteLock` guarantees exactly that — readers share the read
lock; the writer (and `close`, and `clearOverlay`) take the exclusive write lock.
So one uniform lock is correct everywhere and unlocks N-way concurrent reads,
blocking them only briefly during a block apply (~every 20 s) or close.

## 1.3 Design (prototype mechanism)

Replace the ad-hoc `synchronized(index)` with an explicit read/write discipline
on the **live index** (the object the servers and ingestor already share):

```java
// on the read interface (callable by every read surface)
<T> T read(Supplier<T> read);     // acquires the shared read lock
// on the write interface (LiveIndex)
void write(Runnable mutate);      // acquires the exclusive write lock
```

backed by a single `ReentrantReadWriteLock` per live index. Wiring:

- `readIndex(...)` helpers + `UtxoRpcService` + `OgmiosRpc.handleRequest` →
  `index.read(() -> …)`.
- `IndexIngestor.ingest` → `index.write(() -> apply/rollback…)`.
- **`close()` must take the write lock** (excludes all in-flight readers before
  freeing) — this is what preserves the **#4 use-after-close SIGSEGV fix** once
  readers no longer take the old `synchronized(this)` monitor. Keep the
  `volatile closed` + `ensureOpen()` fast-fail for any post-close read.
- `LayeredLsmIndex.overlay` → `volatile` (publication safety on the
  `clearOverlay` swap, which already runs under the write lock via rollback).

**Lock-ordering / reentrancy (must hold):**
- Reads acquire only the read lock; they never upgrade to a write
  (`ReentrantReadWriteLock` upgrade = deadlock). The writer's internal reads (undo
  capture) run while holding the write lock and call raw index methods directly,
  **not** `read()` — so no read-lock acquisition nests inside the write lock. ✔
- The RocksDB leaderboard cache uses `synchronized(this)` (DCL build). A reader
  holds `readLock → monitor(this)`; the writer's `invalidateLeaderboardCache`
  only nulls volatile fields (no `monitor(this)`), and runs under the write lock
  which excludes readers — so build and invalidate never overlap, and there is no
  `monitor→readLock` cycle. ✔

## 1.4 Work packages

- **WP-1 (lock API):** add `read`/`write` + the `ReentrantReadWriteLock` to the
  live-index interface/impls (or a single `IndexAccess` guard if the exhaustive
  call-site map shows interface churn is large). Decision recorded after the map.
- **WP-2 (wire reads):** convert all read sites (`KupoHttpServer:187`,
  `RichHttpServer:302`, `UtxoRpcService:73/93/100/107`, `OgmiosRpc:88`, and any
  other found by the map) to `read(...)`.
- **WP-3 (wire writer):** `IndexIngestor.ingest:45` → `write(...)`; confirm the
  offline backfill path also routes through it (or runs before servers bind).
- **WP-4 (close):** `close()` paths take the write lock; keep `ensureOpen`.
- **WP-5 (overlay):** `LayeredLsmIndex.overlay` volatile.
- **WP-6 (tests):** §1.5.
- **WP-7 (benchmark):** §1.6.

## 1.5 Test strategy (TDD, +/- + regression)

- **(+) Concurrent reads overlap.** Two reader threads, each parking inside the
  read section on a `CountDownLatch`; assert both are inside simultaneously
  (impossible under the old exclusive monitor) → proves concurrency.
- **(+) Read correctness / equivalence.** All existing unit + cross-backend
  equivalence tests still pass under the new lock (behavior preserved).
- **(−) Writer excludes readers.** While a `write(...)` is held (blocked on a
  latch), a `read(...)` must not proceed until the write releases.
- **(regression) Read during close is safe.** A read concurrent with `close()`
  must either be excluded (write lock) or fail fast (`IllegalStateException` via
  `ensureOpen`) — never touch freed memory. Guards the #4 SIGSEGV class under the
  new model. (The reproducing concurrent-close test the #4 review noted was
  missing is added here.)

Every bug found during implementation/review gets its own +/- and a regression
test before the fix.

## 1.6 Benchmark — results

`ConcurrentReadBenchmark` (in-memory backend, 4000 addresses, 8 lookups per op,
fixed-window throughput): read throughput under the old `synchronized(index)`
monitor vs the new `IndexLock` read lock, on an 8-core box.

| threads | old monitor (op/s) | read lock (op/s) | speedup |
|--------:|-------------------:|-----------------:|--------:|
| 1 | 612,606 | 598,140 | 0.98× |
| 2 | 496,489 | 1,210,079 | 2.44× |
| 4 | 563,203 | 2,066,272 | 3.67× |
| 8 | 491,170 | 2,467,328 | **5.02×** |

Reading: the old monitor is **flat** (~0.5 M op/s, *degrading* slightly under
contention) — it serializes every read onto one core. The read lock **scales**
to ~5× at 8 cores, with negligible single-thread overhead (0.98× at 1 thread).
Scaling is sub-linear (5× on 8 cores) because `ReentrantReadWriteLock`'s read
lock still CASes a shared counter — the motivation for the Step-1b StampedLock
optimistic / RocksDB-MVCC refinement (§1.7), which removes that shared write
entirely on the read path.

## 1.7 Step 1b (lock-free reads) — investigated, **recommend defer**

The idea was to drop the shared read lock on the read path (RocksDB MVCC snapshot
or `StampedLock` optimistic read) to remove its CAS/cache-line contention at high
core counts. We measured and analyzed it; the evidence says it is **not worth the
risk**:

- **Measurement** (`ConcurrentReadBenchmark`, in-memory backend, 8 cores) — read
  throughput vs the no-lock theoretical ceiling:

  | threads | old monitor | read lock | no lock (ceiling) |
  |--:|--:|--:|--:|
  | 8 | 503k op/s | 2.16M op/s | 2.87M op/s |

  The read lock already delivers **75% of the no-lock ceiling** — i.e. its
  overhead is ~25% even on the *fastest* path (a HashMap lookup, where lock cost
  is the largest relative fraction).

- **On RocksDB the upside is far smaller.** A native `db.get` (JNI + decode) is
  micro­seconds; the read-lock acquire/release is tens of nanoseconds, so the
  lock is a single-digit-% share of a RocksDB read — removing it buys almost
  nothing for the production backend.

- **And it is unsafe.** Optimistic/lock-free reads cannot be made correct here:
  the HashMap backends (snapshot / LSM-overlay) tear under a concurrent writer
  (the no-lock number above is only valid because the benchmark has no writer);
  and RocksDB's freeing `close()` would use-after-free a lock-free reader mid-get
  (a crash you cannot detect-and-retry, so optimism doesn't help). A correct
  lock-free RocksDB read would need reader-registration (≈ the read lock) or
  deferred native free, plus a fix for the leaderboard-cache coherence the
  read/write exclusion currently provides.

**Recommendation:** keep the read lock (it scales 4.3× over the old monitor and
sits at 75% of the ceiling). The remaining ~25% needs either an unsafe change or a
large copy-on-write/immutable-read-structure refactor for a modest gain — lower
value than Steps 2–4. Revisit only if profiling a real fleet shows the read lock
(not allocation/transport/the native get) as the binding constraint.

---

# Steps 2–5 (summary; expanded when scheduled)

- **Step 2 — leaderboard rebuild reduction.** *(done, this branch)* The RocksDB
  backend invalidated all three leaderboard caches on every block, so the first
  `/tokens` after each block did a full-CF rescan. Now it invalidates **only the
  cache(s) whose source data the block actually changed** — `TOP_SUPPLY` on a
  supply mint/burn, `NEWEST` only on a brand-new asset's first-mint, `MOST_HOLDERS`
  only on a holder-count crossing — derived from the `BlockAssetDeltas` already
  computed during apply. This is correct (no staleness: a cache is dropped exactly
  when its data moves; pinned by the existing `assertSameIndex` equivalence) and
  removes the `NEWEST` rescan from nearly every block (new assets are rare) and the
  `TOP_SUPPLY`/`MOST_HOLDERS` rescans from ADA-only blocks. Test:
  `LeaderboardCacheInvalidationTest`. *Follow-ups:* true incremental top-K
  maintenance (handle the boundary-drop case) to also skip the rescan on
  token-active blocks; and a leaderboard fast path for `InMemoryIndex`/`LayeredLsmIndex`
  (which still scan `allMatches()` per `/tokens`).
- **Step 3 — transport (in progress).** The query surfaces run on the JDK
  `com.sun.net.httpserver` (HTTP/1.1, reference-grade) — keep-alive works but it is
  not built for six-figure RPS. **Owner decision (taken): accept a web dependency
  for HTTP/2.** Chosen server: **Helidon 4.4.0 Níma WebServer** (Apache-2.0) — a
  *virtual-thread-native, blocking* HTTP/1.1 + HTTP/2 server, so the existing
  blocking handlers (read under `index.read`, build JSON, write) port with minimal
  restructuring (vs Netty/Vert.x, which force a reactive rewrite). Footprint: 35
  `io.helidon.*` jars, **no Netty / grpc-java / protobuf / Jackson**. Build adds it
  cleanly (mavenCentral, no dependency locking, no nix change).
  - **UtxoRPC stays Connect-not-gRPC.** The hand-encoded U5C Connect protobuf is
    served over Helidon's HTTP/2 (multiplexing) — so we get HTTP/2 for UtxoRPC
    **without** pulling in grpc-java/protoc. (Real gRPC remains a separate option
    if a client ever requires the gRPC wire framing specifically.)
  - **Migration shape:** a thin request/response adapter (method · path · query ·
    `respond(status, contentType, body)`) over Helidon's `ServerRequest`/
    `ServerResponse`, so each server's route logic is unchanged — only its
    bootstrap + the `respond` boundary move. Pilot one server (Kupo) end-to-end →
    verify HTTP/2 negotiation + keep-alive + the existing conformance tests →
    then roll out Ogmios HTTP, Rich, UtxoRPC (Connect/HTTP-2). The Ogmios
    WebSocket firehose moves to Helidon's WebSocket support (or stays a raw
    socket). Keep a flag to fall back to the JDK server during rollout.
  - **Gate (#37) — PASSED.** `TransportThroughputBenchmark` (8 cores, trivial blocking
    route, connection reuse) — Helidon/HTTP-2 vs JDK/HTTP-1.1 sustained req/s:

    | concurrency | JDK (p99) | Helidon (p99) | speedup |
    |--:|--:|--:|--:|
    | 64 | 2,132 (130 ms) | 6,442 (54 ms) | 3.0× |
    | 256 | 5,883 (121 ms) | 10,980 (70 ms) | 1.9× |
    | 1024 | 4,838 (595 ms) | 19,055 (127 ms) | 3.9× |

    The JDK server saturates and *degrades* past 256 (and drops connections); Helidon
    scales up with far lower tail latency. This is the transport ceiling (trivial
    route); the real-handler gain is bounded by the per-request index-read cost, but
    the transport win is established → the migration is justified.
  - **Hard review (2026-07-01, 4 agents):** the adapter is correct on the happy path
    and the build is clean (Apache-2.0, gates pass), but is NOT ready to front real
    servers — 3 code blockers (error→status+JSON contract; `Req` lacks headers →
    UtxoRPC proto negotiation; unbounded `maxPayloadSize`/limits), shutdown-grace +
    #4-ordering, h2c-only (no TLS), multi-value-query parity, observability, the
    unbuilt `--legacy-http` flag, the Helidon dep leaking to downstream modules, and a
    thin test suite. Tracked as todos.
  - **Resolutions (2026-07-01).** Adapter now hardened and ready to front servers:
    - **3 blockers fixed** — pluggable `errorMapper` (uncaught route exception →
      the server's own status+JSON, default JSON 500); `Req` carries a header
      lookup (UtxoRPC Connect proto/content-type negotiation); listener bounded
      (`maxPayloadSize` 8 MiB, `maxTcpConnections`, `maxConcurrentRequests`,
      `idleConnectionTimeout`, HTTP/2 `maxConcurrentStreams` 256). +/- tests each.
    - **Shutdown grace (#38)** — `shutdownGracePeriod` 10s; an in-flight HTTP/1.1
      request drains across `stop()` (proven by `stopDrainsInFlightHttp1Request`).
      The #4 use-after-close *memory* safety is the IndexLock write-lock on
      `close()`, not the HTTP drain — its index-backed regression rides on the
      server rollout.
    - **TLS decision (#39) — h2c-only, TLS terminates at the load balancer.**
      bean-index deploys behind an LB/reverse-proxy (caddy) that terminates TLS
      and speaks cleartext HTTP/2 (h2c) to the node — same posture as the sentry /
      observatory boxes. No in-process ALPN/h2; revisit only if a direct-to-node
      TLS client ever appears. Pinned by `servesBlockingRouteOverHttp2` (cleartext
      h2c upgrade) + documented in the adapter Javadoc.
    - **HEAD** — adapter suppresses the body (RFC 9110); query parity (percent-
      decode, empty value, first-wins repeat) + HTTP/2 multiplexing + HTTP/1.1
      fallback covered. Adapter suite: 10 tests; bean-index 906 green.
    - **Remaining before rollout:** `--legacy-http` flag + wire the adapter into
      `Servers` (#41); confine the Helidon dep from downstream modules (#42);
      observability/quiet-banner (#43); then the per-server migration (#32).
  - **Rollout DONE (2026-07-01, #41 + #32).** The transport seam landed and all
    four HTTP query surfaces are migrated:
    - **Seam:** transport-neutral `HttpReq`/`HttpReply`/`HttpRoute` +
      `QueryHttpTransport.create(legacy)` over `HelidonHttpTransport` (default,
      h2c HTTP/2) and `JdkHttpTransport` (legacy fallback). A shared `QueryParams`
      parser fixes a real parity gap — Helidon's `query().first()` drops valueless
      params (`?unspent`), which Kupo keys on by presence; both transports now
      parse the raw query identically. `QueryHttpTransportTest` runs one route on
      both transports (16 cases) — the byte-for-byte cross-check basis.
    - **`--legacy-http`** flows through `Ports.legacyHttp` to Kupo, Ogmios, Rich,
      UtxoRPC. Each kept its routes/JSON/error-contract verbatim; each has a
      `respondsIdenticallyOnBothTransports` crosscheck (incl. UtxoRPC's binary
      `application/proto` bytes). Conformance green on the new default transport.
    - **WebSocket carve-out:** the Ogmios `nextBlock` firehose
      (`OgmiosWebSocketServer`, hand-rolled RFC 6455 over a raw `ServerSocket`,
      one virtual thread per connection) stays as-is. The seam is HTTP
      request/response; the firehose is a long-lived subscription stream, not a
      per-request throughput surface, so Helidon WS would add a dependency + a
      rewrite of working framing for no scaling gain.
    - **#4 use-after-close** safety is the `IndexLock` write-lock on the index
      (Step 1), unchanged by the transport swap — the servers never close the
      shared index, and `close()` only stops the transport.
  - **Observability + banner (#43).** Footprint-conscious, consistent with the
    #42 confinement — we add **no** Helidon observe/access-log feature jars:
    - **Banner quieted.** Helidon emits an INFO startup banner ("Helidon SE …
      features:", the bound-socket line) via JUL under `io.helidon`. The adapter's
      static initializer raises that logger tree to WARNING **once**, only when it
      has no explicit level (an operator who wants Helidon INFO keeps it), leaving
      WARNING/SEVERE visible. Test: `helidonBannerIsQuieted`.
    - **Metrics** stay the existing app-level Prometheus surface (e.g. Kupo's
      `GET /metrics` index gauges) — transport-independent, already served on
      either transport. No Helidon metrics feature pulled in.
    - **Access logs** are the load balancer's job (bean-index sits behind a
      TLS-terminating LB/caddy, #39), which logs every request. We don't pull
      Helidon's access-log feature; if in-process access logging is ever needed it
      can be a thin adapter-level hook (no new dependency).
- **Step 4 — scale-out.** RocksDB `OpenAsSecondary` + periodic
  `TryCatchUpWithPrimary` → N read-only replica processes over the same on-disk
  DB behind an LB; or replicate the read-only LSM base + ship the small volatile
  overlay. Writer stays a single node. Add a short-TTL hot-key response cache.
- **Step 5 — allocation.** Reusable key buffers (the `2N` point-read fan-out also
  wants the secondary value fattened to skip the `getMatch`, or `multiGet`
  batching), stream JSON to the response instead of building under any lock,
  primitive `long` coin paths, avoid `BigInteger` for ada-only.

# Risks & invariants

- **Do not regress the #4 close fix** — `close()` must exclude readers (write
  lock) once they leave the old monitor. Covered by the regression test.
- **No read→write lock upgrade** anywhere (deadlock).
- **No unguarded index read** — every read path must go through `read(...)`; the
  exhaustive call-site map + adversarial review enforce this.
- **Projection reads stay lock-free** — don't add index locking to `/pools`,
  `/gov/*`, `/dex/*` (they read the projections, not the index).
- **Don't hold the read lock across a blocking call** — `OgmiosRpcSubmitTransaction`
  forwards to a node over N2C, so it runs *outside* the read lock (only the
  index-reading handlers `tip`/`utxo` take it). Holding the lock across the
  round-trip would stall the writer. Regression: `OgmiosSubmitLockTest`.
- **Writer fairness (follow-on).** `ReentrantReadWriteLock` is non-fair, so a
  saturating read load can delay the ingest writer (the chain advancer). Today
  apply is brief and periodic so this is a throughput note, not a hazard; if it
  bites under real 100k load, prefer the Step-1b MVCC/optimistic path (reads take
  no shared lock, so the writer never waits) over a fair lock (which would cap
  read throughput). Bus-subscriber/startup reads that bypass `read()`
  (`WatchService`, projection seeds) are safe only by the single-writer +
  synchronous-publish invariant — documented at each site.
