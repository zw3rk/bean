---
type: Research
title: "Reward calc: the decentralization (d) factor in η — pre-Conway era-gating"
---
# The decentralization parameter in the epoch reward η

For the from-genesis staking ledger (lode/plan/staking-ledger-from-genesis.md
#42), bean's reward calc must run for the **pre-Conway** eras (Shelley→Babbage),
which ran with the decentralization parameter **d > 0** and a BFT overlay. bean's
`Rewards.efficiency` hardcoded `d = 0` (correct only for Conway). This note pins
the exact formula so the gating is not guessed.

## Authoritative source

cardano-ledger `Cardano.Ledger.Shelley.LedgerState.PulsingReward` `startStep`
(verified locally, lines 139-148 — foundational, unchanged since Shelley 2020):

```haskell
d = unboundRational (pr ^. ppDG)                       -- decentralization param, a unit interval
expectedBlocks =
  floor $ (1 - d) * unboundRational (activeSlotVal asc) * fromIntegral slotsPerEpoch
blocksMade = fromIntegral $ Map.foldr (+) 0 b'         -- blocks made by stake pools this epoch
eta
  | unboundRational (pr ^. ppDG) >= 0.8 = 1            -- the d ≥ 4/5 cap
  | otherwise = blocksMade % expectedBlocks            -- a Rational; uncapped here
-- deltaR1 = floor( min 1 eta * rho * reserves )       -- the min(1,·) is applied here
```

So, precisely:

- **`expectedBlocks = floor( (1 − d) · asc · slotsPerEpoch )`** where `asc` is the
  active-slot coefficient `f` (bean: `f = 1 / slotCoeffInverse`), so
  `expectedBlocks = floor( (1 − d) · epochLength / slotCoeffInverse )`.
- **`η = (d ≥ 0.8) ? 1 : blocksMade / expectedBlocks`** — uncapped otherwise.
- **`min(1, η)`** is applied in the monetary-expansion pot `ΔR1`, *not* inside η
  (bean already does this in `Rewards.incentives`: `Ratio.ONE.min(efficiency)`).

Conway: `d = 0` ⇒ `expectedBlocks = floor(f · epochLength)` and `η = blocksMade /
expectedBlocks` — bean's existing behaviour, preserved exactly.

## bean change (#42 core)

- `Rewards.efficiency(blocksMade, slotCoeffInverse, epochLength, Ratio d)` — the
  d-aware overload; the old 3-arg form delegates with `d = Ratio.ZERO` (Conway).
- `RewardParams` gains a `d` field; the 4-arg constructor defaults `d = ZERO`
  (Conway), so `SnapshotLoader` (Conway snapshots) is unchanged.
- `RewardsCalculator.compute` passes `rp.d()` to `efficiency`.

**Still pending for full pre-Conway reward correctness** (later #42 steps): read
`d` from the **pre-Conway pparams** (a separate positional index, absent in
Conway) into `RewardParams`; the **overlay** block-production attribution (overlay
slots' blocks are made by genesis delegates, not pools — they simply don't match a
registered pool, and the `(1−d)` factor already accounts for the expected overlay
fraction); and **MIR** (tag 6) payouts to pots before the reward calc.
