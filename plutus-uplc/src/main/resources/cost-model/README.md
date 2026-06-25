# Plutus cost-model parameters (vendored)

Vendored verbatim from upstream **`IntersectMBO/plutus`** (Apache-2.0), commit
`252301cbb76fab8b764f26338e9c0682275b05a4` — the same commit the UPLC
conformance corpus (`plutus-uplc/conformance/`) is pinned to.

- `cekMachineCostsE.json` — CEK machine step costs (`cekStartupCost`,
  `cekVarCost`, …). Source: `plutus-core/cost-model/data/cekMachineCostsE.json`.
- `builtinCostModelE.json` — per-builtin CPU + memory cost functions. Source:
  `plutus-core/cost-model/data/builtinCostModelE.json`.
- `builtinCostModelA.json`, `builtinCostModelB.json`, `builtinCostModelD.json` —
  the per-builtin cost-function **shapes** for the **PlutusV1/V2** semantics
  variants (G4). Sources: `plutus-core/cost-model/data/builtinCostModel{A,B,D}.json`.
- `cekMachineCostsA.json` — variant-A CEK machine step costs (the only variant
  whose machine costs differ from B–E: `cek*Cost` CPU `16000` vs `23000`).
  Source: `plutus-core/cost-model/data/cekMachineCostsA.json`.

## V1/V2 cost-model shape (variant A / B / D) — G4

The on-chain `cost_models` map carries, per Plutus language id (`0=V1`, `1=V2`,
`2=V3`), a **flat ordered vector of coefficients only** — no cost-function
*shape*. The shape (the JSON `type` tags + leaf structure) is fixed per
**semantics variant**, and **which variant a V1/V2 script uses is protocol-version
dependent** (upstream `PlutusLedgerApi.V{1,2}.EvaluationContext.toSemVar`):

| protocol-major | semantics variant | when (V1/V2) |
|---|---|---|
| `pv < changPV (9)` | **A** | Alonzo (V1) / Babbage (V2) |
| `changPV ≤ pv < vanRossemPV (11)` | **B** | Conway PV9 / PV10 |
| `pv ≥ vanRossemPV (11)` | **D** | Conway PV11 |

PlutusV3 always uses **variant E** (the conformance / default oracle shape; its
350-name `ParamName` order is a total bijection with the variant-E JSON leaves).

The A/B/D builtin shapes differ from variant E only in a handful of `type` tags —
crucially the **10 legacy integer-division leaves** (`divideInteger`,
`modInteger`, `quotientInteger`, `remainderInteger`: their `cpu` `constant` +
`model.arguments.{intercept,slope}` and `memory` `{intercept,minimum,slope}`),
which the V3/variant-E shape **removed**. The V1/V2 `ParamName` order still carries
those leaf names, so the variant-E template (used as the `fromFlatList` shape
pre-G4) had no slot for them → they were padded with `maxBound` → a V1/V2 division
script spent `cpu=Long.MAX_VALUE` → a false "budget exhausted". Folding the V1/V2
vector onto the **A/B/D** templates (whose leaf names exactly match the V1/V2
order — verified 0 missing / 0 surplus) fixes that with **no `maxBound`** for any
cost-bearing leaf. A→B differs in `multiplyInteger`/`verifyEd25519Signature`'s
`cpu` tag; B→D in the division builtins' `cpu` (`const_above_diagonal` →
`above_and_below_diagonal`) and `memory` (`subtracted_sizes` → `linear_in_y2`).
`linear_in_y2` = `intercept + slope·y` with `minimum` parsed-but-ignored
(upstream `ModelTwoArgumentsLinearInY2`).

## Why variant **E**

The conformance budget goldens (`*.uplc.budget.expected`) are generated with
`defaultCostModelParamsForTesting`, which is wired to **variant E**
(`PlutusCore.Evaluation.Machine.ExBudgetingDefaults`:
`defaultCostModelParamsForTesting = defaultCostModelParamsE`). Variant E is the
**vanRossem-era (PV11) PlutusV3** model (`DefaultFunSemanticsVariantE`), and it
is what `bls12_381_*MultiScalarMul`, the CIP-153 `Value` builtins, the CIP-138
`Array` builtins, `dropList`, and `expModInteger` are costed under.

Variant E differs from the `latest*` alias (variant C) only in
`divideInteger`/`modInteger` (type `above_and_below_diagonal`, model `c11` 960),
`quotientInteger`/`remainderInteger` (`c11` 960), and `equalsByteString`
(`{constant 30623, intercept 28755, slope 75}`). The CEK machine costs are
identical across B/C/D/E (only variant A differs).

`CostModel`/`BuiltinCostModel`/`CekMachineCosts` parse these files at load time;
`ConformanceTest` asserts the resulting budgets against the goldens (999/999).
