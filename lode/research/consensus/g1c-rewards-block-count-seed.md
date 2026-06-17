---
type: Research
title: "G1c-rewards-live — the σ-drift root cause: bootstrap discards `nesBcur` (2026-06-16)"
---

# G1c-rewards-live — the σ-drift root cause: bootstrap discards `nesBcur` (2026-06-16)

RCA + fix for the **sporadic (~0.9%) leadership-header divergence** that appeared a
few epochs after bootstrap from a Mithril Conway snapshot (the `G1c-rewards-live`
gap, [block-producer-readiness.md](../../plan/block-producer-readiness.md) row G1/G2;
the *reward* half of "full ledger state beyond UTxO").

> Distinct from the **η/nonce** drift in
> [g1-nonce-soak-2026-06-15.md](g1-nonce-soak-2026-06-15.md): a wrong epoch nonce
> fails *every* leader-VRF check (100% divergence past the boundary) and was addressed
> by the live-follow-η keystone fix. A wrong **σ** (stake distribution) only flips the
> small fraction of slots whose VRF value sits near the per-pool threshold — the
> *sporadic* ~0.9% signal this note explains.

## Symptom

A node bootstrapped from a snapshot at epoch *e* validated headers cleanly through
*e* and one or two epochs past it, then began rejecting a small, **non-uniform**
fraction of headers the network accepted — i.e. its computed σ for *some* pools was
slightly **too low**. A *recent* snapshot (≤1 epoch before the forge epoch) hid it,
because σ for the forge epoch comes straight from the snapshot's *stored* stake
snapshots; an older snapshot exposed it once the node had to evolve σ itself.

## Root cause

`FullNodeMain.buildLedgerStateTracker` seeded the **previous** epoch's per-pool block
counts (`nesBprev`, `seedBlocksPrevEpoch`) but **not the current** epoch's
(`nesBcur`). A Mithril snapshot sits near the **end** of its epoch, so `nesBcur`
already holds almost the whole epoch's blocks. Measured against two consecutive-epoch
Preview snapshots (`BlockCountSeedDriftIT`):

| Quantity | Value |
|---|---|
| snapshot@1329 `nesBcur` (epoch 1329 blocks so far) | **3336** across 70 pools |
| snapshot@1330 `nesBprev` (epoch 1329 blocks, **full** — the oracle) | **3362** across 70 pools |
| bean's `nesBprev` after the 1329→1330 boundary, **without** the seed | **0** (total collapse) |
| bean's `nesBprev` after the boundary, **with** the seed | **3336** (→ 3362 once the live follow adds the post-snapshot tail) |

The chain of consequence: at the first boundary the rotation `nesBprev ← nesBcur`
carried the (almost-)empty count; the reward calculation two epochs out then read
~zero blocks for every pool and under-credited rewards in proportion to the blocks
each pool *actually* made. Rewards are a per-pool, **non-uniform** addition to active
stake, so under-crediting them shifts the σ **ratio** — lowering it for the pools that
earned the most. That is exactly a sporadic, per-pool, σ-too-low divergence; it does
not show up in a single-boundary reward cross-check (which uses the snapshot's
*stored*, exact `nesBprev`), only in multi-epoch self-evolution.

Why a recent snapshot still forges correctly: σ for epoch *e+1* is the snapshot's
stored `mark`; the first **self-frozen** mark (hence the first σ that can drift) is
two boundaries out. BEAN1's single epoch-1330 leader slot was reached before that, so
the deploy was unaffected — but sustained multi-epoch operation needs the fix.

## Fix

- `LedgerState.seedBlocksThisEpoch(Map)` — seed `nesBcur` (mirrors
  `seedBlocksPrevEpoch`). The live follow then keeps counting from the snapshot point
  forward (`LedgerStateTracker.applyBlock` → `recordBlock`, guarded to fire only for
  blocks strictly after the resume point), so `blocksThisEpoch` reaches the epoch's
  full count with **no double-count** (seeded blocks are ≤ snapshot point, live blocks
  are >).
- `FullNodeMain.buildLedgerStateTracker` calls it:
  `ls.seedBlocksThisEpoch(SnapshotLoader.loadBlocks(state, false))`.

## Verification (offline)

- `BlockCountSeedDriftIT` — seeds a `LedgerState` exactly as the bootstrap does, crosses
  the boundary, and asserts post-boundary `nesBprev` reproduces the snapshot's
  `nesBcur` (3336) and lands within the tail of the oracle (3362); the un-seeded path
  collapses to ~0. Uses two consecutive-epoch local snapshots
  (`-Dsnapshot.state.e=…`, `-Dsnapshot.state.e1=…`; skips if absent).
- `Regression_nesbcur_seed_block_count_drift` — self-contained: seeded `nesBcur` +
  live-recorded blocks survive the boundary as `nesBprev`, never just the live
  remainder.
- `LedgerStateCrossCheckIT` still green (2/2) — the single-boundary reward calc /
  `nesRu` match is unchanged; the fix only adds the missing seed.

**Still gated:** the definitive proof is a ≥2-epoch zero-divergence **live soak** from
an older snapshot (the case that previously drifted), which is infra/time-gated. The
offline evidence above pins the mechanism and shows the seed eliminates the
block-count collapse that caused it.

See [[g1-nonce-soak-finding]], [[producer-spine-q1-q4-complete]], rewards math in
[../ledger/rewards.md](../ledger/rewards.md).
