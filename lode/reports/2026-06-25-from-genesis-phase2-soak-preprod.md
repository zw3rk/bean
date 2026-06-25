---
type: Report
title: "From-genesis phase-2 soak — preprod, the whole history (ADR-0027 G2): 0 dangerous over 3.47M redeemers; the residual is cost-model only (2026-06-25)"
---

# From-genesis phase-2 soak — preprod (ADR-0027 / G2)

The comprehensive form of the windowed HE-C5 differential: replay **all of preprod
from genesis** through the production path, build the UTxO forward, and phase-2-check
**every Conway script** against the chain's `is_valid` — at disk speed, over every era
and epoch boundary. Implements [ADR-0027](../decisions/0027-from-genesis-phase2-soak.md)
([plan](../plan/from-genesis-phase2-soak.md), G2). Driver: `make genesis-phase2`
(`GenesisReplayMain --phase2` + `Phase2GenesisSoak`).

## The run

```
chunks=5853  segwitTx=6,025,461  in 12,847.9s (~3h34m, 469 tx/s, ed25519-dalek batch)
era boundaries crossed: Byron→Shelley(ch4)→Allegra(24)→Mary(44)→Alonzo(64)→Babbage(164)→Conway(3184)
```

It first earned its keep by catching a bug the Conway-only fixture test missed: the
hook decoded via `BlockView` (the Conway-era block-fetch view, empty `bodySegments()`
on Shelley), crashing at the first non-Byron block. Fixed (`e32b07d3`) to decode every
segwit era from the cardanoBlock directly, + a regression.

## Phase-1 / UTXOW — byte-exact from genesis

```
violations: dangling=0  witness=0  conservation=0
```

0 across 6.0M txs from the genesis (AVVM/Byron) distribution forward — UTXOW (Ed25519
batch) + ADA conservation hold over the entire multi-era history.

## Phase-2 (Conway) — the headline

```
conwayBlocks=2,229,420  conwayScriptTxs=2,274,108  redeemersEvaluated=3,472,005
match=1,798,404 (79.1%)   dangerous=0   safeDirection=475,704 (20.9%)   threw=0
```

- **0 DANGEROUS** (bean VALID where the chain marked `is_valid=false`) over **3.47M
  redeemers** / 2.27M script txs / 2.23M Conway blocks — **the enforce-safety property
  holds across the entire preprod Conway history.** bean never accepts a tx the chain
  rejected.
- **0 threw** — the production `Phase2Validator` evaluated every real on-chain redeemer
  without an evaluation error.
- **79.1% byte-exact** (`match`) against a *static* V3 cost model.

## The 20.9% safe-direction residual is cost-model ONLY (not ScriptContext)

Every divergence is **bean too strict** (`INVALID but is_valid=true` — conservative,
never a fork) with a **tiny, variable budget delta** (Δcpu ±a few thousand, Δmem ±a few
hundred on budgets of billions). The ScriptContext + the CEK eval are byte-exact; the
residual is two cost-model effects, exactly as ADR-0027 predicted:

| Class | Cause | Fix |
|---|---|---|
| **V2** (SPEND + MINT) | the **variant-E V1/V2 cost-model fallback** — not byte-exact (the 10 legacy integer-division leaves with no variant-E slot) | **G4** — vendor the byte-exact V1/V2 cost model |
| **V3** | the **static** snapshot cost model (seeded from one Conway snapshot) vs the per-epoch evolved model — `cost_models` changed across Conway PV9→PV10→PV11 + governance | **per-epoch cost-model tracking** (the ADR-0027 static-seed limitation; the `GovernanceEnactor` path the live follow already uses) |

So the soak pinned the residual as **purely cost-model precision/staleness**. With the
two cost-model refinements, the safe-direction count is expected to collapse toward 0 —
and the safety result (0 dangerous) is already comprehensive.

## The per-epoch re-run (G2.5 + G4): residual 20.9% → 3.0%, V3 solved

Re-ran with G2.5 (per-epoch `cost_models` via `Phase2CostModelTracker` — conway-genesis
V3 seed + gov-tracked) + G4 (byte-exact V1/V2). Identical window (5853 chunks, 3h29m),
**0 dangerous** (a third time):

| | static (G2) | per-epoch (G2.5+G4) |
|---|---|---|
| match | 1,798,404 (79.1%) | **2,204,521 (97.0%)** |
| safe-direction | 475,704 (20.9%) | **69,587 (3.0%)** |
| — V3 | ~tens of thousands | **2,687** |
| — V2 | — | 66,871 (SPEND 37,831 + MINT 29,040) |
| — V1 | — | 5,046 |
| dangerous | 0 | **0** |

**A 6.8× residual reduction.** G2.5 collapsed V3 (per-epoch cost_models is the right model
at each epoch). The residual is now V1/V2-dominated with a **systematic** delta (samples
show exactly `+33,340 cpu / −100 mem`) → the V1/V2 cost-model *values* are off:
**conway-genesis carries only `plutusV3CostModel`**, so the tracker seeds only V3 and V1/V2
fall back to `ConwayDefaults` at the PV-11 variant (D). V1/V2's deployed models live
elsewhere (V1 in alonzo-genesis; V2 Babbage-introduced — both stable, both in the
snapshot's deployed cost_models).

## The V1/V2 completion (the remaining 3%)

1. **Seed V1/V2 values** in the tracker from the snapshot's deployed `cost_models` (V1/V2
   are stable post-introduction) alongside the per-epoch V3 — so `costModelFor(V1/V2)` uses
   the real deployed vectors (G4), not `ConwayDefaults`.
2. **PV-variant wiring** — thread the per-block header protocol version into G4's
   `evaluateScripts(..., protocolMajor)` so V1/V2 fold onto variant **B** for pv9/10 (vs the
   PV-11 default **D**; B↔D differ only on the division builtins). The from-genesis staking
   replay has no HFC enactment, so the header is the PV source.

Both are safe-direction-only (0 dangerous throughout); they drive the 3% → ~0 so phase-2
enforce can flip default-on without false rejects.

## Verdict + next

- **0 dangerous over all of preprod's history** is the strongest evidence yet for the A7
  phase-2 enforce flip — far beyond the windowed (Preview A6 + preprod-12k) runs.
- This is a reusable, CI-able artifact: `make genesis-phase2 IMMUTABLE=… BYRON_GENESIS=…
  NETWORK=preprod CONWAY_SNAPSHOT=… GENESIS_HEAP=12g` (log `/tmp/genesis-phase2-full.log`).
- Next (per the plan): **G4** (byte-exact V1/V2 cost model) + per-epoch `cost_models`
  tracking → re-run for the clean number; then **G5** (all-era, incl. V1/V2 eval) → the
  final gate + the A7 re-decision.
