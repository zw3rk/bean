# Plutus cost-model parameters (vendored)

Vendored verbatim from upstream **`IntersectMBO/plutus`** (Apache-2.0), commit
`252301cbb76fab8b764f26338e9c0682275b05a4` — the same commit the UPLC
conformance corpus (`plutus-uplc/conformance/`) is pinned to.

- `cekMachineCostsE.json` — CEK machine step costs (`cekStartupCost`,
  `cekVarCost`, …). Source: `plutus-core/cost-model/data/cekMachineCostsE.json`.
- `builtinCostModelE.json` — per-builtin CPU + memory cost functions. Source:
  `plutus-core/cost-model/data/builtinCostModelE.json`.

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
