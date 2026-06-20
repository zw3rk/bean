---
type: Research
title: "Forge → adopt latency — cutting a stake pool's block from ~123 ms to ~7 ms, and killing the orphan→wedge cascade"
---

# Forge → adopt latency — cutting a stake pool's block from ~123 ms to ~7 ms, and killing the orphan→wedge cascade

**Date:** 2026-06-21 · **Network:** Preview · **Producer:** `darwin-2` (20 BEAN/JAVA
pools, one shared chain) · **Bundles, in order:** `a4133d62` → `d5dd119d` → `d07a7f37`
→ `7e362ee7` · **Validated on-chain** (Koios, BEAN6/BEAN7/BEAN8).

## 1. What "forge → adopt" actually is

Two independent latencies compose into the thing that matters — *"I won a slot, and my
block is now on the network's canonical chain"*:

1. **Forge latency** — `slot start → block bytes ready`. Pure local compute + thread
   scheduling. Measured as `total = wake + work`, where
   `work = σ-lookup + vrf + kes + enc + append + residual`.
2. **Diffuse / adopt** — `bytes ready → peers fetch it → it wins the height race → it is
   adopted`. Network + fork choice. A block forged in 7 ms still **orphans** if it does
   not propagate before a competing block is extended; and a fast forge is worthless if
   the producer then **wedges** off its own losing fork.

We attacked both. Forge latency fell ~17× (§3). The orphan→wedge *cascade* — where a
losing forge permanently bricked the node — is gone (§4). Propagation reliability is
better but not yet perfect (§5, §6).

## 2. How it is measured

- **`forge-metrics.csv`** — written by `ProducerService` (one row per forge):
  `ts_iso,slot,block_no,pool,total_ms,wake_ms,work_ms,sigma_ms,vrf_ms,kes_ms,enc_ms,append_ms,residual_ms,hash`.
  All stage splits come from `System.nanoTime()`; the `kes` window brackets
  `ForgeLoop.evolveTo` + body/header build + the KES sign (see `ForgeLoop.java:258-272`).
- **`forge-diffusion.csv`** — written by `DiffusionTracker`: forge → announce + the first
  ten pull timings, all relative to the forge instant.
- **`make forge-graph`** → `reports/bean-real-forges.pdf` (a 4-panel ggplot figure:
  per-block stack, mean±SD, share donut, propagation timeline). `reports/` is gitignored.
- **`📊 lat[30s]`** live line — adopted tip vs wall-clock and vs the best announced peer
  tip.

## 3. Forge latency: ~123 ms → ~7 ms

### 3.0 The baseline (bundle `b1561af0`)

Six real forges, before any of this work:

| block | total | wake | σ | kes |
|---|---|---|---|---|
| 4399616 | 160 | 68 | **79.9** | 6.2 |
| 4399679 | 115 | 48 | 61.5 | 1.1 |
| 4399714 | 134 | 82 | 48.4 | 0.6 |
| 4399735 | 107 | 41 | 59.9 | 1.4 |
| 4399765 | 143 | 63 | 74.6 | 0.5 |
| 4399877 | 77 | 44 | 27.2 | 1.0 |
| **mean** | **~123** | **~58** | **~58** | ~1.7 |

Two terms were ~94 % of the forge: **wake** (thread scheduling) and **σ-lookup** (stake
aggregation). One forge spent **79.9 ms = 50 %** of its 160 ms just looking up σ.

### 3.1 σ-lookup: ~58 ms → 0 (#58 — `EpochMemoizer`)

