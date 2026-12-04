---
type: Research
title: "On-chain cost_models flat list ↔ named cost-model params (per-version param order)"
---

# On-chain `cost_models` flat list ↔ named cost-model params

How cardano-bean maps the on-chain Conway `cost_models` — a map
`{language_id -> [Int64]}` of **unnamed, flat, ordered** integer vectors — back to
bean's **named** variant-E cost-model parameters
([cost-model.md](cost-model.md)). The order is the deliverable; A3 will zip a flat
list with it to build a protocol-version-specific cost model.

## The on-chain shape

Conway protocol parameter 18 (`cost_models`) is a CBOR map keyed by language id:

| language id | language  | flat-list length (this commit) |
|------------:|-----------|-------------------------------:|
| `0`         | PlutusV1  | 351 |
| `1`         | PlutusV2  | 351 |
| `2`         | PlutusV3  | 369 |

Each value is a list of `Int64` cost-model parameter **values** with **no names**.
The meaning of position *i* is fixed entirely by upstream's per-version parameter
ordering. A deployed protocol version may activate only a **prefix** of a version's
parameters, so an on-chain list can be *shorter* than the full count above — the
surplus tail of the canonical order is simply left unmapped (see *tagging*, below).

## The canonical order — upstream source

The order is the data-constructor order of the per-version `ParamName` enumeration
in `IntersectMBO/plutus` (Apache-2.0), each marked *"IMPORTANT: The order of
appearance of the data constructors here matters. DO NOT REORDER."*

Vendored verbatim from **plutus `1.73.0.0`** (the batch-7 builtins append 19
constructors to each language's list; the UPLC conformance corpus stays pinned to
commit `252301cbb76fab8b764f26338e9c0682275b05a4`):

- `plutus-ledger-api/src/PlutusLedgerApi/V1/ParamName.hs` — 351 constructors
- `plutus-ledger-api/src/PlutusLedgerApi/V2/ParamName.hs` — 351 constructors
- `plutus-ledger-api/src/PlutusLedgerApi/V3/ParamName.hs` — 369 constructors
- `plutus-ledger-api/src/PlutusLedgerApi/Common/ParamName.hs` — the `IsParamName`
  prettyprint (`lower-Kebab`) + `tagWithParamNames` (the zip).

> Counts confirmed at the pinned commit. Older estimates of ~166 / 175 / 233 predate
> the PV11 (vanRossem) parameters — CIP-138 `Array`, CIP-153 `Value`, `expModInteger`,
> the bitwise/hash builtins, BLS multi-scalar-mul — which roughly double each list.

### Name form (`lower-Kebab`)

`Common.ParamName`'s generic `IsParamName` instance prettyprints each nullary
constructor by: lowercasing the **first** character, and replacing the `'` section
delimiter with `-`. `_` is **kept** (it is part of builtin names like `sha2_256`,
`bls12_381_G1_add`). So:

- `AddInteger'cpu'arguments'intercept` → `addInteger-cpu-arguments-intercept`
- `CekStartupCost'exBudgetCPU` → `cekStartupCost-exBudgetCPU`
- `Bls12_381_G1_add'cpu'arguments` → `bls12_381_G1_add-cpu-arguments`
- `DivideInteger'cpu'arguments'model'arguments'c00` →
  `divideInteger-cpu-arguments-model-arguments-c00`

The injectivity the class requires holds: every name is unique within a version
(asserted by the test).

### Tagging (the flat-list ↔ name zip)

`Common.ParamName.tagWithParamNames` is literally `zip paramNames ledgerParams`:

- equal lengths → straight positional pairing;
- on-chain list **longer** than the enum → extra tail values **ignored**;
- on-chain list **shorter** → missing params filled with `maxBound` (a guard; in
  practice the on-chain list is a prefix of an activated subset).

So **A3's mapping is: `zip(order(language), values)`** — pair the *i*-th vendored
name with the *i*-th on-chain integer, ignore any surplus, and feed the named
values into the same parser bean already uses for the variant-E JSON.

## A3 — building a usable cost model from a flat vector (done)

`CostModelFromFlat` (`plutus-uplc/.../plutus/uplc/CostModelFromFlat.java`) turns an
on-chain flat vector into a usable model. The public entry point is
`CostModel.fromFlatList(PlutusLanguage, long[])` → `CostModelFromFlat.CostModelParts`
(a `{CekMachineCosts machine, BuiltinCostModel builtins}` record). The algorithm is
the **inverse of the A2 leaf decomposition**:

1. `tagWithParamNames` — zip `names(language)` with the values; a missing tail
   defaults to `maxBound` (`Long.MAX_VALUE`), a surplus tail is ignored (upstream's
   `zip` semantics).
