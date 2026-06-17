---
type: Research
title: "Conway epoch rewards (verified bit-exact)"
---

# Conway epoch rewards (verified bit-exact)

How `cardano-bean` recomputes a Conway epoch's rewards and how we verified it.
Code: [`Rewards`](../../../ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Rewards.java)
(pure formulas) and
[`RewardsCalculator`](../../../ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/RewardsCalculator.java)
(orchestration). Upstream oracle: the ledger's `createRUpd`
(`cardano-ledger`) and Amaru's
`crates/amaru-ledger/src/summary/{rewards,stake_distribution}.rs`.

## Inputs and timing (the lifecycle)

Rewards for an epoch are computed two epochs later, and the inputs are drawn
from **different snapshots** (Amaru's `rewards.rs` lifecycle diagram):

| Input | Source | In our snapshot |
|---|---|---|
| stake distribution + pool parameters | `snapshot(e)` — the **`go`** snapshot | `loadStakeSnapshot(state, 2)` + `loadPoolParameters(state, 2)` |
| pool performances (blocks) | the epoch's block counts | **`nesBprev`** — `loadBlocks(state, true)` |
| treasury / reserves / fees | current `AccountState` + `ssFee` | `loadPots(state)` |
| ρ, τ, a0, nOpt | protocol parameters (idx 8–11) | `loadRewardParams(state)` |

The block source is **`nesBprev`** (the previous epoch's blocks — the epoch
that completed before the calculation began), confirmed empirically: it is the
count that makes the treasury/reserve identities match the oracle.

## Formulas (post-decentralisation, d = 0)

- `efficiency η = blocks · (1/f) / epochLength`, capped at 1.
- `incentives (ΔR1) = floor(min(1,η) · ρ · reserves)`.
- `totalRewards = incentives + fees`; `treasuryTax (ΔT1) = floor(τ · totalRewards)`;
  `availableRewards = totalRewards − treasuryTax`.
- `totalStake = maxLovelaceSupply − reserves` — the denominator for every
  relative-stake / pledge / saturation term. **`activeStake`** (Σ stake
  delegated to registered pools) appears **only** in apparent performance.
- Per pool: `apparentPerformance = (n_pool/n_total)·activeStake/poolStake`;
  `optimalReward = R/(1+a0)·(s′ + p′·a0·(s′−p′·(z0−s′)/z0)/z0)` with
  `z0 = 1/nOpt`, `s′,p′ = min(z0, relStake|relPledge)`;
  `pot = floor(apparentPerformance · optimalReward)` if `pledge ≤ ownerStake` else 0.
- `leaderReward = pot` if `pot ≤ cost`, else `cost + floor((m + (1−m)·s/σ)·(pot−cost))`.
- `memberReward = floor((1−m)·(pot−cost)·t/σ)`, 0 if `pot ≤ cost`; owners get
  leader rewards, never member rewards.
- `ΔR (reserve depletion) = incentives + effectiveRewards − availableRewards`;
  `ΔT = treasuryTax`. The large unspent remainder returns to the reserves.

Exact-rational arithmetic ([`Ratio`](../../../ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Ratio.java)),
floored to lovelace only at the ledger's rounding points.

## Two ledger subtleties (surfaced by the oracle)

1. **`nesBprev`, not `nesBcur`** — see timing above.
2. **A pool that produced blocks always credits its operator, even when the
   leader share floors to 0.** The ledger's `mkPoolRewardInfo` processes every
   pool with `blocks > 0`; a pledge-unmet pool (pot = 0) still inserts a 0-entry
   for its reward account. Surfaced by a Preview pool with 44 blocks and an
   empty owner set → ownerStake 0 < pledge → pot 0 → a `0` reward entry that the
   oracle keeps. So the leader gate is **"made blocks"**, not `pot > 0`.

## Snapshot pool reward-state row (non-canonical)

The `go` snapshot's second field is `{poolId => row}` where `row` is a
**10-element** array (decoded from the bytes; *not* the canonical 9-field
`PoolParams` group):

```
[ stake, relativeStake(tag30), owners(set258), otherStake, vrf(32B),
  pledge, cost, margin(tag30), _, rewardAccount([tag,hash] credential) ]
```

We keep owners/pledge/cost/margin/rewardAccount; stake and relativeStake are
recomputed from the combined stake map (see [snapshot-format.md](snapshot-format.md)).

## Verification (the oracle)

`SnapshotLoaderIT.perCredentialRewardsMatchRewardUpdate` recomputes the rewards
and compares to the snapshot's own node-computed `nesRu` (the complete reward
update). For Preview epoch 646: **all 3,879 per-credential rewards match**,
`effectiveRewards = 209491206408`, `ΔT = 5009037006501`, `ΔR = 5218015081261`
— all bit-exact. No external `cardano-node` build is required: the snapshot's
`nesRu` (per-credential) and `PoolDistr` (per-pool stake) are the oracles.
