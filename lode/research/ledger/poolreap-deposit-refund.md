---
type: Research
title: "σ reward-half: the POOLREAP pool-deposit refund bean never credited"
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# The POOLREAP deposit refund — another σ reward-half credit bean missed

**Status:** **fixed + regression-tested.** `LedgerState.reapRetiredPools` now returns a retiring
pool's registration deposit to its reward-account credential at the epoch boundary, crediting the σ
reward half. Regression `Regression_poolreap_deposit_refund_sigma` (red→green); full `ledger-conway`,
`consensus`, `node-app` suites green.

## The task that led here, and the framing correction

The task was framed as a **σ under-count that DROPS a delegation activating exactly at an epoch
boundary** — the "mark/set/go freeze / self-frozen-mark drift" (the #35 / "#158-superseded"
hypothesis carried in the auto-memory). **That mechanism does not exist in bean, and the framing is
wrong** — established, not assumed, against cardano-ledger source + a synthetic test that drives the
real pipeline:

- **Source.** The leadership snapshot's `mark` is `incrementalStakeDistr` of the **live**
  DState/PState at the boundary (`eras/shelley/impl/.../Rules/Snap.hs:91-93`,
  `LedgerState/IncrementalStake.hs:202-234`), so **every within-epoch delegation is captured**; the
  only delay is the `mark → set` rotation (leadership reads `set`,
  `Shelley/Rules/NewEpoch.hs:172-198`; `go` is reward-only, `PulsingReward.hs:112`). A delegation
  applied in epoch `N-1` first governs leadership in epoch `N+1`. There is no "boundary drop".
- **Test.** `SyntheticSigmaExactnessTest.delegationPropagatesThroughMarkSetGoPipeline` (before the
  boundary) + the two added cases (`delegationAppliedAfterBoundaryIsNotInThatMark`,
  `deregistrationAfterBoundaryDropsFromNextMark`) drive bean's real `applyStakeCerts`/
  `applyTransaction`/`tickEpoch` → `poolDistributionForEpoch` and pass — the freeze captures a
  within-epoch delegation exactly and never drops it. `bean's freeze reads live state`, so a
  before-boundary cert is in the mark and an after-boundary cert is only in the next mark, by
  construction.

So the recurring "marginal canonical block false-rejected on σ" symptom is — as the whole
[σ-drift saga](../consensus/sigma-drift-saga.md) already showed — **a σ reward-half credit bean
does not apply**, never a lost delegation. σ-1 (block-count seed), σ-3 (withdrawal), and σ-4 (#158
gov-deposit return) were all reward-half or block-count; only σ-2 touched the delegation/VRF side
(a missing VRF key, not a dropped stake). This one is the same family.

## The bug (source-verified)

cardano-ledger **POOLREAP** (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/PoolReap.hs:124-185`):
when a pool retires at the boundary, its registration deposit (`psDeposits`) is **refunded to the
pool's reward-account credential** (`ppRewardAcnt`) if that credential is still a registered reward
account (`PoolReap.hs:145-152` partitions on `UM.member k (rewards ds)`), and applied to DState
rewards (`PoolReap.hs:175-178` `RewDepUView u0 ∪+ refunds`); otherwise it is **unclaimed** and goes
to the treasury (`PoolReap.hs:173-174` `asTreasury <+> unclaimed`). Because the refund enters the
reward balance, it becomes part of that credential's active stake in the **next** snapshot
(`IncrementalStake.hs:240-249` aggregates `rdReward` into stake).

**Timing:** EPOCH runs **SNAP → POOLREAP** (`Shelley/Rules/Epoch.hs:183-195`, Conway
`Conway/Rules/Epoch.hs:257-269`). SNAP freezes `ssStakeMark` from the pre-POOLREAP DState, so the
refund lands in the **next** mark, never the one frozen at the same boundary.

**bean's divergence:** `LedgerState.reapRetiredPools` removed the retiring pool from
`registeredPools`/`poolParams`/`currentPoolParams` but **never refunded the deposit** — and bean
tracked no pool deposit at all. So after any pool retirement, the operator's reward-account
credential was under-counted by the pool deposit in every subsequent σ.

## The fix

- `reapRetiredPools`, before dropping a due pool's params, reads its reward-account credential and —
  if `poolDeposit > 0` — refunds it: `mergeReward(rewardCred, poolDeposit)` when the credential is
  registered (`registeredStake`), else `treasury += poolDeposit` via `setPots` (both undo-logged, so
  a reorg across the boundary reverses it). It runs after `freezeLiveSnapshot` in `tickEpoch`
  (SNAP-before-POOLREAP), so the credit reaches the next mark.
- `LedgerState.seedPoolDeposit` + a `FullNodeMain` seed from the snapshot's `poolDeposit` pparam
  (idx 6). A **flat** parameter is byte-exact with cardano-ledger's per-pool `psDeposits` while
  `poolDeposit` is constant — it is a fixed 500 ADA on every Cardano network and has never changed;
  a per-pool `psDeposits` refinement would only matter on a chain that altered it.

## Scope / residual

This closes the **pool-deposit** reward-half credit. The likely larger driver of a late-epoch
marginal false-reject (100k-ADA class, matching the #158 magnitude) is the **enacted** gov-action
deposit return: Conway returns a `gasDeposit` to its return account for **both expired and enacted**
actions (`Conway/Rules/Epoch.hs:318-326`, an enacted action removed via `rsRemoved` at
`Ratify.hs:326-334`, returned at the **enactment** epoch), whereas bean's `refundExpiredProposalDeposits`
handles **only expiry**. Wiring the enacted-action deposit return into the σ path is gated on the
RATIFY-enact flip (`-Dcardano.bean.ratify.enact`, default off, not yet connected to `LedgerState`),
so it is **not** part of this minimal fix — tracked as the next σ reward-half item. Consequently this
change alone does **not** yet justify removing the `-Dcardano.bean.peer.leadership.off` follow-path
kill-switch; that stays until the enacted-deposit return lands and a re-fold across the affected
boundaries is clean.

## Cross-refs

- [sigma-drift-saga](../consensus/sigma-drift-saga.md) — the σ defect map (this is σ-5).
- [sigma-undercount-158-rca](sigma-undercount-158-rca.md) — the σ-4 gov-deposit (expiry) return.
- `Regression_poolreap_deposit_refund_sigma`, `SyntheticSigmaExactnessTest` (ledger-conway).