`tracker.poolDistributionForEpoch(epoch)` re-aggregated **~649 pools** on *every*
per-slot leadership check. But σ (a pool's relative stake) is **epoch-invariant** — it
comes from the frozen stake snapshot (`mark` at epoch *e* ≡ `set` at *e+1*; see
`LedgerState.poolDistributionForEpoch`). So we memoize it per epoch
(`node-app/.../node/EpochMemoizer.java`, `ConcurrentHashMap.computeIfAbsent`), wired in
`ProducerWiring` as `memoizedSigma`. **Catch-up safety:** the lambda returns `null` when
the distribution is empty (a not-yet-reached epoch just after a restart), and the
memoizer never caches `null` — so a transient miss can't poison the epoch with σ=0. A
present-but-pool-absent distribution is a genuine 0 and *is* cached.

**Result:** σ-lookup **79.9 ms → 0.000–0.001 ms** (cache hit). Confirmed on every
post-#58 forge.

### 3.2 wake: ~57 ms → ~12 ms (#65 — dedicated platform thread)

The producer's per-slot loop sleeps to each slot boundary. On a **virtual** thread its
unpark queued behind bean's *hundreds* of other virtual threads (peers ×
ChainSync/BlockFetch/KeepAlive/serve) waiting for a carrier, so it woke **~57 ms late**
under load — 47 % of forge latency. Moving the loop to a **dedicated platform thread**
(`Thread.ofVirtual` → `Thread.ofPlatform` in `ProducerService`) lets the OS schedule it
directly. One platform thread per pool (≤20) is cheap; it does CPU + brief I/O, never a
fan-out.

**Result:** wake **~57 ms → ~12–13 ms**.

### 3.3 wake: ~12 ms → ~1 ms (#71 — optional spin-to-boundary)

The residual ~12 ms is pure **`Thread.sleep` overshoot** past the boundary (OS timer
granularity). It is *variable* (a forge hit 2 ms, others 12–13 ms) — the signature of
scheduler jitter — and on `darwin-2` (macOS) it is **timer coalescing** (the OS batches
timer wakeups, adding ~10 ms). `--forge-spin-to-boundary` (default **off**) sleeps to
`--forge-spin-pre-boundary-ms` (default **15**) *before* the boundary, then busy-spins
(`Thread.onSpinWait`) the remainder for a precise wakeup. The pure split is
`ProducerService.sleepBeforeSpinMillis` (unit-tested). **Subtlety:** the pre-boundary
window must *exceed* the sleep jitter, else the sleep itself overshoots the boundary and
the spin never engages — 15 ms clears the observed ~12 ms. It is flag-gated because 20
pools busy-spinning every slot costs CPU.

**Result:** wake **~12 ms → 1 ms** (live BEAN6 4401660).

### 3.4 KES first-forge: ~30 ms → ~4.6 ms, steady ~1 ms (#73 — KES warm-up)

The *first* forge by each pool after a restart paid ~30 ms of `kes` (4400466 = 30.2 ms,
4400899 = 34.2 ms), while a long-running node signs in ~1 ms. **This was *not* key
evolution.** A `Sum6KES` key is regenerated fresh at the opcert's period on every start
and the first forge evolves it forward — but the live warm-up showed each opcert is only
**1 period** behind, so the evolution is a single `Sum6Kes.update`, not a long catch-up.
The real driver is the **first execution of the KES + crypto code path per JVM**
(class-load / JIT), proven by the order pattern:

| forge | order in its JVM | kes |
|---|---|---|
| 4400466 (BEAN6) | **1st** | 30.2 ms |
| 4400467 (JAVA0) | 2nd | 5.6 ms |
| 4400899 (BEAN7) | **1st** (fresh JVM) | 34.2 ms |

`ForgeLoop.warmKesKey(slot)` pre-evolves the key to the current period **on a background
thread at startup**, `synchronized` on the same monitor as `forgeSlot` so it never races
a forge. That exercises (class-loads / JITs) the evolve path off the critical path. It is
pure forward evolution — a no-op outside `(current, maxKesEvolutions)` — so it changes
only timing, never correctness.

**Result:** first-forge `kes` **30 ms → 4.6 ms** (≈ 85 %), and the 2nd/3rd warmed forges
ran **1.0 ms** (4401984, 4402207) — full steady state. The residual ~3.6 ms on the *first*
warmed forge is the **sign-path** first-use, which the evolve-only warm-up does not touch;
a one-line dummy sign in the warm-up would capture it (deferred — marginal on a 7 ms
forge).

### 3.5 The whole story, end to end

