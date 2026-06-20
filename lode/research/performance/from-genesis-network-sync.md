---
type: Research
title: "From-genesis network sync — turbo-over-P2P levers, results, and safety"
---

# From-genesis network sync — turbo-over-P2P levers, results, and safety

> **Result.** Trustless from-genesis sync over the live N2N P2P network (no CDN —
> *the other nodes are our CDN*) reaches mainnet's settled tip (239 GB) in
> **55 min vs the previous best's 101 min — 1.84×**, and sustains **~2.4× the
> original round-robin's throughput** (~73 vs ~31 MB/s), while *validating every
> block* (UTXOW + value conservation + chain-link continuity) with **0 violations**.
> On a 1 Gbit box, link duty rose **38 % → 75 %**; a bounded mainnet repro reaches
> the 200 GB settled mark in **46 min vs ~88 min** (1.9×). Two correctness bugs the parallel path exposed
> (a reorder-buffer orphan leak and a short-BlockFetch chain gap) were root-caused
> and fixed with regression tests, so the parallel download produces the *identical*
> validated chain a serial sync would.

This is the **download** half of from-genesis. The **validation/compute** half —
how a *local* chain is decoded + witness-verified + folded at ~155 MB/s (3.48×
end-to-end, dalek batch, `CoinUtxoMap`, native Blake2b, zero-copy slices) — is its
own report: [genesis-sync-profile.md](genesis-sync-profile.md). Design rationale,
the five-lever plan, and per-fix root-cause analyses live in
[../../plan/turbo-p2p-sync.md](../../plan/turbo-p2p-sync.md); the raw throughput
curves are in [sweep-data/](sweep-data/).

The engine is `FromGenesisSync` (`node-app/.../sync/`), driven by
`FromGenesisSyncMain` / the `:node-app:fromGenesisSync` Gradle task.

---

## 1. Architecture — one header stream, N parallel fetchers, in-order store

```
header (1 ChainSync conn) ── ordered points ──▶ unitQueue ──▶ fetch workers (N BlockFetch conns)
                                                                     │ (seq, blocks)
                                                                     ▼
                                                  reorder buffer ──▶ store (apply IN ORDER)
```

A single ChainSync connection enumerates the canonical sequence of header
**points**; those are batched into fixed-size **units** (`--unit` points each) and
fetched concurrently across N BlockFetch connections. Single-peer BlockFetch is
strictly one range in flight (Idle→Busy→Streaming→Idle, RTT-bound), so N
connections give ~N× the download. The chain is linear, so blocks must be
**applied in order** — but they can be **fetched out of order** and reordered
before the store. A permit semaphore bounds units-in-flight (memory backpressure).

---

## 2. The bottleneck is intermittency, not bandwidth or compute

The peer-scaling sweep ([peer-scaling-sweep.md](peer-scaling-sweep.md),
`26305180`) settled what the limit is:

| path | throughput | bound by |
|------|-----------|----------|
| validation only (disk → validate, no network) | **~155 MB/s** (full mainnet in ~23 min, 8 cores) | nothing yet — scales with cores |
| network from-genesis | bursts **~100–118 MB/s** (≈ linespeed) | **intermittency** — link busy only ~25–38 % of the time |

- **Bandwidth is not it:** bursts hit ≈ linespeed in every config.
- **Compute is not it:** validation runs at ~1.5× the link (155 vs ~125 MB/s).
- **More peers don't fix it** (and aren't harmful — more conns raise the *peak*).

The dead time has two structural causes, both since fixed:

1. **A single ChainSync header stream paces fetch** — it emits a window of points,
   the fetchers drain it in a burst, then idle waiting for the next header round.
2. **Straggler head-of-line blocking** — the in-order store stalls on one slow
   `nextSeq` unit while later units pile up in the reorder buffer.

So the levers below **remove intermittency**, they do not add bandwidth.

---

## 3. The levers — what landed, the gain, and why each is safe

### 3.1 Structural base (M8-net #28/#29/#30)