2. **Template-shape fill** — the flat list carries only numeric *coefficients*, not
   the cost-function *shape* (the JSON `type` tag: `max_size`,
   `above_and_below_diagonal`, …). The shape is fixed per language version and is
   exactly what the vendored variant-E JSON encodes (PV11 = PlutusV3). So bean walks
   the variant-E JSON as a **structural template**, copies every `type` tag verbatim,
   and overwrites only the scalar leaves with the on-chain values keyed by the flat
   name at each leaf. The same template is walked to *emit* names (A2) and to
   *consume* values (A3), so the name↔leaf correspondence is identical by
   construction.
3. The reconstructed nested objects are fed back through the **proven**
   `CekMachineCosts.fromObject` / `BuiltinCostModel.fromObject` / `CostingFun.fromJson`
   parse path — no second cost-shape encoder.

**Correctness gate (`CostModelFromFlatTest`):** `flattenVariantE(V3)` →
`fromFlatList(V3, …)` rebuilds the variant-E model **byte-exactly** — all 369 leaves
(every builtin cpu/memory coefficient + every CEK machine step cost) verified both
structurally (nested-object equality vs the parsed template) and behaviourally (the
rebuilt `BuiltinCostModel` produces the same cost as the static variant-E model over
a sweep of argument sizes; the `CekMachineCosts` records are equal). V1/V2 build
without error (their 10 legacy-division leaves are not asserted byte-exact, as
expected). The **real-data leg** — loading the local preview snapshot's deployed V3
vector and asserting it rebuilds to variant-E — is **deferred to A4**, which lives in
node-app/ledger with the `ledger-conway` dep this module deliberately lacks (adding a
module edge just for a test is not worth it).

> **Subtlety A4 must know:** `fromFlatList` always uses the **variant-E JSON as the
> shape template** (it is the PV11/PlutusV3 shape). This is byte-exact for **V3**
> only. To evaluate a **V1/V2** script byte-exactly, the legacy integer-division
> shape (linear CPU sub-model + a mod/remainder memory `minimum`) is needed; bean
> does not yet vendor that shape, so V1/V2 division costs would diverge. For the
> PV11-and-later mainnet path this is a non-issue — all live scripts are V3.

## Vendored into bean

- Resource files, one name per line (`#` provenance header skipped by the loader):
  `plutus-uplc/src/main/resources/cost-model/param-order/plutus-V{1,2,3}.txt`.
- `CostModelParamOrder` (`plutus-uplc/.../plutus/uplc/CostModelParamOrder.java`):
  a `PlutusLanguage` enum tagged by on-chain language id (`PLUTUS_V1`=0, `V2`=1,
  `V3`=2) and immutable `names(language)` / `count(language)` accessors.

## Reconciliation against bean's variant-E model (the correctness check)

`CostModelParamOrderTest` decomposes every vendored name into the same leaf path the
cost-model JSON uses — a CEK key `cekStartupCost` → `cekStartupCost-exBudgetCPU` /
`-exBudgetMemory`; a builtin → `<builtin>-<cpu|memory>-arguments[…-model-arguments]-<field>`
walked from its `arguments` shape — and checks both directions:

- **PlutusV3 reconciles EXACTLY** with bean's variant-E JSON
  (`builtinCostModelE.json` + `cekMachineCostsE.json`): 369 names ↔ 369 leaves, a
  bijection, **0 missing, 0 orphans**. This is sound by construction — the
  variant-E JSON *is* the PV11 PlutusV3 model bean evaluates under.
- **PlutusV1 / V2 reconcile except for exactly 10 legacy integer-division leaves.**
  This is **expected, not a bug**: V1/V2 cost the integer-division builtins
  (`divideInteger`, `modInteger`, `quotientInteger`, `remainderInteger`) with the
  *old* model **shape** — a linear CPU sub-model
  `…-cpu-arguments-model-arguments-{intercept,slope}` plus a `…-memory-arguments-minimum`
  for mod/remainder — whereas V3/variant-E replaced that with a **quadratic** sub-model
  (`…-model-arguments-{c00,c01,c02,c10,c11,c20,minimum}`) and dropped the
  mod/remainder memory `minimum`. bean only vendors the V3/variant-E JSON, so those
  10 legacy-shape leaves have no counterpart. The test asserts the divergence set is
  *exactly* this known set, so any further drift fails loudly.

> Implication for A3: to evaluate a **V1/V2** script byte-exactly, bean needs the
> matching V1/V2-shaped cost-model values (the on-chain flat list supplies them, in
> this very order) and the costing function must read the legacy division shape. The
> order vendored here is complete and correct for all three versions; only bean's
> *parameter-value JSON* is currently V3/variant-E-only.
