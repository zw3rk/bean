---
type: Plan
title: "Turbo sync over P2P — design"
---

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

## Applied to a snapshot boot — the settled residue

These same levers, applied to the **settled residue `[S, T−k]` after a Mithril-snapshot
boot** (rather than from genesis), are
[turbo-snapshot-residue.md](turbo-snapshot-residue.md): reuse this pipeline via a `SyncStore`
seam to advance the live node's ChainDb + LSM UTxO + Praos nonce over the settled span, then
hand the volatile tail to the serial live follower — closing the ~2 h serial catch-up a stale
snapshot otherwise costs a producer at boot / restart. Opt-in, default-OFF, owner-gated.

## Implementation status

- ✅ **`PeerScoreboard` (#1 grading)** — EWMA per-peer fetch throughput + failures,
  lock-free, unit-tested (`20e4e13b`).
- ✅ **`AdaptivePeerSelector` (#4/#5)** — audition→exploit selection + slow-tail
  eviction, unit-tested (`c5d25cfd`).
- ✅ **Wired into `FromGenesisSync`** (`b4fc7160`) — the fetch pool grades every
  delivered range and picks the best peer on each (re)connect (`openBestPeer`).
- ✅ **#3 concurrency sizing** (`062eb5bc`, tuned `feec5995`) — multi-range pipelining
  is impossible (BlockFetch is one batch per connection, Idle→Busy→Streaming→Idle), so
  a fast peer instead takes up to `MAX_CONNS_PER_PEER` parallel single-range connections
  (`AdaptivePeerSelector.next(connCount, maxPerPeer)`), filling its BDP. Cap **lowered
  3→2** after the A/B showed 3 (racy to ~5) over-concentrated onto ~13 peers and halved
  the peak. (`--unit` larger ranges + `CHAINSYNC_PIPELINE` header depth on top.)
- ✅ **#5 adaptive pool — as specified** (`feec5995`): the **`AdaptivePeerPool` curator**
  runs every ~45 s — **drops the slow tail** (scored peers < 0.25× the best deliverer)
  **+ stalled peers** (≥6 failures), worst-first, floored at `max(fetchConns,32)`, never
  dropping an un-auditioned newcomer — and **auditions newcomers** via a shallow
  `discoverTransitive` **PeerSharing refill** (best-effort). Gentle by construction
  (removes from *candidacy* only, never force-closes; every ~45 s, not per-fetch) so it
  can't reproduce the regression. *Plus* the per-slot churn-proof upgrade (`062eb5bc`):
  a slot on a slow peer moves only to a proven ≥2×-faster free peer, once/15 s.
- ♻️ **Work-stealing scheduler (#2)** — *reused* the existing `unitQueue` (workers
  pull; a fast peer pulls more) + reorder buffer; not rebuilt. **All five levers are
  now implemented as specified.**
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
- ✅ **A/B DONE** (idle box, 433-pool, same `--fetch-conns 64 --discover 250`; both CSVs,
  `du -sb` 2 s sampling):

  | metric | baseline (round-robin) | turbo (score-driven) |
  |---|---|---|
  | to-tip | killed at 189 GiB (110 m) | **clean tip: 146 m, 240 GB** |
  | avg store | 30.9 MB/s | 27.2 MB/s |
  | peak 60 s | **116 MB/s** | 62 MB/s |
  | duty cycle (rx>20) | 38 % | **67 %** |
  | time to 189 GiB (matched) | 107 m | **100 m** |

  Result: **~7 % faster to the matched point; duty cycle nearly doubled (38→67 %)** — the
  levers genuinely reduce intermittency — **but the peak halved (116→62)**: concurrency
  sizing (`MAX_CONNS_PER_PEER=3`, racy to ~5) **over-concentrated** onto ~13 peers,
  dropping the distinct-peer set from ~64 and capping aggregate. Net avg ≈ break-even.
  Confirms the thesis: peer curation reshapes the profile but can't break ~30 MB/s
  (header serialization + peer-concentration); both far below the 125 MB/s link.
  Refinement surfaced: **lower the per-peer cap (≤2) and keep more distinct fast peers**
  to recover the 116 peak *and* the 67 % duty. (Also a clean **146 min full
  from-genesis → mainnet tip** number with the current code.)
- ✅ **A/B #2 — cap=2 + curator (CONFIRMED the refinement)** — the 3-way result
  (`du -sb` 2 s CSVs; cap=2 on a *pinned* 180-pool grown to ~266 by the curator):

  | metric | baseline (RR) | turbo cap=3 | **cap=2 + curator** |
  |---|---|---|---|
  | to-tip | killed@189 GiB (110 m) | 146 m | **111 m** |
  | avg store | 30.9 MB/s | 27.2 | **35.8** |
  | peak 60 s | 116 | 62 | **120** ✅ |
  | duty (rx>20) | 38 % | 67 % | 45 % |
  | →189 GiB (matched) | 107 m | 100 m | **89 m** |

  **The peak was recovered (62→120)** by the cap 3→2 (64 conns spread over 33 distinct
  peers vs cap=3's 13), and cap=2+curator is **best on every throughput metric**:
  +16 % avg vs round-robin, +32 % vs cap=3, fastest to the matched point (89 m), to-tip
  111 m (the curator kept fast peers so cap=3's slow final stretch vanished). It won
  **despite a slower/smaller pinned pool** (top-3 ~85 vs cap=3's ~95–108). This
  **revises the "break-even" finding**: that was cap=3 *over-concentrating*; properly
  tuned (cap=2 + periodic curator), the peer levers give a real **~16 % gain** over
  round-robin. The header/HOL intermittency fixes remain the path to the *bigger*
  multiplier, but the peer levers are now a net win, not break-even.
- ✅ **A/B #3 — header-peer grading (M8-net #31): the bigger multiplier landed.**
  The header now grades + migrates its peer (`3d17d243`). Fresh from-genesis, mainnet,
  same pinned-180 + curator + cap=2 + `--fetch-conns 64`:

  | metric | cap=2 + curator | **header-graded** |
  |---|---|---|
  | →200 GB (settled) | ~88 m | **46 m** (1.9×) |
  | →239 GB (tip) | 101 m | **55 m** (1.84×) |
  | avg store (to 239 GB) | 35.8 MB/s | **~73 MB/s** |
  | duty (blk/s>0) | 45 % | **75 %** |
  | header peer | first-connectable | **migrates 1→64 MB/s up the scoreboard** |
  | bottleneck | mixed | **the store** (`reorder` piles ~179, never `reorder=0`) |

  **~1.84–1.9× over cap=2** — the header-pace fix removed the header bottleneck (the
  signature flipped from header-starved `reorder=0` to store-bound `reorder`-piling),
  and the limiter is now the store (UTxO fold + batch-apply), exactly as the analysis
  predicted. Curve:
  [sweep-data/turbo-headergraded-tip-throughput.csv](../research/performance/sweep-data/turbo-headergraded-tip-throughput.csv).
- ✅ **Tail-loss wedge — ROOT-CAUSED + FIXED (`ccae4a99`); it was a short-BlockFetch bug,
  *not* the header-pace fix.** Found via a `jcmd` thread-dump at ~tip (store parked in
  `lock.wait` for `nextSeq`; **all 64 fetch workers idle**, `0 in fetchRange`;
  `inFlight=193/194` held with `unitQueue=0 reorder=0`). A bounded `--max 6000000` repro
  (5 min vs the 55 min full sync) pinned it: `stored=5994000` (exactly **6 units short**)
  with `chainLinkViol=6`. Cause: `BlockFetchClient.collectBatch` returns whatever a peer
  sent before `BatchDone`, so a peer serving a **partial range** (or `NoBlocks` — lacks the
  range / on a fork) yields a short/empty batch with no error, and `fetchWorker` deposited
  it **without a count check** → a stored chain **gap** (1 chain-link violation + ~a unit's
  worth of blocks lost; an empty fetch loses the whole unit). Intermittent (peer-dependent),
  so it surfaced only near tip on a long run, then wedged the store on the lost `nextSeq`.
  Ruled out the header migration: a **cranked-migration run (every 10 units) had 0
  violations**. Fix: a fetch is complete only when `raw.size() == points.size()`; a short
  fetch is re-queued for another peer (the proven failure path). Pure `fetchedAllBlocks` +
  `Regression_short_fetch_chain_gap` (rule 9); **3× bounded re-runs all `stored=6000000
  chainLinkViol=0`**. So the header-pace **1.84×** stands; this makes the from-genesis sync
  *correct* to true tip. (Diagnostics kept: `[CLINK]` per violation, a `[WEDGE]` store-stall
  dump, `assigned=` in `[sync-mon]`.)

---

# Intermittency: root-cause analysis & fix scope (the real win — "nodes are our CDN")

The adaptive peer levers (#3/#4/#5) curate peer *quality* and bought ~20 % — but the
~62 % link-idle (the 38 % duty cycle) is a *structural* limit upstream of peer choice.
Pinned down from the running A/B's internal signature (`[sync-mon]`, mainnet from
genesis, 64 conns / 433-pool). **Two causes, both measured** — and crucially, the
downstream stages are *not* the limit: fetch (64 workers ≈ 100 units/s capacity) and
the store (sharded fold + dalek, **155 MB/s** per the replay baseline) are both far
under-utilised. The stale code comment "the header is not the bottleneck, the UTxO
fold is" predates the sharded-fold/dalek store speedup that removed the store cap.

## Cause 1 — single header stream paces everything
`unitQueue=0/130` **persistently**. The lone ChainSync connection enumerates points
(slot+hash) sequentially; `collectUnit` batches 2× `nextWindow(500)` (send 500
`RequestNext`, then receive 500 — drains the pipe between batches). BlockFetch needs
`(start,end)` points from these headers, so the header rate × avg-block-size is a hard
ceiling. It bites most in the **small-block early eras** (Byron/Shelley: many tiny
blocks ⇒ many points per MB); the big-block eras already approach link-rate in bursts.

## Cause 2 — straggler head-of-line blocking on the in-order store
`reorder` spikes 3→**42** then drains in bursts (`blk/s` 0,0,0,**4193**,**4606**),
`inFlight` available falling 187→147. The store applies blocks **in chain order**; one
unit (`nextSeq`) on a slow connection stalls it while 40+ later units sit
fetched-but-unstored, then a drain-burst when the straggler lands. **More fetch
parallelism amplifies this** (bigger reorder pile-ups behind one slow unit).

## ⚠️ Measure before building (which dominates is not yet proven)
Don't guess the split. Instrument and decide:
- header **produce time** per unit (and the inter-batch idle — is the limit our
  batching, or the single connection's RTT × safe-depth?);
- per-unit **fetch-latency distribution** (the straggler tail);
- store **time blocked on `nextSeq`** vs time draining.
If the header's limit is our batching ⇒ Fix A1 is cheap and large. If it's the single
connection's network ceiling ⇒ only A2 (parallel streams) moves it. If the store-wait
on `nextSeq` dominates ⇒ Fix B is the priority. A tiny header-only micro-bench
(`collectUnit` in a loop, no fetch, batched vs continuous, depth sweep) settles A.

## Fix A — header pace
- **A1 (cheap, ~1.5–2×, low risk) — DONE:** continuous *sliding-window* pipelining (keep
  a fixed depth of `RequestNext` in flight, top up on each reply — no drain-refill;
  `collectUnit`, `CHAINSYNC_PIPELINE=500`).
- **Header-peer grading (M8-net #31) — DONE.** The single header connection's *peer*
  paces the whole sync: a live A/B measured a **slow header peer at 21 MB/s** (header-
  starved — `reorder=0`, `blk/s=0` in the majority of samples, pipeline empty) vs **38
  MB/s** on the *identical* code with a fast header peer. The peer was first-connectable
  (random) ⇒ the sync was hostage to whoever answered first. Now the header is graded
  with the fetch **scoreboard** (a fast fetch peer is a fast header peer): `openHeader`
  tries **known-fast peers first** then unscored cold peers round-robined for fast
  startup (`headerCandidateOrder`), and the header stage **proactively migrates** every
  `HEADER_UPGRADE_INTERVAL_UNITS=50` to a decisively-faster (`≥1.5×`, `shouldUpgradeHeader`
  churn guard) known peer, re-intersecting at the last produced point (zero-gap, the
  drop-reconnect mechanism). Validated live: the header climbs the scoreboard
  (`[sync-header] migrated … 1→20 MB/s …` and up to the pool's top peers). +/- unit
  tests for both decisions. *Still single-connection — caps at the best single peer's
  rate; exceeding it needs A2.*
- *(Deferred:)* decode headers off the receive thread.
- **A2 (the real win — "nodes as CDN for headers too", toward link-bound):** **parallel
  segmented header streams.** Today only *bodies* use the P2P-as-CDN parallelism; the
  *headers* are serial. Split genesis→tip into S segments by **known checkpoint points**
  and run a header stream per segment, all feeding the shared reorder/seq pipeline.
  Checkpoint source, P2P-only: the **era-boundary points** (the hard-fork transition
  blocks) are public, immutable protocol facts — verifiable by streaming to them, *not*
  a CDN (no data served, ~6 hashes, same class as the hardcoded genesis hash). Gives
  ~6–7 (uneven) segments ⇒ most eras link-bound; Byron stays one long segment (its
  header rate is the long pole — sub-era checkpoints would need a first-sync to mint,
  so accept it or persist checkpoints across syncs). Effort: high (multi-stream
  coordination, **global seq across segments**, segment→moving-tip handoff). Reuse the
  existing reorder buffer keyed by a global seq.

## Fix B — straggler head-of-line (hedged requests)
When the store is stalled on `nextSeq` *and* `reorder` exceeds a threshold (later units
are ready), **re-issue `nextSeq` to a second fast peer** in parallel; first finish wins
(`putIfAbsent` already dedups the deposit). Classic tail-latency hedging — bounded
extra fetches, kills the straggler stall. Optionally bias the *critical-path* units
(near `nextSeq`) to top-scored peers. Effort: low–moderate; high value because parallel
fetch amplifies head-of-line. **This may be the cheapest large win — measure first.**

## Soundness & ceilings
All of the above apply to **settled history only** (genesis→tip−k; no reorg ⇒
segments/ranges independent). The **volatile tail** (last k) stays on the single
in-order ChainSync stream. Hard ceilings: the **1 Gbps link (~125 MB/s)** and
**validation (~155 MB/s)**. Honest upside: closing the 38 %→~80–90 % duty is **~2–3×**
(toward the 116 MB/s peak we already hit) — *not* a guaranteed 3–5×; the link caps it.

## Recommended staging
1. **Measure** (micro-bench + instrument the 3 quantities above).
2. **Fix B (hedge) + A1 (continuous header pipelining + scoreboard header peer)** —
   cheap, low-risk, independently sheddable; re-run the A/B, compare duty cycle.
3. **A2 (parallel segmented headers)** only if (1)/(2) leave a header-rate gap — it's
   the high-effort, high-ceiling lever.