| Lever | Gain | Where | Why it's safe |
|---|---|---|---|
| **Multi-connection parallel BlockFetch** | ~N× download | `28b709d6` | Out-of-order *fetch*, in-order *apply* + a reorder buffer; the store enforces chain-link continuity, so the result is byte-identical to a serial fetch. |
| **Resume at the stored tip, not origin** | no re-fetch on restart | `ae833e88` (#28) | Re-streaming origin onto a non-empty store would re-fetch the whole chain; intersecting at the stored tip streams only new blocks. |
| **Persisted offset-index sidecar** | skips the full-db rescan on open | `9a3e8d3d` (#30) | Pure read-side index; the sweep proved the per-restart rescan was eating whole measurement windows. |
| **Self-healing header stream** (reconnect + re-intersect on drop) | survives relay resets on a multi-hour run | `d75366e6` | Re-intersects at the last produced point — zero-gap; `findIntersect` requires the peer to actually hold that point, so a fork-divergent peer is rejected. |
| **Drain contiguous ready units into one store batch** | saturates all cores; one `fsync`/drain | `c83e049f`, `844ab998` | Bounded batch (`STORE_DRAIN_UNITS=16`) caps the decoded-block heap; one `fsync` per drain is crash-safe — a power loss drops the un-`fsync`'d tail, which the next run re-fetches (chain-link continuity guarantees no gap). |
| **ed25519-dalek batch verify in the network store** | 2–2.8× on the witness path | `26a0dce3`, `eb597bca` | **Settled-history only.** Cofactored batch ≡ strict per-verify on the torsion-free settled chain, so `witness=0` is preserved; the live volatile window keeps libsodium per-verify. Full model: [ed25519-batch.md](ed25519-batch.md). |

### 3.2 Turbo-p2p adaptive peer layer (the five levers)

| Lever | Gain | Where | Why it's safe |
|---|---|---|---|
| **#1 `PeerScoreboard`** — EWMA per-peer fetch throughput + failures | grades peers for #4/#5 | `20e4e13b` | Pure measurement; lock-free (per-peer `AtomicReference` CAS). No correctness surface — distinct from peer-selection `PeerMetrics` (churn quality). |
| **#2 work-stealing scheduler** | a fast peer pulls more | *reused* `unitQueue` + reorder | Reuse of the existing pull-based queue; nothing new to get wrong. |
| **#3 concurrency sizing** (`MAX_CONNS_PER_PEER=2`) | recovers the 116 MB/s peak | `062eb5bc` | Multi-range pipelining is impossible (one batch per BlockFetch conn), so a fast peer takes ≤2 parallel single-range conns. Cap lowered 3→2 after an A/B showed 3 over-concentrated onto ~13 peers and halved the peak. Just more connections — no correctness impact. |
| **#4/#5 `AdaptivePeerSelector`** — audition unknowns → exploit fastest; churn-proof upgrade | fills the BDP with fast peers | `c5d25cfd`, `b4fc7160` | Selection only. An in-flight slot upgrades **only** to a proven ≥2×-faster free peer, so it can never churn into a slow/unknown one (the failure mode the first aggressive eviction hit — `05d6fb78`, caught + reverted by A/B). |
| **#5 `AdaptivePeerPool` curator** | converges the pool on fast servers | `feec5995` | Every ~45 s, drops the slow tail (<0.25× best) + stalled peers (≥6 failures), floored at `max(fetchConns,32)`, **never** dropping an un-auditioned newcomer; refills via PeerSharing. Gentle by construction — removes from *candidacy* only, never force-closes a live connection. |

### 3.3 Intermittency fixes — header pace (Cause 1) + head-of-line (Cause 2)

| Lever | Gain | Where | Why it's safe |
|---|---|---|---|
| **Fix A1 — continuous header pipelining** | keeps the header pipe full (no drain-refill gap) | `d331ace0` | Keeps ≤`CHAINSYNC_PIPELINE=500` `RequestNext` in flight, topping up per reply; total sent never exceeds `n`, so no point is fetched-then-discarded. |
| **Header-peer grading + migration (M8-net #31)** | **1.84× to tip** — the big win | `3d17d243` | The single header connection's *peer* paced the whole sync (a slow header peer measured 21 MB/s, a fast one 38). The header now tries known-fast peers first and proactively migrates every 50 units to a ≥1.5× faster peer, **re-intersecting at the last produced point** (zero-gap, the proven drop-reconnect mechanism). Still one connection; correctness unchanged. |
| **Fix B — hedged re-fetch of the head-of-line unit** | kills the straggler stall | `e3a6f432` | When the store stalls on `nextSeq` *and* ≥24 later units have piled in the reorder buffer, re-issue `nextSeq` to a second fast peer; first finish wins. Bounded extra fetches; tail-latency hedging. |

---

## 4. The performance ladder (measured A/B, 1 Gbit box, mainnet from genesis)

`du -sb` 2 s sampling; full curves in [sweep-data/](sweep-data/).

| config | avg store | peak 60 s | duty (rx>20) | to tip / matched point |
|---|---:|---:|---:|---|
| **baseline** (round-robin, `05163b03`) | 30.9 MB/s | 116 | 38 % | ~146 m to tip (107 m → 189 GiB) |
| turbo cap=3 | 27.2 | 62 | 67 % | 146 m (100 m → 189 GiB) |
| **cap=2 + curator** (`b152d69f`) | **35.8** | **120** ✅ | 45 % | **~101 m to 239 GB** (111 m wall incl. ~10 m caught-up plateau; 89 m matched) |
| **header-graded (M8-net #31)** | **~73** | — | **75 %** | **55 m to 239 GB (1.84× vs cap=2's 101 m)**, 46 m to 200 GB settled (1.9×) |

The header-pace fix flipped the pipeline signature from **header-starved**
(`reorder=0`, link idle) to **store-bound** (`reorder` piles to ~150–190) — i.e.
the header is no longer the bottleneck; the limiter is now the store, exactly as
intended. Curve: [sweep-data/turbo-headergraded-tip-throughput.csv](sweep-data/turbo-headergraded-tip-throughput.csv).

**Ceilings.** The 1 Gbit link (~125 MB/s, confirmed: `e1000e`, `/sys` 1000 Mb/s,
Mithril saturates ~125–135) and the ~155 MB/s validation compute ceiling. A single
header connection still caps at the best single peer's rate; exceeding it toward
the link needs **A2 — parallel segmented header streams** (scoped, not yet built;
see the plan §Fix A).

---

## 5. Why it's safe — speed never trades correctness

The from-genesis sync is a **validating** sync: every block is checked for UTXOW
(witnesses), value conservation, and **chain-link continuity** (each block's
`prev_hash` must equal the previously stored block's hash). A violation is
counted and fails the run — so the speed levers cannot silently corrupt the chain.
The master safety argument and the specific guarantees:

1. **Settled-history only — the master invariant.** Every turbo technique
   (out-of-order fetch, batch verify, parallel decode) applies *only* to
   genesis→tip−k. With no reorg possible in settled history, the ranges are
   independent, so fetching them out of order and reordering is equivalent to a
   serial fetch. The **volatile tail** (last `k`) stays on the single in-order
   ChainSync stream with per-block validation. ([turbo-p2p-sync.md](../../plan/turbo-p2p-sync.md)
   §Soundness.)
2. **dalek batch ≡ strict on the settled chain.** Cofactored batch verification
   accepts the same set as strict per-verify on the torsion-free ImmutableDB, so
   `witness=0` is preserved bit-for-bit; the verifier is injected per-replay-instance,
   never a global backend, and never touches the volatile window. ([ed25519-batch.md](ed25519-batch.md).)
3. **Parallel download = serial chain — proven by two regression-tested fixes.**
   The parallel path exposed two correctness bugs, both root-caused (not patched
   over) with a regression test (rule 9) before the fix:
   - **Reorder-buffer orphan leak** (`a9c44800`, `Regression_hedge_orphan_reorder`):
     a hedge race could re-add an already-stored seq to the reorder buffer as a
     never-drained orphan (it piled to ~1460 ≫ the 194 in-flight cap — heading for
     OOM). Fixed with a **stored-seq watermark**: a unit is deposited only if it is
     the *first finisher* of a *not-yet-stored* seq.
   - **Short-BlockFetch chain gap** (`ccae4a99`, `Regression_short_fetch_chain_gap`):
     `collectBatch` returns whatever a peer sent before `BatchDone`, so a peer
     serving a *partial* range (or `NoBlocks` — lacks the range / on a fork)
     yielded a short/empty batch with no error, and the worker deposited it as a
     **chain gap** (a chain-link violation + ~a unit's worth of blocks lost). A
     bounded `--max 6000000` repro reproduced it deterministically
     (`stored=5994000`, exactly 6 units short, `chainLinkViol=6`); a cranked-migration
     run with 0 violations **falsified** the header-migration hypothesis before the
     fix. Fixed by requiring `raw.size() == points.size()` — a short fetch is
     re-queued for a peer that has the range. Verified: 3× bounded re-runs all
     `stored=6000000 chainLinkViol=0`. *This made the from-genesis sync correct to
     true tip.*
4. **Crash-safety.** One `fsync` per store drain; a power loss drops the un-`fsync`'d
   tail, which the next run re-fetches from the last stored block — chain-link
   continuity guarantees no gap is introduced.
5. **Header migration is zero-gap.** A migration re-intersects at the last produced
   point using the same mechanism as a drop-reconnect; `findIntersect` requires the
   target peer to hold that exact point, so a fork-divergent peer is rejected rather
   than silently skipping/duplicating blocks.

**End-to-end proof:** the validating from-genesis replay reports
`dangling=0, witness=0, conservation=0` across all ~122 M txs and every era, and
the network sync reports `chainLinkViol=0, witnessViol=0` to tip.

**Full to-tip confirmation (2026-06-21, post-fix).** A fresh from-genesis → live
tip run reached the full settled tip (**240 GB**: 200 GB @ 42 m, 239 GB @ 50 m)
with **`[CLINK]=0`** and then caught up cleanly — a `jcmd` dump showed the terminal
state (header parked in `receiveNext` await-reply at the live tip, all 64 fetch
workers idle, store in `lock.wait` for the next volatile unit), exactly a healthy
caught-up follower. The store-stall diagnostic `[WEDGE]` fired 6× but **every dump
was benign** (`inAssigned=true inHedged=true` with db still growing — Fix B
re-fetched a straggler and recovered); `[CLINK]` stayed 0 throughout. This is the
direct refutation of the original near-tip symptom (which was the short-fetch chain
gap, now fixed). *Caveat:* at the never-terminating tip the in-flight permit
semaphore reads ~full (`inFlight=193/194`) with the pipeline empty — a **cosmetic
permit-counter over-hold, not lost data** (RCA-confirmed: a later instrumented run
measured `producedSeq = nextSeq = 13576`, **gap = 0**, `storedBlocks = 13,576,000`
= the full true tip, `[CLINK] = 0`, *yet* `inFlight = 193` — so the held permits map
to **zero** unstored units). See §6 for the full RCA.

---

## 6. What's next

- **A2 — parallel segmented header streams** (the genuine ceiling-breaker): split
  genesis→tip by era-boundary checkpoints and run a header stream per segment, all
  feeding the shared seq/reorder pipeline. Lifts the header past a single peer's
  rate toward the link. High effort (global seq across segments, tail handoff);
  scoped in [turbo-p2p-sync.md](../../plan/turbo-p2p-sync.md) §Fix A.
- **More cores** for the store (validation already parallel) — the store is now the
  limiter once the header is fixed.
- **Cosmetic `inFlight` permit-counter over-hold** (low priority; **RCA done
  2026-06-21**). At a never-terminating to-tip run the permit semaphore reads ~full
  (`193/194`) once caught up, with the pipeline empty. **RCA verdict: a pure counter
  over-hold, zero data impact — proven.** An instrumented run (a `producedSeq` counter
  + per-unit `gap` and `storedBlocks` in the `[WEDGE]` dump) showed at the caught-up
  tip: `producedSeq = nextSeq = 13576` (**gap = 0** — every produced unit stored),
  `storedBlocks = 13,576,000` (**the full true mainnet tip**), `[CLINK] = 0` — *yet*
  `inFlight = 193` held. So `held ≠ gap`: the 193 held permits correspond to **no**
  unstored units. Mid-run the same instrumentation showed `gap = 194` constant
  (= the semaphore size = normal backpressure) **fully accounted** by `ready + assigned`,
  and `storedBlocks = nextSeq × 1000` exactly — so the bulk sync is leak-free; the
  over-hold appears only across the catch-up transition. The exact acquire/release site
  is **not** locatable by static analysis (the single header acquire + its two error
  releases + the store's per-drain `release(units)` all balance by inspection); pinning
  it needs **per-site** runtime acquire/release counters. **Deferred** — it does not
  affect correctness, completeness (reaches the true tip), or a resume (fresh
  semaphore), and only caps *following* concurrency to 1 (fine at ~1 block/20 s).
  Pre-existing (visible before the short-fetch fix).

---

## Provenance

A/Bs on a dedicated 1 Gbit box (`88.99.31.83` "intelligence", 8c/62 GB), latest
binary (#30 index + dalek batch), `du -sb` 2 s sampling; the header-graded and
bounded-repro runs 2026-06-20. Raw curves: [sweep-data/](sweep-data/). Companion
compute report: [genesis-sync-profile.md](genesis-sync-profile.md). Design +
per-fix root-cause record: [../../plan/turbo-p2p-sync.md](../../plan/turbo-p2p-sync.md).