| bundle | optimizations live | forge | total | wake | σ | kes |
|---|---|---|---|---|---|---|
| `b1561af0` | none | baseline ×6 | ~123 | ~58 | ~58 | ~1.7 |
| `a4133d62` | #58 #65 | 4400466 (1st) | 50 | 13 | 0.001 | 30.2 |
| `a4133d62` | #58 #65 | 4400467 (2nd) | 15 | 2 | 0.001 | 5.6 |
| `d5dd119d` | +#67 #68 #69 | 4400899 (1st) | 52 | 12 | 0.001 | 34.2 |
| `7e362ee7` | +#71 #73 | 4401660 (1st) | **12** | 1 | 0.000 | 4.6 |
| `7e362ee7` | +#71 #73 | 4401984 (2nd) | **8** | 1 | 0.000 | 1.0 |
| `7e362ee7` | +#71 #73 | 4402207 (3rd) | **7** | 2 | 0.001 | 1.0 |

**~123 ms → ~7 ms steady state (~17×).** With every term collapsed, `append` (~3.5–5 ms,
the ChainDB write) and `kes` (~1 ms) are now the floor.

## 4. The adopt side: the orphan→wedge cascade is dead (#67/#68/#69)

A fast forge is pointless if it orphans *and* takes the node down with it. On `a4133d62`,
BEAN6 block **4400466 orphaned and then wedged the producer for 33 min** — a three-stage
cascade, each stage a distinct defect — each fix, its constant, and the live timeline
below.

