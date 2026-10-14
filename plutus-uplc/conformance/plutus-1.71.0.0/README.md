# UPLC conformance corpus of plutus 1.71.0.0 (vendored)

The UPLC evaluation conformance corpus and the variant-E cost parameters of upstream
**`IntersectMBO/plutus`** release **1.71.0.0** (Apache-2.0), vendored verbatim:

- Upstream commit: `261766ad1d582bce8c86bad1af7a3b0e5355b21c` ("Release 1.71.0.0", 2026-09-29)
- `uplc/evaluation/` = upstream `plutus-conformance/test-cases/uplc/evaluation/`: 1009 cases, each a
  directory `<case>/` with `<case>.uplc`, `<case>.uplc.expected` and `<case>.budget.expected`; 906 of
  them also carry `<case>.flat` and `<case>.flat.expected`. Upstream's READMEs and helper files in
  that tree are copied as they are.
- `cost-model/` = upstream `plutus-core/cost-model/data/builtinCostModelE.json` and
  `cekMachineCostsE.json`: the cost parameters upstream's runner uses
  (`defaultCostModelParamsForTesting = defaultCostModelParamsE`).

Re-vendor with `scripts/fetch-plutus-conformance.sh <dir> 261766ad1d582bce8c86bad1af7a3b0e5355b21c`
and copy the two trees above over these.

## What runs it

`PlutusConformance171Test` (`plutus-uplc/build.gradle.kts` passes this directory as
`pluc.conformance171.dir`), the way upstream's `plutus-conformance` runner does at that revision:

- semantics variant **G** (`def = maxBound`), the builtin caser of **protocol version 12**
  (`defaultCaserBuiltinFor newestPV v`, `newestPV = dijkstraPV = 12`), so `case` on `Data` is on for a
  program that declares Plutus Core 1.2.0; in bean, `PlutusRules.DIJKSTRA_1_71` at 12 — the W41
  profile;
- the cost parameters of `cost-model/` folded in PlutusV3 parameter order onto bean's variant-G
  template (bean's own variant-E resources are plutus `252301cb`'s, whose defaults for `insertCoin`,
  `scaleValue`, `unValueData` and `unionValue` differ);
- the evaluation golden and the budget golden of **every** case, failures included (the failure
  markers are `parse/decode error` and `evaluation failure`);
- two routes: the `.uplc` text (the gate, 1009 cases) and the `.flat` bytes through bean's flat
  decoder (906 cases).

Excluded cases: none, on either route (the flat route reads a `value` constant as plutus encodes it
since X64).

The `252301cb` corpus in `../uplc/evaluation/` stays the oracle of `ConformanceTest` (999 cases,
variant E, no machine parameters); this corpus does not replace it.

Licensed under Apache-2.0, as upstream. See the upstream `LICENSE`/`NOTICE`.
