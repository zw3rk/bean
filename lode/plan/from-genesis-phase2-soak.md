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
| Block iteration + era tagging + UTXOW | `MultiEraReplay`, `GenesisReplayMain` |
| Genesis-scale UTxO (off-heap) | `RawUtxoStore`/`LsmUtxoStore` + `SnapshotUtxoLsm` (the bench path), ADR-0022 |
| UTxO state transition | `UtxoReplay` (logic) over the off-heap store |
| pparam evolution across epochs | `GovernanceTracker`/`GovernanceEnactor` (the bench wires it) |
| per-PV cost model | A4 `Phase2Validator.costModelFor` + `CostModels` |
| ScriptContext + validRange POSIX | `ScriptContextBuilder` + `SlotTime` (the `8b228174` fix) |
| phase-2 eval + is_valid compare | `Phase2Validator.evaluateScripts` + `BlockValidator.phase2Divergences` |

The **only new code** is the driver that threads these together over the
from-genesis block stream + the per-era cost-model/ScriptContext-shape switch.

## Increments

- [ ] **Incr 1 — Conway-first scaffolding.** A `GenesisPhase2Replay` driver (or a
      `--phase2` mode on the multi-era replay) that, over a **Conway** range of the
      settled immutable, applies phase-1 to the off-heap UTxO and runs phase-2 (V3)
      per script-bearing tx, comparing the recomputed `is_valid` to the chain's.
      Wire: off-heap UTxO, `GovernanceTracker` (pparams), A4 cost model, `SlotTime`.
      **Test:** +/- on the driver (a script-bearing fixture block → correct/halt);
      **acceptance:** 0 dangerous over a multi-epoch Conway span (preprod or preview).
- [ ] **Incr 2 — Conway multi-epoch soak.** Run Incr 1 over the **full Conway
      portion** of the preprod + preview immutables (many epoch boundaries). Tally
      (dangerous / safe-direction / 0). Expect **0** (V3 is byte-exact on A6). Emit
      a CI-able artifact (the result + the block/script counts so "0 divergences"
      is never ambiguous about script density). Make it a `make` target.
- [ ] **Incr 3 — era backfill (V2 Babbage, V1 Alonzo).** Extend the driver across
      the era boundaries: per-era cost-model set (V1 from Alonzo's pparams, V2 from
      Babbage's) and the V1/V2 `ScriptContext` shape. This is expected to **surface
      V1/V2 divergences** (the variant-E cost-model fallback — see Incr 4).
- [ ] **Incr 4 — byte-exact V1/V2 cost model.** Vendor the byte-exact V1/V2 cost
      models (the 10 legacy integer-division leaves with no variant-E slot — the A4
      follow-up) so V1/V2 phase-2 is byte-exact. Resolve the Incr-3 divergences.
      Regression: a V1/V2 script that the variant-E fallback mis-budgets, byte-exact
      under the vendored model.
- [ ] **Incr 5 — full from-genesis soak.** Run the driver over the **entire**
      settled history (Byron→Conway; phase-2 from the first script era). Acceptance:
      0 dangerous; target 0 divergences. The comprehensive phase-2 gate artifact.
      **Re-decide A7** (phase-2 block enforce default-on) on this evidence.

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
