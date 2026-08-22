---
type: Research
title: "σ-7: the un-retired decentralisation parameter — why bean never signed on musashi"
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# σ-7: the un-retired decentralisation parameter (+ the fee-pot epoch skew)

**Status: root-caused, fixed (master `b4cf1058a`), formally verified against the pinned upstream
AND against the live network, deployed 2026-08-23.** The first live window after the from-genesis
rebuild: 78/78 peer votes resolved at their exact seat (0 recovered, 0 unrecoverable), 0 own-vote
drops — sustained at 360+ votes cast.

## Symptom

bean's Leios committee seat order permuted against the network's (seats 7–37 of 46, offsets −11..+6
in both directions), so `LeiosVoteTally` — correctly, after the block-98458 invalid-cert incident —
dropped bean's OWN vote from every certificate it assembled. bean voted, reached quorum on peer
votes, and never signed. Per-pool σ diverged ~0.2–0.9 % in both directions; on a 46-pool net where
every pool holds an identical 1e12 faucet delegation (adjacent seats separated by parts in 1e7,
order decided entirely by accrued rewards), that is the whole seat table.

## Root causes (verified against cardano-ledger `f3104f00f` / ouroboros-consensus `6dc84b8`, the
exact revs the musashi flake pins)

- **σ-7a — d never retired.** `RewardParams.d` was seeded from the shelley-genesis
  `decentralisationParam` — **1** on musashi (a `create-testnet-data` default) — and no live path
  updated it. From Babbage, cardano-ledger REMOVES d at the pparams level: `ppDG = to (const
  minBound)` (`Conway/PParams.hs:855`, `Dijkstra/PParams.hs:417`). bean's `d ≥ 0.8` caps
  (`Rewards.efficiency`, `Rewards.apparentPerformance`) therefore forced η = 1 and apparent
  performance = 1 for EVERY pool — erasing per-pool block-luck reward variance (the seat order) and
  globally over-crediting ΔR1. Invisible on preview/preprod: their geneses carry d = 0.
- **σ-7b — the fee pot consumed one epoch early.** bean's reward update consumed the LIVE
  `pots.fees()` at the boundary and zeroed the pot; upstream consumes the `ssFee` FROZEN at the
  previous boundary's SNAP (`rPot = ssFee <> deltaR1`, `PulsingReward.hs:139`) and debits by
  exactly that amount (`deltaF = −feesSS`, `IncrementalStake.hs:126`).
- σ-7e — the apparent-performance denominator σA now uses the go snapshot's own total active stake
  (`SnapShots.hs:418`), not a live-pool-filtered sum. σ-7f — the from-genesis path now seeds
  `poolDeposit` (POOLREAP refunds were silently skipped on genesis-seeded nodes).

## The fix (one commit, `b4cf1058a`)

`LedgerStateTracker`'s constructor retires d (the single choke point of every live path — genesis
boot, snapshot boot, checkpoint resume, warm-restart refold); the offline `GenesisStakingReplay`
drives `LedgerState` directly, manages d per epoch itself, and is untouched. `LedgerState` freezes
`rewardFeeSnapshot` with the mark; `RewardsCalculator.compute` takes the frozen fee explicitly;
application debits instead of zeroing. Requires a from-genesis rebuild on affected networks —
rewards are accumulated state.

## Verification — the formal model

`SpecRewardModel` (ledger-conway, test scope): an executable transcription of
`startStep`/`completeRupd` with its own exact-fraction arithmetic (deliberately independent of
production `Ratio`/`Rewards`), every equation cited. Validated three ways:

1. **Differential vs bean** (`SpecRewardModelDifferentialTest`): 250 randomized universes + the
   exact musashi regime — full per-credential reward maps, ΔT/ΔR/feesConsumed, bit-exact.
   Mutation-checked: forcing appPerf = 1, swapping the circulation denominator for active stake,
   and regressing to the live fee pot are each caught. (A +1 mutation on the 4.5e16 denominator is
   NOT caught — it is below the floor granularity of one lovelace; the agreement is < 1 ulp.)
2. **Against the live network**: the actual musashi node (nix-built from the pinned rev, synced on
   magic-164) dumps its ledger state; feeding its own go-snapshot/blocksBefore/pots into the model
   reproduces its `possibleRewardUpdate` EXACTLY — all three LeaderRewards to the lovelace, ΔT, ΔR,
   ΔF.
3. **Live votes as the current-epoch oracle**: every peer vote asserts the network's seat index;
   after the deploy every one resolves without recovery.

Pipeline regressions (each red with its fix reverted):
`Regression_sigma7_decentralisation_retired_on_the_live_tracker`,
`Regression_sigma7_reward_pot_consumes_the_frozen_fee_snapshot`.

## The oracle recipe (reusable)

- Build the network's own node from the revs its repo pins:
  `nix build github:intersectmbo/cardano-node/<rev>#cardano-node #cardano-cli` (darwin substitutes
  from cache.iog.io). Configs: `ouroboros-leios/testnet/config/`.
- The upstream node WEDGES on catch-up (missing ancient EB bodies — upstream LeiosFetch serves a
  bounded window; bean serves its full archival EB store, so adding a bean as a localRoot helps).
  The wedge is USEFUL: a local bean synced against the wedged oracle stops at the same block →
  stable, race-free comparison of the same generation.
- `cardano-cli query ledger-state` is the dump that matters: nesPd (`stakeDistrib`), all three
  snapshots WITH frozen per-pool params (cost/margin/pledge/owners/accountId/leiosKey!), pots,
  `possibleRewardUpdate`. **`query stake-distribution` is NOT nesPd** — it serves a mark-based
  projection whose denominator is CIRCULATION (maxSupply − reserves); comparing bean's nesPd
  against it manufactures phantom mismatches (an hour lost to 18-vs-5 "missing pools").
- bean side: `-Dcardano.bean.freeze.perpool=true` prints each epoch's frozen per-pool σ during a
  refold, unfiltered, with `[reg]`/`[UNREG]` and `[freeze-total]`. Generation mapping: bean's
  freeze "epoch N" = the snapshot frozen ENTERING N; nesPd(E) = bean's freeze E−1. When parsing the
  log, anchor the regex to the whole line — stdout/stderr interleave mid-line.

## Residuals

- **A one-time ~2.008e11 stake gap** (UTxO half of one credential, epochs ≤4 of this respin) plus
  two ~7e8 gaps, visible in early-generation comparisons; washed out by the current epoch (6/6
  cleanly-comparable pools at mark(19) match the oracle exactly; live votes prove current
  exactness). Root cause unfound — if seat mismatches reappear after a respin, dig here first.
- **σ-7c**: upstream reads go-snapshot-FROZEN pool params for rewards and stages re-registrations
  through `psFutureStakePoolParams` to POOLREAP; bean reads live params. Inert while pools do not
  change cost/margin/pledge/owners mid-flight. Documented in `RewardsCalculator`.
- The `query stake-distribution`-era N2C decode failure against bean's LSQ (Dijkstra era envelope)
  is unfixed.
