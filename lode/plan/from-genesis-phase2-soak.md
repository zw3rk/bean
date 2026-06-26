---
type: Plan
title: "From-genesis phase-2 validation soak — increment plan"
---

# From-genesis phase-2 validation soak — increment plan

Implements [ADR-0027](../decisions/0027-from-genesis-phase2-soak.md). Extends the
from-genesis multi-era replay ([sync-from-genesis.md](sync-from-genesis.md),
[staking-ledger-from-genesis.md](staking-ledger-from-genesis.md)) with phase-2:
re-check every script in history vs the chain's `is_valid`, at disk speed.

**Gate (per ADR-0027):** HARD = 0 dangerous (`VALID but is_valid=false`) over the
full history; TARGET = 0 divergences (byte-exact). Staged Conway-first (the
A7-relevant deployed-script path), then all-era backfill.

## Reuse map (what already exists)

| Need | Source |
|---|---|
| Block iteration + era tagging + UTXOW + **full UTxO carried from genesis** | **`GenesisReplayMain`** (confirmed: seeds the AVVM/Byron genesis UTxO, carries it across Byron→Shelley→… + the segwit eras, validates UTXOW + ADA conservation; pre-sized for ~12M mainnet entries; `--dump-utxo`/`utxoSize()`) — **the concrete phase-2 wiring point** |
| UTxO scale | `GenesisReplayMain`'s UTxO map is on-heap; preprod (~4.1M entries) fits a `GENESIS_HEAP=18g` heap (the `genesis-ratify` pattern). Mainnet (~12M) → the off-heap `RawUtxoStore`/`LsmUtxo` (ADR-0022) is the eventual store; deferred until preprod/preview pass. |
| per-PV cost model | A4 `Phase2Validator.costModelFor` + `CostModels` |
| ScriptContext + validRange POSIX | `ScriptContextBuilder` + `SlotTime` (the `8b228174` fix) |
| phase-2 eval + is_valid compare | `Phase2Validator.evaluateScripts` + `BlockValidator.phase2Divergences` |

