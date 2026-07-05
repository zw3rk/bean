---
type: Research
title: "Forge latency — where the time goes, and the ranked levers to cut it"
date: 2026-07-05
---

# Forge latency — where the time goes, and the ranked levers to cut it

**Date:** 2026-07-05 · **Networks:** Preview (:3001), Preprod (:3002), Leios/Musashi
(:3003) · **Producer:** `darwin-2` (one 16 GB / 8-core box running **all three**
producer JVMs) · **Data:** `forge-stage-detail-<net>.csv` + `forge-metrics-<net>.csv`
(WP3b stage split), rendered by `make forge-graph` → `reports/bean-real-forges.pdf`.

This measures **forge latency only** — `slot start → block bytes ready`, the pure local
compute + thread scheduling. The *other* half of "my block landed" (diffuse / adopt: the
height race + fork choice) is a separate axis covered in
[forge-adopt-latency.md](forge-adopt-latency.md) and
[forge-path.md](forge-path.md). A block forged in 2 ms still orphans if it does not
propagate in time; this doc is about not *adding* to that budget, and about the leios
latency tail that is large enough to matter on its own.

---

## Hard constraint — all three producers share ONE box (read this first)

> **All three block producers (preview, preprod, leios) run on the SINGLE `darwin-2`
> box (16 GB RAM, 8 cores) — by owner directive (2026-07-05), and this is NOT going to
> change.** There is no off-boxing option. Every lever below is designed to hold under
> **3-JVM co-tenancy on 8 cores**: nothing may assume a dedicated host, a spare core, or
> headroom that another producer isn't already using. In particular the leios
> latency-tail fix (**L3**) is explicitly **in-box only** — it tunes GC + JVM
> co-existence + forge-thread scheduling *within* the shared box; it must not be
> "solved" by moving a producer elsewhere.

This constraint is the whole reason the leios tail exists (§A.4) and the whole reason L3
is framed the way it is (§B.3). Keep it front-of-mind when reading the numbers: the
fixed algorithmic cost is already sub-2 ms on preview/preprod; what is left to win is
**host contention**, not computation.

---

## A. Where forge time goes (per-stage means, ms)

The forge is one `ForgeLoop.forgeSlot(...)` call
(`consensus/.../consensus/ForgeLoop.java:438`). Its slot→bytes time is split by
`System.nanoTime()` fences into the WP3b stages recorded in
`forge-stage-detail-<net>.csv` (`ForgeLoop.StageTiming`,
`consensus/.../consensus/ForgeLoop.java:116-152`). Per-stage means:

| stage | code anchor | preview | preprod | leios |
|---|---|---:|---:|---:|
| **vrf** (cache lookup + `isLeader` recompute) | `ForgeLoop.java:447-463` | **0.712** | **0.674** | **0.528** |
| kes_evolve (KES-window check + `evolveTo`; pre-warmed #73) | `ForgeLoop.java:483-493` | 0.022 | 0.006 | 0.008 |
| forge_gate (`forgeableAtSlot.test`; veto off ⇒ ~0 on leios) | `ForgeLoop.java:505-512` | 0.237 | 0.211 | 0.008 |
| tip_read (`chainDb.tip()` + chain position) | `ForgeLoop.java:516-525` | 0.018 | 0.014 | 0.173 |
| body_build (`BlockForge.body`) | `ForgeLoop.java:531` | 0.039 | 0.034 | 0.644 |
| body_hash_or_cert (body hash + Dijkstra/leios-cert select) | `ForgeLoop.java:559-597` | 0.094 | 0.054 | 1.241 |
| header_body (`BlockForge.headerBody`) | `ForgeLoop.java:600-613` | 0.016 | 0.016 | 0.016 |
| **kes_sign** (`BlockForge.forgeHeader` → `Sum6Kes.sign`, 448 B) | `ForgeLoop.java:614-615` | 0.332 | 0.314 | **2.611** (max 31.6) |
| enc (block assembly + hash + era wrap) | `ForgeLoop.java:636-662` | 0.023 | 0.016 | 0.365 |
| append (`chainDb.addBlock`) | `ForgeLoop.java:668-682` | 0.045 | 0.066 | 0.066 |
| **total** (p50 / p90, ms) | `forge-metrics-<net>.csv` `total_ms` | **2 / ~12** | **2 / 7.6** | **10.5 / 32** |

Anchors: `BlockForge.evaluateVrf`/`isLeader` at
`consensus/.../consensus/BlockForge.java:125-137`; the exact-arithmetic leadership
threshold (`taylorExpCmp` over `FixedPoint`) at
`consensus/.../consensus/LeaderElection.java:73-88`; the KES signer at
`crypto/.../crypto/Sum6Kes.java`; the append/settle path at `ChainDb.addBlock` (off the
critical path per #65).

### A.1 — `vrf` is the largest *fixed* stage, and it is not the VRF prove

The VRF-cache hit rate is **~100%** (live 2026-07-05: preview 49/49, leios 75/77), so the
expensive native VRF *prove* (~0.7 ms) is almost never paid on the announce path — the
#75 leadership schedule already proved that exact cert off-path and hands it back via
`ForgeLoop.LeaderVrfCache` (`ForgeLoop.java:249-267`, wired in
`node-app/.../node/ProducerWiring.java:965-990`). Yet the `vrf` stage is still
~0.7 ms. The residue is the **`isLeader` recompute at `ForgeLoop.java:463`**, which runs
*unconditionally* every forge — the `taylorExpCmp` exact-`FixedPoint` threshold
comparison (`LeaderElection.java:73-88`). The in-code comment
(`ForgeLoop.java:445-446`) calls this recompute "cheap"; the measurement says it is the
single biggest fixed cost on the path. That gap is exactly what lever **L1** closes.

### A.2 — kes_sign is the next fixed stage

`Sum6Kes.sign` (our MMM `Sum6KES Ed25519 Blake2b_256` composition, 448 B signature) is
~0.33 ms on preview/preprod — inherent and correct; there is no cheaper honest signer.
On leios it is 2.6 ms mean with a 31.6 ms max — that spread is **not** the algorithm
(§A.4).

### A.3 — preview/preprod are already near-instant

At **p50 = 2 ms** both are effectively done the moment the slot opens. The `wake` (OS
scheduler) and `append`/settle waits documented in [forge-path.md](forge-path.md) sit
*around* this compute; the compute itself is sub-2 ms and already dominated by two honest
fixed costs (`isLeader` + `kes_sign`). There is little algorithmic fat left on Conway
nets — L1/L2 shave the fixed floor, they don't fix a pathology.

### A.4 — the leios tail is contention, not computation

Leios p90 = 32 ms with **10.8 % of forges > 30 ms** (live 2026-07-05, 24/222), versus
**0.3 %** on preview (1/314) and effectively 0 on preprod. Every leios stage is inflated
(body_build 0.64, body_hash_or_cert 1.24, kes_sign mean 2.6 / max 31.6, enc 0.37) — a
uniform stretch across *unrelated* stages is the signature of **whole-JVM stalls**, not a
hot stage:

- **GC pauses** on the leios JVM (larger `-Xmx`, heavier Dijkstra block bytes).
- **3-JVM / 8-core host contention** — three producers plus their follow/diffusion
  virtual-thread pools competing for 8 cores under the §"one box" constraint. A forge
  thread that loses the CPU mid-`forgeSlot` stretches *every* remaining stage.
- **idle → burst JIT deopt** — leios forges in bursts with long idle gaps; a
  freshly-scheduled, de-optimized forge thread pays interpreter/warm-up cost the
  steady preview path never sees.

The fix is therefore a **JVM/scheduling** fix (L3), not an algorithm change — and by the
hard constraint it must be done **in-box**.

### A.5 — preprod's ~25-minute cold window (schedule build)

The per-epoch leadership schedule is built **off the forge path** by a serial VRF-prove
sweep over every slot × every σ>0 pool (`LeadershipSchedule` build loop,
`node-app/.../node/forge/LeadershipSchedule.java:131-146`; provider
`LeadershipScheduleProvider`, wired in `ProducerWiring.java:942-990`). On preprod this
sweep takes **~24.6 min single-threaded**. Until it finishes, every forge falls back to
the full live VRF-prove path (`LeaderVrfCache` misses ⇒ `BlockForge.evaluateVrf` at
`ForgeLoop.java:451`) — a **~25-minute cold window each epoch** with no cache. This is
why `forge-stage-detail-preprod.csv` was empty at capture time (preprod was mid-cold-
window / low forge cadence); the preprod stage means in §A are from the prior warm
capture. Lever **L5** parallelizes this sweep.

---

## B. Ranked levers

Each lever: **change → saving → risk**. Tracked as the issue numbers noted. Ordering is
by confidence × payoff, not raw ms.

### B.1 — L1 (#129): skip the redundant `isLeader` recompute on a VRF-cache hit — **SHIP FIRST**

- **Change.** On a `LeaderVrfCache` **hit**, the slot's leadership is *already decided*:
  the schedule cached a cert for this slot **only because** its
  `BlockForge.evaluateLeadership` returned `led = true` for this exact (slot, η, VRF key)
  — `evaluateLeadership` at `BlockForge.java:157-161`, cache-population in
  `LeadershipSchedule.java:139-146`. So the live recompute at `ForgeLoop.java:463`
  (`isLeader` → `LeaderElection.isLeader` → `taylorExpCmp`) reproduces a verdict we
  already hold. Skip it on a hit; keep the full recompute on a miss (fallback path
  unchanged).
- **Saving.** **≈ −0.5 ms** — roughly *halves* the fixed `vrf` stage (0.71 → ~0.2 ms).
  The exact-`FixedPoint` `taylorExpCmp` is the dominant residue there (§A.1).
- **Risk.** **LOW.** Provably safe: the cached cert *is* the schedule's proof of
  election, guarded byte-identical to a fresh prove by the cover-slot / η-match /
  VRF-key guards (`LeaderVrfCache` contract, `ForgeLoop.java:233-267`;
  `LeadershipScheduleProvider.certFor`/`statusFor`). A miss still recomputes, so the
  worst case is "no worse than today". The telemetry `vrf_cache_status` (`HIT` vs the
  miss reasons) already distinguishes the two branches.

### B.2 — L2 (#133): cheap forge veto gate (read tip + best-candidate once, as volatiles)

- **Change.** The forgeable/veto gate (`forgeableAtSlot`, `ForgeLoop.java:505-512`, the
  #137 late-spin) and the tip read (`ForgeLoop.java:516`) both touch chain state. Serve
  the veto decision from a **follow-updated volatile** `bestCandidateBlockNo` plus a
  single tip read, rather than re-deriving per forge. On preview the `forge_gate` stage
  is already 0.237 ms — the largest non-fixed stage after `vrf`/`kes_sign`.
- **Saving.** **≈ −0.2 ms** (collapses `forge_gate` + part of `tip_read`).
- **Risk.** **LOW-MEDIUM.** Correctness depends on the volatile being kept current by the
  follow path; a stale `bestCandidateBlockNo` could veto-skip a legitimate forge or fail
  to skip a born-orphan. Must preserve the #137 event-driven late-spin semantics
  (`event-driven-forge-veto.md`).

### B.3 — L3 (#134, IN-BOX ONLY): kill the leios latency tail

- **Change (all in-box, per the hard constraint):**
  1. **Warm the forge path** — keep the leios forge thread from idle→deopt across its
     bursty gaps (§A.4): periodic warm-up / `-XX:-UseCounterDecay`-class tuning, or a
     pinned platform forge thread that stays hot (the consolidated single forge thread
     already exists — `ProducerService.runConsolidated`, `ProducerWiring.java:993`).
  2. **Generational ZGC** on the leios JVM — `-XX:+UseZGC -XX:+ZGenerational` to cut the
     GC pauses that stretch every stage.
  3. **Per-JVM co-existence tuning** — bound each of the three JVMs' GC/JIT thread counts
     and heaps so they *sum* to 8 cores without oversubscribing (the leios JVM must not
     starve when preview/preprod are busy, and vice-versa).
  4. **Forge-thread priority** — raise the forge thread's scheduling priority so a slot
     leader isn't descheduled mid-`forgeSlot` by a sibling JVM's background work.
- **Saving.** The **biggest absolute win**: leios p90 **32 → ~5 ms**, and it directly
  buys leios *adoption* (a 32 ms forge that then loses the height race is an orphan; a
  5 ms one is not).
- **Risk.** **MEDIUM.** GC/scheduler tuning on a shared box has cross-effects — ZGC or a
  raised forge priority on leios must not regress preview/preprod forge latency or the
  follow/diffusion virtual-thread pools. Validate all three producers together; tune,
  measure, don't set-and-forget. **No off-boxing** is the standing constraint.

### B.4 — L4 (#4, speculative): pre-forge at S−Δ

- **Change.** Speculatively pre-build the body, pre-encode the header_body, and
  **pre-sign the KES** at slot `S − Δ`; at slot `S`, if tip + mempool are unchanged, emit
  the pre-signed block immediately; otherwise fall back to a full `forgeSlot`. Moves
  body_build + body_hash_or_cert + header_body + kes_sign *off* the critical instant.
- **Saving.** Leios **≈ −3–4 ms** off the announce instant (the four heaviest leios
  stages). Marginal on preview/preprod (they're already ~2 ms).
- **Risk.** **MEDIUM-HIGH.** Two invariants are load-bearing: (a) the emitted bytes must
  be **byte-identical** to what a full forge would produce (same cert, same body, same
  header), and (b) a KES period must **never be double-signed** — a speculative sign that
  is then discarded must not advance/burn the period such that the real forge re-signs
  the same period differently. Needs careful KES-state accounting (`Sum6Kes` evolution is
  monotonic; `ForgeLoop.evolveTo`).

### B.5 — L5 (#5): parallelize the schedule build

- **Change.** The per-epoch schedule sweep (`LeadershipSchedule.java:131-146`) is an
  embarrassingly parallel `pool × slot` VRF-prove loop, currently serial. Parallelize it
  across a **bounded** pool of workers.
- **Saving.** Preprod schedule build **24.6 min → ~3–4 min**, shrinking the per-epoch
  cold window (§A.5) proportionally — fewer forges paying the full live VRF-prove path.
- **Risk.** **LOW-MEDIUM**, gated on the §"one box" constraint: the worker pool must be
  **bounded** so it doesn't spike the 3-JVM / 8-core box and starve the live forge/follow
  threads during the build. Determinism is preserved (each (slot, pool) prove is
  independent; results are order-insensitive per `LeadershipSchedule`'s ascending
  reassembly at `:152-158`).

---

## Priority summary

| lever | issue | change | saving | risk |
|---|---|---|---:|---|
| **L1** | #129 | skip redundant `isLeader` on VRF-cache hit | −0.5 ms (halves `vrf`) | LOW — **ship first** |
| L2 | #133 | cheap veto gate via follow-updated volatiles | −0.2 ms | LOW-MEDIUM |
| **L3** | #134 | leios tail: warm path + ZGenerational ZGC + co-tenancy tuning + forge priority (**in-box**) | leios p90 32 → ~5 ms | MEDIUM — biggest win, buys adoption |
| L4 | #4 | speculative pre-forge at S−Δ | leios −3–4 ms | MEDIUM-HIGH |
| L5 | #5 | parallelize schedule build (bounded pool) | preprod 24.6 → ~3–4 min cold window | LOW-MEDIUM |

L1 + L3 together are the plan of record: L1 trims the fixed floor everywhere (cheap,
provably safe), L3 removes the leios contention tail (the largest absolute latency, and
the one that costs leios block adoption) — both **inside the one box**.

---

## Verification (2026-07-05, live re-measurement)

Re-measured directly from the darwin-2 CSVs (`forge-stage-detail-<net>.csv`,
`forge-metrics-<net>.csv`), not from an earlier capture:

- **Preview** stage means (n=49): vrf **0.712**, kes_evolve 0.022, forge_gate 0.237,
  tip_read 0.018, body_build 0.039, body_hash_or_cert 0.094, header_body 0.016, kes_sign
  0.332, enc 0.023, append 0.045. VRF-cache hit **49/49 (100%)**. total_ms p50 **2**,
  p90 **~12** (n=314); >30 ms = **1/314 (0.3%)**.
- **Leios** stage means (n=77): vrf 0.528, kes_evolve 0.008, forge_gate 0.008, tip_read
  0.173, body_build 0.644, body_hash_or_cert 1.241, header_body 0.016, kes_sign **2.611
  (max 31.6)**, enc 0.365, append 0.066. VRF-cache hit **75/77 (~97%)**. total_ms p50
  **10**, p90 **32** (n=222); >30 ms = **24/222 (10.8%)**.
- **Preprod**: `forge-stage-detail-preprod.csv` empty at capture (cold window / low
  cadence, §A.5); the preprod column in §A is from the prior warm capture. total_ms
  p50 2 / p90 7.6 from that capture.

Every preview/leios stage mean matches the analysis to three decimals; the leios >30 ms
tail (10.8%) confirms the "~11% > 30 ms" headline; the totals agree within rounding.

## References

- Code: `ForgeLoop.forgeSlot` + `StageTiming`
  (`consensus/src/main/java/com/zw3rk/bean/consensus/ForgeLoop.java`);
  `BlockForge.evaluateVrf`/`isLeader`/`evaluateLeadership`
  (`consensus/.../BlockForge.java:125-161`); leadership threshold
  (`consensus/.../LeaderElection.java:73-88`); KES signer
  (`crypto/.../Sum6Kes.java`); schedule build
  (`node-app/.../node/forge/LeadershipSchedule.java`,
  `LeadershipScheduleProvider.java`); producer wiring
  (`node-app/.../node/ProducerWiring.java:942-993`); telemetry writer
  (`node-app/.../node/forge/ProducerService.java`).
- Data + render: `forge-stage-detail-<net>.csv`, `forge-metrics-<net>.csv` (WP3b split);
  `scripts/forge-plots.R`; `make forge-graph` → `reports/bean-real-forges.pdf`
  (`Makefile:430`).
- Companion: [forge-cross-network-behavior.md](forge-cross-network-behavior.md) — why
  preview/preprod land and leios orphans (**tip currency, not latency**); the ms-tail here
  is negligible against a 52-slot tip gap.
- Related: [forge-adopt-latency.md](forge-adopt-latency.md) (the forge→adopt axis, the
  orphan→wedge cascade); [forge-path.md](forge-path.md) (`wake`/`append` bands, diffusion,
  mempool). Ops context: `event-driven-forge-veto.md` (the #137 veto), the darwin-2
  three-producer topology in [`CLAUDE.md`](../../../CLAUDE.md) §"darwin-2 producer ops".
