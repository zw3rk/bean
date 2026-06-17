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

To refresh against a newer upstream: re-run `make conformance-upstream` (which
clones the current corpus) and re-vendor, updating the commit hash above.

Licensed under Apache-2.0, as upstream. See the upstream `LICENSE`/`NOTICE`.
