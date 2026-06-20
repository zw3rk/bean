# Turbo sync over P2P — design

Lift from-genesis **ChainSync/BlockFetch** throughput toward the link/validation
ceiling by making fetch *continuous* and *adaptive* — daedalus-turbo's parallelism,
but over the N2N mini-protocols on **settled history**, with no CDN dependency.

Grounding (measured — see [../research/performance/peer-scaling-sweep.md](../research/performance/peer-scaling-sweep.md)):
the network from-genesis sync is **intermittency-bound, not bandwidth-bound**:
bursts hit ~100 MB/s but the link is busy only ~20–36 % of the time; sustained
~25–40 MB/s. The 1 Gbps link (~125 MB/s) and validation (~155 MB/s, the 23-min
full-replay baseline) both *exceed* what ChainSync delivers. So the lever is
removing intermittency, not adding bandwidth.

## The three structural causes of the intermittency

1. **A single ChainSync header stream paces fetch.** It enumerates a window of
   points, BlockFetch drains it in a burst, then everything waits for the next
   header round.
2. **Per-connection BlockFetch is request→response, one range at a time** →
   latency-bound. Over a WAN RTT a single-range connection leaves most of its
   bandwidth-delay product idle.
3. **Uniform peer treatment.** Round-robin ignores that peers serve at wildly
   different rates; the slowest peers stall their share and drag the average (the
   sweep's "long tail").

## Soundness: turbo applies to SETTLED history only

Settled history (genesis → tip−k) cannot reorg, so block ranges are **independent**
and safe to fetch in parallel, out of order, across many peers — the daedalus-turbo
"core" argument, and it matches bean's existing settled/volatile split. The
**volatile tail** (last k≈2160) stays on normal single-stream ChainSync with
per-block header validation (VRF/KES, reorg handling). Turbo hands off to the live
follower at the settled boundary. **Never** bulk-parallel-fetch the tail.

## Design — five levers

1. **Header pipelining (run far ahead).** Raise the in-flight header window
   (cardano-node uses low/high marks 200/300) so the header stream is a cheap
   *point enumerator* feeding a large work queue — not a per-block gate. Headers
   are ~1 ms each; kept far ahead, they stop pacing body fetch. (BlockFetch
   `RequestRange` needs `(startPoint,endPoint)`, so we still need headers to
   enumerate points — this is why the header stream must stay *ahead* of the body
   queue, not why it must be slow.)

2. **Range-based work-stealing body scheduler.** Partition the enumerated settled
   chain into fixed-size ranges (~1–2 k blocks). A work queue hands ranges to N
   peer-connections; each pulls the next range, BlockFetches it, deposits into the
   **reorder buffer** → in-order validate (**sharded fold + dalek batch**) → store.
   Fast peers naturally pull more ranges (work-stealing = automatic load balancing
   by speed). Reorder buffer + sharded fold + store already exist.

3. **Larger ranges per request ("deeper fetches").** BlockFetch is strictly
   *one batch at a time* per connection (Idle→Busy→Streaming→Idle — the client has
   no agency until `MsgBatchDone`), so multiple ranges *in flight* on one connection
   is **not** possible. The achievable per-peer lever is a **larger range per
   request**: a batch streams continuously, so a bigger range amortizes the
   inter-batch request RTT (per-connection throughput ≈ range_bytes ÷
   (RTT + range_bytes ÷ bandwidth) → bandwidth as the range grows). Tune `--unit`
   up; parallel *connections* (2) supply the rest of the concurrency. (Corrected
   from an earlier "multi-range pipelining" framing — the protocol forbids it.)

4. **Peer performance grading (scoreboard).** Per-peer rolling metrics: EWMA
   throughput (bytes/s on delivered ranges), RTT, in-flight saturation, timeout/
   failure rate. Drives concurrency sizing (deeper pipelines for fast peers) and
   range-assignment preference.

5. **Drop slow peers, promote fast ones (adaptive pool).** Every ~30–60 s: evict
   the bottom X % by score + any stalled/timed-out peers; open replacements from
   the continuously-refilled PeerSharing pool; **audition** newcomers with a small
   probe range before trusting them with big work. Result: the ~200-peer pool is
   curated down to the fastest available servers — directly killing the slow-peer
   long tail.

## Reuse vs. build

**Reuse (already in bean):** reorder buffer (out-of-order → in-order); sharded UTxO
fold + dalek batch verify (validation sustains ~155 MB/s); self-healing fetch pool;
transitive PeerSharing discovery (the pool to draw/refill from); ImmutableDb + the
#30 sidecar (no rescan on resume); multi-connection parallel BlockFetch (the base).

**Build (new):**
- `PeerScoreboard` — thread-safe per-peer EWMA(throughput)/RTT/failures + ranking.
- `RangeScheduler` — work queue of block ranges, hand-out/completion/refill, work-stealing.
- Larger fetch ranges (tune `--unit` up to amortize inter-batch RTT) — a config
  lever, not new code, given the one-batch-at-a-time protocol.
- `AdaptivePoolManager` — periodic evict-slow / promote-fast / audition-new;
  concurrency sizing by score.
- Deeper header in-flight window, decoupled from body fetch.

## Expected effects (measurable hypotheses)

- **Larger ranges** → each batch amortizes the inter-batch RTT, so per-connection
  throughput rises toward the peer's server cap instead of being RTT-bound.
- **Work-stealing + scoring** → aggregate approaches Σ(caps of the *fast* peers),
  not dragged by slow ones.
- **More peers + drop-slow** → a curated fast set saturates the ~125 MB/s link with
  fewer, faster connections.
- **Net:** ~25–40 MB/s sustained → toward the ~125 MB/s link, where validation
  (~155 MB/s) / the link becomes the cap. A ~3–5× from-genesis speedup, closing
  most of the gap to the turbo-via-CDN figure (Mithril did 214 GB in ~28 min).

## Risks / gotchas

- **BlockFetch per-range caps** — peers cap the range they'll serve; chunk ranges
  to peer-acceptable sizes (probe the cap per peer).
- **Header enumeration dependency** — body work needs points from headers; header
  pipelining must stay ahead of the body queue or it re-becomes the governor.
- **Fairness / not abusing peers** — deep pipelines × many connections is
  aggressive; stay within cardano-node BulkSync norms, cap per-peer concurrency
  politely, honor backpressure.
- **Volatile-tail correctness** — hard boundary; the last k never goes through the
  parallel path.
- **Scoreboard cold-start** — audition new peers with a small probe before big work.
- **Memory** — bound produced-but-unstored bytes with a semaphore (the existing
  turbo path already does this).

## Relationship to the CDN turbo path

The existing `TurboChunkSync` (chunk files over a dir/HTTP mirror) is the *CDN*
turbo path — link-bound, fastest, but needs a mirror. **This** design is the
*P2P* turbo path — no mirror, trustless from the network, applying the same
parallel-bulk-on-settled-history idea to N2N BlockFetch. They share the validate+
store core ([sync-from-genesis.md](sync-from-genesis.md)).

## Implementation status

- ✅ **`PeerScoreboard` (#1 grading)** — EWMA per-peer fetch throughput + failures,
  lock-free, unit-tested (`20e4e13b`).
- ✅ **`AdaptivePeerSelector` (#4/#5)** — audition→exploit selection + slow-tail
  eviction, unit-tested (`c5d25cfd`).
- ✅ **Wired into `FromGenesisSync`** (`b4fc7160`) — the fetch pool grades every
  delivered range and picks the best peer on each (re)connect (`openBestPeer`).
- ✅ **#3 concurrency sizing** (`062eb5bc`) — multi-range pipelining is impossible
  (one batch per connection), so a fast peer instead takes up to `MAX_CONNS_PER_PEER`
  (3) parallel single-range connections (per-peer connection counts +
  `AdaptivePeerSelector.next(connCount, maxPerPeer)`), filling its BDP. (`--unit`
  larger ranges + `CHAINSYNC_PIPELINE` header depth remain config levers on top.)
- ✅ **#5 churn-proof drop-slow** (`062eb5bc`) — a slot on a slow peer (≥4 samples)
  upgrades, rate-limited to once/15 s, ONLY to a free proven ≥2×-faster peer
  (`AdaptivePeerSelector.upgradeFor`): every move is a strict upgrade, so it cannot
  churn (the earlier aggressive version's failure mode). A `[sync-peers]` monitor
  line shows distinct peers + total connections + the top-3.
- ♻️ **Work-stealing scheduler (#2)** — *reused* the existing `unitQueue` (workers
  pull; a fast peer pulls more) + reorder buffer; not rebuilt. **All five levers are
  now implemented.**
- 📊 **Baseline (old round-robin), mainnet from genesis** (idle box `intelligence`,
  1 Gbps): **~31 MB/s sustained** store, **116 MB/s peak** (60 s window — near the
  link!), **38 % duty cycle** (the link sits idle ~62 % of the time — the
  intermittency). Reached 189 GiB in 110 min before the timing detector
  false-tripped on a bursty lull (it was still climbing **32 GB in the last 10
  min**); true to-tip extrapolates to ~120 min. Curve:
  [sweep-data/chainsync-tip-throughput.csv](../research/performance/sweep-data/chainsync-tip-throughput.csv).
  The score-driven path's job is to lift that 38 % duty cycle toward the 116 MB/s
  peak.
- 🔧 **Regression caught + fixed via the A/B** (`05d6fb78`): the *first* score-driven
  arm was **~33 % slower** than baseline (35 GB vs 52 GB at 40 min), `inUse=18/64`,
  the in-flight pipeline collapsed to ~1 unit. Cause: the proactive drop-slow evicted
  every peer below 0.4× the (very fast, ~108 MB/s) best — i.e. *most* peers — so slots
  churned drop→re-audition→drop. **Removed proactive eviction**; the frequent natural
  reconnects already re-select via the scoreboard. (Good catch — measured before
  trusting it.)
- ⏳ **Clean A/B still pending** — blocked tonight by *infra*, not the turbo code:
  transitive PeerSharing started returning only the 3 seeds (the backbones appear to
  rate-limit PeerSharing after the day's many runs; the baseline got 369 earlier), and
  the idle box's ssh began dropping intermittently. To finish: re-run when discovery
  recovers, or **pin a peer list** (`--peers`, skip `--discover`) so both arms share an
  identical pool, and compare the turbo run's duty cycle against the baseline's 38 %.
  The fix is unit-tested + suite-green but **not yet validated at scale**.
