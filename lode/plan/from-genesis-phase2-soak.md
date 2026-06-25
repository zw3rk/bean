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

- [ ] **Incr 1 — Conway-first scaffolding.** A `--phase2` mode on `GenesisReplayMain`
      (which already carries the full from-genesis UTxO): on **Conway** blocks, for
      each script-bearing tx, resolve inputs from the carried UTxO, seed the deployed
      **V3** cost model statically (a Conway snapshot's pparams — the A6/preprod
      approach), build the `ScriptContext` with the network `SlotTime` (the
      `8b228174` fix), evaluate via `Phase2Validator`, and compare the recomputed
      `is_valid` to the block's flag (classify dangerous / safe-direction). **Test:**
      +/- on the hook (a script-bearing fixture → match / divergence-logged);
      **acceptance:** 0 dangerous over the full Conway portion of the preprod (and
      preview) immutable — a multi-epoch span (this is the from-genesis run reaching
      Conway, so it traverses every prior era's UTxO too).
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