- **Stage 1 — keepalive-masked ChainSync stall (the trigger).** The follow froze at block
  4400465 for ~6 min. The 60 s outbound read timeout (`Mux.setSoTimeout`) is **mux-level**;
  the KeepAlive mini-protocol (id 8) keeps SDUs flowing, so a peer that keepalives but
  stops serving RollForwards evades it (the mux died at **266 s**, not 60 s).
  **Fix #69** (`d5dd119d`, `FollowStallWatchdog` + `MultiPeerFollower.forceReconnectAll`):
  when the tip is frozen `> STALL_RECOVERY_MILLIS = 150 000` ms with peers present, force-
  close the live sessions so each `runPeer` reconnects (re-intersect via #67), breaking the
  hung read.
- **Stage 2 — the gate went blind (the bad forge).** `LiveEpochNonce.observeNetworkTip` is
  a running max; a stalled follow freezes it, so `ForgeSyncGate` read
  `networkTip − beanTip = 0` ("caught up") and forged on a 404-slot-stale tip → an instant
  duplicate-height orphan. **Fix #68** (`0afa6db1`): stamp each `observeNetworkTip`; when
  the signal is stale (blind follow) *and* the tip trails wall-clock by
  `> MAX_SLOTS_BEHIND_WALLCLOCK = 90` slots, refuse to lead. A *fresh* signal at the same
  tip still leads (genuine quiet stretch); the never-observed single-peer path stays
  fail-open. (`MAX_SLOTS_BEHIND = 50`, `NETWORK_TIP_FRESH_MILLIS = 90 000`.)
- **Stage 3 — the wedge (no recovery).** Post-forge, `chainDb.tip` was the orphan, and
  `openFragment` offered a **single** intersect point (our tip) → every peer
  `IntersectNotFound` → re-offer the same dead tip forever. **Fix #67** (`d5dd119d`):
  `ChainDb.recentCheckpoints` returns the tip plus exponentially-spaced ancestors
  (offsets 0,1,2,4,8,…; `MAX_INTERSECT_POINTS = 16`), so a peer matches the deepest common
  ancestor and its longer chain reorgs us off the orphan. A stale forge becomes a
  *survivable transient* instead of a brick.

These compose with the earlier diffusion work: the forge→diffuse fast path (#47), the
header→fetch→adopt inbound fast path (#48), and the churn/propagation fixes (#50/#60/#61 —
60 s read timeout, StickyPeers).

## 5. Live validation (on-chain)

| forge | bundle | total | adopt result |
|---|---|---|---|
| BEAN7 4400899 | `d5dd119d` | 52 ms | **ADOPTED** — first end-to-end proof; node did *not* wedge |
| BEAN6 4401660 | `7e362ee7` | 12 ms | **ADOPTED** (8 conf) |
| BEAN8 4401984 | `7e362ee7` | 8 ms | **ADOPTED** (353 conf) |
| BEAN6 4402207 | `7e362ee7` | 7 ms | **ORPHANED** (0-pull, lost a height race) — but **no wedge** |

The cascade fix held even through failure: 4402207 was forged during a window where #69's
watchdog had just fired (`STALL: tip frozen >150s … forcing reconnect`), it propagated to
**0 peers**, and a competitor took height 4402207 at slot 115330313 (**4 slots *after*** our
115330309). Our block orphaned — but the node re-anchored and kept following (no 33-min
wedge). That is exactly the designed behaviour: **a missed block, never a bricked
producer.**

## 6. What is still imperfect (the honest list)

- **0-pull propagation orphans under stall/churn.** 4402207 lost its height race purely
  because it reached no peers in time — the same 0-pull signature as #60. The lever is
  **not** more peers (we proved that: §7) but **peer stickiness by delivery speed** —
  keep the peers actually feeding us the tip across churn, instead of rotating ~40 % of
  the set every 60 s by recency. **Filed as #76.** This is the single highest-value
  remaining reliability item.
- **KES first-forge residual ~3.6 ms** — a dummy sign in the warm-up would erase the
  sign-path first-use. Marginal; deferred.
- **Spin CPU** — 20 pools busy-spinning ≤15 ms/slot; flag-gated, acceptable, but a
  leader-slot-only spin would remove even that.
- **macOS timer coalescing** inflates the wake floor on `darwin-2`; a Linux producer would
  likely sit nearer the 1 ms floor without the spin at all.

## 7. Dead ends and corrections (so we don't repeat them)

- **"KES is key-evolution catch-up"** — wrong. It is a per-JVM first-use (class-load/JIT)
  cost; the evolution is a single period (§3.4). The warm-up works regardless because it
  moves that first use off the forge path.
- **`--ledger-peers 40`** (#75) — *worse*, reverted. Two settled measurements: median lag
  ≈ baseline, **tail worse** (85–96 s spikes vs 74 s), churn **~2.5×** (~18 vs ~7 per
  cycle), and the churn got bad enough to **stall the follow** (#69 fired). More peers just
  means more connection thrash that rotates *serving* peers out — confirming #76's premise
  that stickiness, not count, is the lever.

## References

- **Forge code:** `node-app/.../forge/ProducerService.java` (loop, spin, metrics,
  warm-up trigger, `sleepBeforeSpinMillis`), `consensus/.../ForgeLoop.java`
  (`warmKesKey`, `evolveTo`, stage timing), `node-app/.../node/EpochMemoizer.java`,
  `node-app/.../node/ProducerWiring.java` (`memoizedSigma`, gate wiring).
- **Adopt code:** `node-app/.../node/ForgeSyncGate.java`,
  `node-app/.../node/LiveEpochNonce.java`, `node-app/.../node/FollowStallWatchdog.java`,
  `node-app/.../node/MultiPeerFollower.java` (`openFragment`, `forceReconnectAll`),
  `storage/.../ChainDb.java` (`recentCheckpoints`).
- **Commits (master):** `0afa6db1` (#68 gate liveness), `d5dd119d` (#67 multi-point
  intersect + #69 stall watchdog), `d07a7f37` (#71 spin-to-boundary), `7e362ee7` (#73 KES
  warm-up), `a4c50e6e` (reports/ default). σ-cache (#58) and platform thread (#65) landed
  earlier on the same branch.
- **Figure:** `make forge-graph CSV=<forge-metrics.csv>` → `reports/bean-real-forges.pdf`.
- **Adjacent:** [Chain sync & block adoption — where the time goes](chain-sync-and-block-adoption.md),
  [Peer-scaling sweep](peer-scaling-sweep.md).
