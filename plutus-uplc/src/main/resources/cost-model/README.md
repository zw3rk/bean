# Plutus cost-model parameters (vendored)

Vendored verbatim from upstream **`IntersectMBO/plutus`** (Apache-2.0): the
`builtinCostModel{A,B,C,D,E}.json` files match release **`1.73.0.0`** exactly
(`insertCoin`/`scaleValue`/`unValueData`/`unionValue` bench refits plus the
batch-7 builtins). The UPLC conformance corpus (`plutus-uplc/conformance/`)
stays pinned to `252301cbb76fab8b764f26338e9c0682275b05a4` for the pre-1.73
budget goldens, with its own vendored `plutus-1.71.0.0` cost model; the
1.73-refit goldens it needed were re-baselined against 1.73 (see the w49n2c
report).

- `cekMachineCostsE.json` — CEK machine step costs (`cekStartupCost`,
  `cekVarCost`, …). Source: `plutus-core/cost-model/data/cekMachineCostsE.json`.
- `builtinCostModelE.json` — per-builtin CPU + memory cost functions. Source:
  `plutus-core/cost-model/data/builtinCostModelE.json`.
- `builtinCostModelA.json`, `builtinCostModelB.json`, `builtinCostModelD.json` —
  the per-builtin cost-function **shapes** for the **PlutusV1/V2** semantics
  variants (G4). Sources: `plutus-core/cost-model/data/builtinCostModel{A,B,D}.json`.
- `builtinCostModelC.json` — the per-builtin cost-function **shape** for the
  **pre-vanRossem PlutusV3** semantics variant (Conway PV9/PV10). Source:
  `plutus-core/cost-model/data/builtinCostModelC.json`. See "V3 cost-model shape
  (variant C vs E)" below.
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

**PlutusV3** is protocol-version dependent too (upstream
`PlutusLedgerApi.V3.EvaluationContext.toSemVar`, exactly analogous to V1/V2):

| protocol-major | semantics variant | when (V3) |
|---|---|---|
| `pv < vanRossemPV (11)` | **C** | Conway PV9 / PV10 |
| `pv ≥ vanRossemPV (11)` | **E** | Conway PV11 (the conformance / default oracle shape) |

Both V3 variants share the **same 369-name `ParamName` order** — a total bijection
with both the variant-C and variant-E JSON leaves (C and E carry the identical leaf
names; they differ only in the division / `equalsByteString` cost-function shapes
below). So the on-chain V3 flat vector folds onto either with **no `maxBound`
padding**; only the applied cost *function* changes by protocol version.

## V3 cost-model shape (variant C vs E) — the pre-vanRossem fix

Variant **C** (`DefaultFunSemanticsVariantC`, the upstream `latest*` alias) is the
deployed pre-vanRossem PlutusV3 model. It is identical to **E** EXCEPT five builtin
**cpu** cost functions (verified by diffing C vs E at the corpus commit — `memory`
is identical across both for all five):

| builtin | variant C cpu | variant E cpu |
|---|---|---|
| `divideInteger` | `const_above_diagonal`, model `c11` 549 | `above_and_below_diagonal`, model `c11` 960 |
| `modInteger` | `const_above_diagonal`, model `c11` 549 | `above_and_below_diagonal`, model `c11` 960 |
| `quotientInteger` | `const_above_diagonal`, model `c11` 549 | `const_above_diagonal`, model `c11` 960 |
| `remainderInteger` | `const_above_diagonal`, model `c11` 549 | `const_above_diagonal`, model `c11` 960 |
| `equalsByteString` | `linear_on_diagonal` `{constant 24548, intercept 29498, slope 38}` | `linear_on_diagonal` `{constant 30623, intercept 28755, slope 75}` |

The load-bearing difference is the `divideInteger`/`modInteger` cpu **type**:
`const_above_diagonal` (C) returns the **constant** (85848) when the dividend is
strictly below the divisor (`x < y`), whereas `above_and_below_diagonal` (E) always
runs the quadratic on `(max, min)`. For a `divideInteger`/`modInteger` call with
`x < y` that is **+48518 cpu per call** under E — the entire from-genesis preprod
phase-2 soak's V3 budget over-count (bean was costing pre-vanRossem V3 division
under E). Selected by `CostModelFromFlat.CostModelTemplate.forLanguageAndProtocol`
(V3 → C for `pv < 11`, E for `pv ≥ 11`).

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

## Text size per variant (NDC-1)

`appendString`, `equalsString` and `encodeUtf8` are the only builtins whose cost
functions read the size of a `Text` argument, and the measure depends on the
builtin-semantics variant (plutus `48e9bf08f4`
`PlutusCore/Default/Builtins.hs:1502-1582`, `ExMemoryUsage.hs:325-340`; plutus
`c3077e3665` identical; 1.71 `261766ad` `Builtins.hs:1519-1605` for F and G):

| variant | selected by | size of a `Text` argument |
|---|---|---|
| A, B, C | V1/V2 below protocol major 11; V3 below 11 | characters (Unicode scalar values, `ExMemory.textCharacters`) |
| D, E, F, G | protocol major 11 and above | UTF-8 bytes `quot` 4 (`TextCostedByByteLength`, `ExMemory.textUtf8BytesDiv4`) |

`CostModelTemplate.textCostedByByteLength()` is the switch; `BuiltinCostModel.argSizes`
applies it. The conformance goldens and the variant-E default model use the bytes measure.
On the block path `CostModel.TextMeasureMode.COUNT` keeps charging the bytes measure under
A/B/C and counts the scripts the character measure would have failed
(`MonitoredRule.PLUTUS_TEXT_MEMORY`); `ENFORCE` charges the variant's own measure.
