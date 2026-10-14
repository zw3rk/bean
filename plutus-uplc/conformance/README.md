# UPLC conformance corpus (vendored)

This is the **UPLC evaluation conformance corpus** vendored verbatim from
upstream **`IntersectMBO/plutus`** (Apache-2.0):

- Source: `plutus-conformance/test-cases/uplc/evaluation/`
- Upstream commit: `252301cbb76fab8b764f26338e9c0682275b05a4`
- Contents: the `.uplc` programs and their `.uplc.expected` results (999 cases
  across `term`, `example`, and `builtin/{constant,semantics,interleaving}`).
- The `.uplc.budget.expected` files **are** vendored (999) and asserted by
  `ConformanceTest` (CPU + memory) on every succeeding case — the M5 cost-model
  work is complete. Re-vendor the full corpus with
  `scripts/fetch-plutus-conformance.sh`.

This corpus is the **current** conformance oracle, run by `ConformanceTest`
(`plutus-uplc/build.gradle.kts` defaults `pluc.conformance.dir` here). It
supersedes the older external PluC snapshot, which lagged current Plutus on
string-escaping, shift/rotate Int64 bounds, and case-on-constants.

Beside it, `plutus-1.71.0.0/` holds the corpus of plutus release 1.71.0.0 (`261766ad`, 1009
cases) with its variant-E cost parameters, run by `PlutusConformance171Test` under the W41
profile (plutus 1.71 at protocol version 12, semantics variant G); see its README. It does not
replace this one: the cases below stay the oracle of the live networks' evaluator.

## Checking it against current upstream

`scripts/conformance-upstream.sh` (`make conformance-upstream` wraps it) clones the *current*
upstream corpus, reports what has been added, removed or changed relative to this vendored copy,
and re-runs `ConformanceTest` against upstream rather than against the snapshot here. It needs
network access, so it is deliberately **not** part of `make check` — what `make check` runs,
offline, is the corpus vendored above.

Re-vendoring is a manual copy over `uplc/evaluation/` plus updating the commit hash above. **Read
the drift report before you copy.** Upstream has since renamed the budget goldens from
`<case>.uplc.budget.expected` to `<case>.budget.expected`; `ConformanceTests` now reads either
name, but a case with neither still asserts no budget, so check the budget count after a copy. Measured against upstream `7d6eead0` (2026-09-16): 108 cases added, 98 dropped, 121
`.uplc` programs and 50 `.uplc.expected` goldens changed, and the budget-file rename above. Running
`ConformanceTest` against that upstream corpus: **1009 cases, 66 failures** — against 999 cases and
0 failures on the corpus vendored here. Those 66 are the debt a re-vendor would make visible.

Licensed under Apache-2.0, as upstream. See the upstream `LICENSE`/`NOTICE`.
