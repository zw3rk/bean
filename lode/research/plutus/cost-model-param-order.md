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
| `0`         | PlutusV1  | 332 |
| `1`         | PlutusV2  | 332 |
| `2`         | PlutusV3  | 350 |

Each value is a list of `Int64` cost-model parameter **values** with **no names**.
The meaning of position *i* is fixed entirely by upstream's per-version parameter
ordering. A deployed protocol version may activate only a **prefix** of a version's
parameters, so an on-chain list can be *shorter* than the full count above — the
surplus tail of the canonical order is simply left unmapped (see *tagging*, below).

## The canonical order — upstream source

The order is the data-constructor order of the per-version `ParamName` enumeration
in `IntersectMBO/plutus` (Apache-2.0), each marked *"IMPORTANT: The order of
appearance of the data constructors here matters. DO NOT REORDER."*

Vendored verbatim from **commit `252301cbb76fab8b764f26338e9c0682275b05a4`** (the
same commit the UPLC conformance corpus + variant-E cost model are pinned to):

- `plutus-ledger-api/src/PlutusLedgerApi/V1/ParamName.hs` — 332 constructors
- `plutus-ledger-api/src/PlutusLedgerApi/V2/ParamName.hs` — 332 constructors
- `plutus-ledger-api/src/PlutusLedgerApi/V3/ParamName.hs` — 350 constructors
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
  (`builtinCostModelE.json` + `cekMachineCostsE.json`): 350 names ↔ 350 leaves, a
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
