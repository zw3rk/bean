---
type: Research
title: "Multi-peer follow wedge: leadership false-reject + the σ-settled frontier (#149)"
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# Multi-peer follow wedge: leadership false-reject + the σ-settled frontier (#149)

## UPDATE 2026-06-24 — corrected RCA (Koios-proven); supersedes the "catch-up mark race" below

A live diagnostic + Koios cross-check overturned the original hypothesis (and a wrong "σ total" premise):

1. **bean's σ aggregation is CORRECT.** A controlled **fresh fold** (db/preview cleared, `freeze-diag`)
   reproduces Preview's real ~46% active-stake drop at epoch 1337 byte-for-byte:
   bean `mark-1336 = 1,669,149,916,092,820` = Koios `active_stake(1337) = 1,669,339,628,385,152`
   (~0.01%); per-pool likewise (pool1397kpa7 = 11.187 M ADA vs Koios 11.183 M, 0.04%). The earlier
   "σ wrong vs canonical 1.669 B" was a misread — **1.669 B *is* the correct post-drop total**.
2. **Wedge cause #1 — RESUME σ desync (#157).** A *resume* (kept db/preview) seeds the ledger
   delegation/reward state from the snapshot (epoch 1332, pre-drop) while the UTxO overlay resumes at
   the tip, so the mid-history stake change (during epoch 1334) is never applied → σ stuck at the
   pre-drop 3.09 B (2× high) → leadership false-rejects a canonical block (BEAN3 @ 115524522) → wedge.
   A fresh fold is immune.