The **only new code** is the phase-2 hook in `GenesisReplayMain`'s replay loop +
the **cost-model sourcing**. `GenesisReplayMain` today carries only a constant
`--key-deposit`, **not** the evolving pparams/cost_models — so phase-2 needs the
cost model sourced explicitly. Two options, staged:
- **First pass (Conway):** seed the deployed V3 cost model statically (from a
  Conway snapshot's pparams, as the A6/preprod windows did with 0 divergences) — a
  `cost_models`-change gov action inside the span is the only thing this misses,
  which would surface as a divergence (a finding, like the gov-pparam-staleness fix).
- **Correct:** track `cost_models` via the gov enactor across boundaries (the
  `GovernanceTracker`/`GovernanceEnactor` path the live follow already uses).

## Increments

- [x] **Incr 1 — Conway-first scaffolding. DONE (master `e32b07d3`).** `--phase2` mode on
      `GenesisReplayMain` + `Phase2GenesisSoak`: per Conway script tx, resolve from the
      carried UTxO, static V3 cost model, `SlotTime` (`8b228174`), `Phase2Validator`,
      compare to `is_valid`. +/- fixture test. The soak then caught + fixed an all-era
      decode bug (`BlockView` is Conway-only → crashed on Shelley) with a regression.
- [x] **Incr 2 — full from-genesis Conway soak (preprod). DONE 2026-06-25.** `make
      genesis-phase2` over all 5853 preprod chunks (6.0M txs, 3h34m): phase-1 **0
      violations**; phase-2 **0 dangerous / 0 threw** over 3.47M redeemers (2.27M Conway
      script txs), **79.1% byte-exact**, 20.9% safe-direction. The safe-direction residual
      is **cost-model only** (not ScriptContext): V2 = the variant-E fallback (Incr 4),
      V3 = the STATIC snapshot cost model vs the per-epoch evolved model. Report:
      ../reports/2026-06-25-from-genesis-phase2-soak-preprod.md.
- [~] **Incr 2.5 — per-epoch cost-model tracking. CODE-COMPLETE (the soak re-run is the
      orchestrator's).** The G2 V3 residual is the static-seed limitation: now the soak tracks
      `cost_models` per epoch via the **same governance state machine the live follow uses**.
      `Phase2CostModelTracker` (node-app) seeds the gov-state/pparams self-contained from the genesis
      files (the `GenesisStakingReplay.enableSelfContainedRatify` path, V3 base from
      `conway-genesis.json`'s `plutusV3CostModel` or a `--conway-snapshot` override), folds a
      `GovernanceTracker.forMonotonicReplay()` across the replay's blocks, and at each Conway boundary
      the recurring enactment applies any ratified `cost_models` ParameterChange (`Enact`, key 18 →
      array idx 15) to the served pparams — re-parsed (`SnapshotLoader.protocolParamsFromArray`) into
      the per-epoch `ProtocolParams` the soak passes to `Phase2Validator.evaluateScripts`.
      `Phase2GenesisSoak` selects the cost model active at each block's epoch (`paramsForBlock(slot)`);
      `--conway-snapshot` stays an optional override/fallback. Wired via `GenesisReplayMain --phase2`
      + the `make genesis-phase2` SHELLEY/ALONZO/CONWAY_GENESIS args. Regression
      `Regression_from_genesis_phase2_per_epoch_cost_model` (old model pre-boundary, new post-boundary
      + the source re-parsing an enacted change). Re-run G2 → expect the V3 safe-direction to collapse
      toward 0. This + Incr 4 are the two levers to a clean (0/0) Conway result.
- [ ] **Incr 3 — era backfill (V2 Babbage, V1 Alonzo).** Extend the driver across
      the era boundaries: per-era cost-model set (V1 from Alonzo's pparams, V2 from
      Babbage's) and the V1/V2 `ScriptContext` shape. This is expected to **surface
      V1/V2 divergences** (the variant-E cost-model fallback — see Incr 4).
- [ ] **Incr 4 — byte-exact V1/V2 cost model.** Vendor the byte-exact V1/V2 cost
      models (the 10 legacy integer-division leaves with no variant-E slot — the A4
      follow-up) so V1/V2 phase-2 is byte-exact. Resolve the Incr-3 divergences.
      Regression: a V1/V2 script that the variant-E fallback mis-budgets, byte-exact
      under the vendored model.
- [x] **Incr 4.5 — pin + classify the pre-Conway over-count residual. DONE.** The
      ~12k pre-Conway V1/V2 safe-direction over-counts were RCA'd to **plutus-evaluator
      VERSION drift**, NOT a cost-model parameter gap or a ScriptContext reconstruction
      artifact: bean's recompute is byte-exact with the *current* canonical node, and
      bean's reconstructed ScriptContext is byte-identical to the node's `toPlutusTxInfo`
      built **FromProducers** (the real on-chain producer txs) — verified on three txs
      (`a2bc547b` V1 SPEND, `f8f28d67` V1 MINT, `f0737f6b` V2 MINT). The historical
      declared `exUnits` were produced by the older (2022) plutus evaluator that
      validated those blocks, which costed a hair lower. The soak now classifies a
      logically-valid pre-Conway script that overran its historical declared budget as
      `versionDrift` (`Phase2Validator.logicallyValidCounting` confirms it succeeds in
      counting mode) rather than `safeDirection` — driving the byte-exact safe-direction
      count toward 0 without changing bean's (correct) live costing. The live enforce
      path is byte-identical; `dangerous` is untouched; the A7 enforce LIVENESS axis is
      confirmed (the scripts are logically valid). See
      ../research/plutus/preconway-v1v2-budget-overcount.md.
- [ ] **Incr 5 — full from-genesis soak.** Run the driver over the **entire**
      settled history (Byron→Conway; phase-2 from the first script era). Acceptance:
      0 dangerous; target 0 byte-exact divergences (`versionDrift` excluded, audited
      separately). The comprehensive phase-2 gate artifact. **Re-decide A7** (phase-2
      block enforce default-on) on this evidence.

## Harness + acceptance

- Input: the settled `ImmutableDb` (the full local history) + the genesis configs
  (the `make genesis-ratify` / `FromGenesisSync` inputs already plumb these).
- The driver replays through the **production** `Phase2Validator` path (no
  re-implementation) — the soak is only meaningful if it is the real code path
  (cf. the HE-C5 raw-slot harness gap: the bench had diverged from production by
  not wiring `SlotTime`).
- Inject the live hazards the production path would see where they are not already
  present in settled replay (the HE-C5 lesson): duplicate / out-of-order block
  re-delivery is not a phase-2 concern (phase-2 is per-tx, deterministic), so the
  settled stream is sufficient; the residue is genuine real-time plumbing.
- Output: a tally artifact (blocks, script-bearing txs, redeemers evaluated per
  era, divergences by class) — committed under `lode/reports/` so "0" is auditable.

## Open questions (from ADR-0027)

- V1/V2 cost-model precision (Incr 4 is the resolution).
- Era-boundary cost-model sourcing (the activation pparams per Plutus version).
- Datum / reference-script availability from the off-heap UTxO at genesis scale.