3. **Wedge cause #2 — per-pool stake UNDER-COUNT (#158).** A fresh fold still false-rejects two
   consecutive canonical epoch-1337 blocks (4411743 pool1mzgwayk @ 115598696; 4411744 pool1397kpa7 @
   115598723) on "leader value not below the σ threshold." **UPDATE 2026-06-25 — proven, supersedes the
   "leader-value / NonIntegral precision" guess below.** From the captured reject diag
   (`/tmp/bean-local-A6.log`: `σ=11186900733243/1669149916092820 f=1/20
   leaderValue=0x16a47ab2…fc30f8`) + 80-digit arithmetic + Koios:
   - The **threshold stack is bit-exact and exonerated** — `taylorExpCmp` is a line-exact port of
     cardano-ledger `NonIntegral.hs`, `FixedPoint` is exact `Data.Fixed E34` (10³⁴ floor-`div`),
     leaderValue is crypto-verified (HeaderValidator checks vrfOutput vs the VRF proof first), and
     **exact real-number arithmetic AGREES bean should reject _given its σ_** (p=0.000345497 >
     thr=0.000343717). So it is **NOT** the leader value and **NOT** NonIntegral precision.
   - It **IS** a σ/stake bug: bean's epoch-1337 leadership snapshot **under-counts** pool1397kpa7 by
     ~100k ADA (bean 11,186,900,733,243 vs Koios `active_stake(1337)` 11,286,901,004,536). σ: bean
     0.0067022 < break-even σ* 0.0067369 < Koios 0.0067613 → Koios LEADS (canonical), bean rejects.
   - **Same root as the −189.7k total residual** — the total active stake is short 189,712,292,332
     lovelace and this one pool is **53 %** of it. **Pinned offline (no oracle/fold) to ONE
     base-address delegator** (`key:104b7df27…` = `stake_test1uqgykl0j0…`) whose stake grew +100,201
     ADA at epoch 1335 (a UTxO change) that bean's **incremental per-credential stake** dropped — an
     `IncrementalStake` drift (#159 family). The persisted snapshot loads correctly (= Koios); only
     the **self-frozen** mark drifts, so it is **not** the freeze summation itself and **not** the
     reward calculator. **Full RCA:** [sigma-undercount-158-rca](../ledger/sigma-undercount-158-rca.md).

The σ-settled frontier (below) is correct and still wanted, but is **orthogonal** to both — it does not
fix the resume desync or the marginal leader-value reject. Interim to keep the producer up:
`-Dcardano.bean.peer.leadership.off` (skips the per-header leadership threshold; from-genesis omits it
anyway) on a **fresh fold** (correct σ ⇒ the producer's own forge is correct). Full enforcement returns
once #157 + #158 land.

---

## Symptom

A producer re-folding Preview from a ~5-day-old snapshot **wedged** during catch-up: the tip
froze at block 4411743 (slot 115598696), and bean **banned every peer** (62 distinct IPs) for an
`invalid/non-linking header at slot 115598723`. CPU 82 % idle, `swapouts=0` — not slow, not
resource-bound. The same bundle's predecessor (`c865f193`) had caught up from the same snapshot
without wedging.

## RCA (proven, not assumed)

1. **Not a fork.** Koios confirms bean's stuck tip (4411743) *and* the next block (4409585 @
   115524522, the actual reject) are **canonical**. So `CandidateFragment.extend`'s link check
   passed; it failed on `verifier.verify`.
2. **The failing check is LEADERSHIP.** A flag-gated diagnostic (`-Dcardano.bean.header.diag`,
   committed) printed: `REJECT slot 115524522 LEADERSHIP (leader value not below the σ threshold;
   σ=100000805539/309321793977354)`, `opcertOk=true cryptoOk=false leadershipChecked=true`. The
   ocert/KES/VRF chain passed; only the leader-stake threshold failed — for **BEAN3's own on-chain
   block** (issuer `f1944857489a…`), with a σ too small.
3. **Not a code regression.** `PeerHeaderValidator`, `HeaderValidator`, the σ pipeline, and the
   `setLiveDistribution` wiring are byte-identical `c865f193 → 62e6f513` (the only σ-area commit is
   test-only). It is a **timing race intrinsic to the header-first follow**: the per-peer header
   validator validates an epoch's headers *ahead* of the ledger fold that settles that epoch's
   stake distribution. `LedgerState.poolDistributionForEpoch` serves the `set` for `current` and the
   **`mark`** for `current+1`; during catch-up it returned the fresh `mark`, which a reorg can still
   re-freeze (the [σ-drift / self-frozen-mark-drops-delegations](../../../) #35 class) and which
   under-counted BEAN3 → the threshold rejected a canonical block → banned the network → wedge.
   Non-deterministic; the old node's catch-up simply won the race.

## Why from-genesis is immune

`FromGenesisSync` does **not** check leadership at all — it is "the ledger + structural-continuity
sync; consensus (header) enforcement is layered separately" (no `HeaderValidator`/leadership call in
the `sync/` package). Settled history is canonical, crypto-verified, and agreed by many peers;
leadership earns its keep at the **live tip**. So the wedge is specific to the multi-peer live
follow's per-header leadership check.

## Fix: a σ-settled frontier (data-flow, race-free)

`PoolDistributionSource` publishes a monotonic frontier `leadershipSettledEpoch()` — the highest
epoch whose leadership σ snapshot is **beyond the rollback horizon** (immutable):

```
c = ledger currentEpoch, t = folded tip slot
leadershipSettledEpoch = (t − firstSlotOf(c) ≥ 3k/f)  ?  c+1  :  c
```

The `set` (σ for `c`, frozen at the start of `c-1`) is always ≥ one epoch deep ⇒ always covered.
The `mark` (σ for `c+1`, frozen at the start of `c`) is covered only once the start of `c` is `3k/f`
slots deep (`= 0.3·epochLength`, since `epoch = 10k/f`).

`PeerHeaderValidator.verify` asserts the leader-stake threshold **only for `headerEpoch ≤
leadershipSettledEpoch()`**; beyond it, it verifies the σ-independent ocert/KES/VRF chain only
(`checkLeadership=false`, the existing path). So:

- **Races are impossible.** A leadership *reject* is only ever computed against a σ the frontier has
  proven immutable — never the transient `mark`. The read is consistent (the tracker is
  synchronized) and the frontier never uncovers a k-deep epoch.
- **Full enforcement in the sensible window.** At/near the live tip the frontier always covers the
  current epoch (and, once `3k/f` deep, the boundary into `c+1`), so leadership is enforced exactly
  where it distinguishes a real block from an attacker's. Only *deep* catch-up skips it — matching
  from-genesis.
- **Non-breaking.** The interface methods are `default`: a static/snapshot source returns
  `MAX_VALUE` ("always settled" = today's always-assert). Only the live `LedgerStateTracker`
  overrides with the real frontier.

Pure `LedgerStateTracker.settledEpoch` is unit-tested; `PeerHeaderValidator` has +/- gate tests and
a regression (`regression149_…`): a canonical block is admitted while its epoch is unsettled (no
false-reject), and rejected once settled. Commits: `d6c62018` (diagnostic), `46b62918` (fix).

## Residual

If a future capture shows the reject came from the settled `set` (not the catch-up `mark`), the
frontier gate is insufficient and there is a deeper stake-aggregation under-count to fix (#35
family, tracked as #156). The live diagnostic available so far points at the `mark`/catch-up case.
