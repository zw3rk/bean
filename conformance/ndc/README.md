# Node-diversity-conformance reports

Bean's results in the report format of
[pragma-org/node-diversity-conformance](https://github.com/pragma-org/node-diversity-conformance)
(the "NDC" suite). The suite is a presentation layer: each node publishes one JSON report per
scenario, and the site compares them. This directory produces bean's four reports **locally**.
Nothing here publishes a report or adds bean to the suite; that needs separate publication authority
(project `CLAUDE.md`).

| scenario id | what bean runs | driver | Gradle task |
|---|---|---|---|
| `cbor-decoding` | the r2rationality CBOR corpus, Conway (`conformance/cbor-dataset/`) | `cbor.sh` | `:ledger-conway:ndcCborReport` |
| `uplc-conformance` | amaru's UPLC vector set (Plutus corpus + regression vectors) | `uplc.sh` | `:plutus-uplc:ndcUplcReport` |
| `ledger-rules` | pragma's 277 raw-transaction fixtures | `ledger.sh` | `:ledger-conway:ndcLedgerReport` |
| `uplc-turbo` | the 10,000 benchmark ids of the reference report, measured on **two named bases** (below); there is no unqualified report | `turbo.sh` | `:plutus-uplc:ndcTurboReport` |

## Running it

```
make ndc-fetch      # NETWORK, explicit: every pin in pins.env (+ the CBOR dataset pin) into .cache/
make ndc-reports    # offline: cbor + uplc + ledger reports, then validate every report present
make ndc-turbo      # offline, opt-in, bounded by NDC_TURBO_TIMEOUT (seconds)
make ndc-preview    # offline: a local site preview with bean included (NDC_PREVIEW_DIR)
```

Reports land in `build/reports/ndc/<scenario-id>.json` (uplc-turbo: `uplc-turbo.<basis>.json`, below)
and their provenance in `build/reports/ndc-details/` (below). None of these targets is part of
`make check` or `make policy-check`.

## The uplc-turbo bases

A turbo report cannot say how it was measured, so there are two named, first-class reports and never an
unqualified `uplc-turbo.json` (`turbo.sh` removes a stale one; `preview.sh` refuses one):

| file | what it measures |
|---|---|
| `uplc-turbo.as-shipped.json` | the public entries, with `DeepStack`'s thread per decode and per evaluation: what production runs. The conservative figure. |
| `uplc-turbo.current-thread.json` | the same code without the `DeepStack` wrapper, which production never runs. Higher; never quote it alone. |

`NDC_TURBO_BASIS=as-shipped` (default) or `current-thread` selects which one `make ndc-preview` installs as
the preview's `uplc-turbo/preview/cardano-bean.json` (the Make variable is passed through to the script
like any environment variable). `bean-scores.json` records `turbo_basis` and `turbo_caveat`: "uplc-turbo
measured on <basis>; the other basis is <file>; never quote the current-thread score alone". A file named
`<scenario>.<basis>.json` is validated as `<scenario>` and its `scenario` field must equal that prefix.
`*.diagnostics.json` beside the reports is ignored by `validate.py`.

## Provenance

Every driver (through `lib.sh`'s `ndc_run_report`) writes a sidecar
`build/reports/ndc-details/<report>.provenance.json` next to, never inside, the reports directory: the
cbor and turbo schemas forbid extra report fields and the validators scan the reports directory.
It records the git commit of the worktree, a `dirty` flag with the dirty paths (also those dirty when the
run started, and a HEAD that moved during it), the Gradle task, the report's `generated_at` and SHA-256,
and the host if known (`NDC_BUILD_HOST`; else `<module>/build/reports/ndc/.ndc-build-host` after
`NDC_SKIP_GRADLE=1`, if the copy-back wrapper wrote it; the local machine when Gradle ran here; else
null). It also records `binding`: `observed` when Gradle ran in this worktree (the tree was snapshotted
before the run), `inferred-at-collection` after `NDC_SKIP_GRADLE=1`, where the commit is only the local HEAD
at collection and what ties it to the run is the mtime scan of every module's sources, the testkit, the
build logic, the Gradle files and these drivers (a newer file in any of them refuses the report).
Same-run sibling reports (the second turbo basis) get a sidecar too.

`make ndc-preview` (`preview.sh`) refuses a report whose provenance is missing, describes other bytes or
another `generated_at`, records a dirty tree, or names a commit that is not HEAD of the repository the
script runs from. Rerun the drivers on a clean checkout of HEAD. `NDC_ALLOW_STALE=1` scores a
dirty or not-HEAD report anyway (`bean-scores.json` then sets `allow_stale` and lists every reason under
`stale_allowed`), but never a missing sidecar or one for other bytes or another `generated_at`: those mean
the commit is not known to belong to the report. The validated and provenance-checked files are the
ones copied into the preview (compared byte for byte after the copy). It also lists,
per scenario, the `source` report: file, commit, dirty flag, dirty paths, `binding` and `generated_at`.

## Rules

- **Fetch is the only network step.** `fetch.sh` fetches the git pins by full commit id (verified by
  object id and a clean checkout) and the turbo tarball by SHA-256. Every other target runs
  `fetch.sh --verify` first and fails, naming `make ndc-fetch`, when the cache is absent or not at
  the pin.
- **No vendoring.** The pragma repository and the CBOR dataset carry no licence. Their files, and
  bytes copied from them, never enter this repository; they live only in `.cache/` (gitignored).
- **Honest numbers only.** A report never counts a sample, vector or fixture as passing unless bean's
  production code produced the expected outcome. Known vector or oracle issues are reported as
  failures and listed, never matched (REPORT §5 of the analysis; `STATUS` in the agent work notes).
- **Never vacuous.** Each driver requires JUnit evidence that its task executed at least one test in
  this run (`lib.sh`: tests minus skipped is at least 1, no suite with failures or errors), and that the
  report file exists. With `NDC_SKIP_GRADLE=1` the report must also be newer than the sources, the Gradle
  build files (settings, properties, version catalog, root/module/testkit/`buildSrc` build scripts) and
  these drivers.

## The strict UPLC parse (opt-in)

By default `NdcUplcRunner` reads vector programs and goldens with `UplcParser.parse(text)`, the
canonicalising reading the vendored `252301cb` corpus pins. `-Dndc.uplc.strictParse=true` reads them with
`UplcParser.parse(text, PlutusRules.LEGACY_1_68)` instead (plutus 1.68: a `value` literal that is not
canonical is a parse error). `registerNdcTest` forwards every `-Dndc.*`, so:
`gradle :plutus-uplc:ndcUplcReport -Dndc.uplc.strictParse=true -Dndc.reportDir=<dir>` (the driver
`uplc.sh` does not pass it, so the default report stays the default). A strict report says so in
`implementation.notes`. Measured 1,056/1,059 by default and 1,049/1,059 strict; the seven that differ are
`builtin_constant_value_{duplicate_keys,empty_tokens,max_key_length_1,max_key_length_2,unordered,
zero_asset}` and `builtin_semantics_valuecontains_ccy_missing`. The owner decides the default.

## The ledger-rules ratchet

`ledger-rules.ratchet.json` maps each of the 277 five-digit fixture ids to what bean did: the
predicate name of its first rejection in the fixtures' vocabulary (amaru's Haskell constructor
names), `Accepted`, `DecodingFailure`, or `bean:<Variant>` / `bean:text` when bean's error names no
predicate. It holds no fixture title, description, category or bytes.

- `make ndc-ledger` fails on any difference in either direction and names every id
  (`id: ratchet=X observed=Y`). No report is left behind by a failing run.
- `make ndc-ledger-baseline` rewrites the file from the current run. Do that only in a triage commit
  that says why each changed id changed (a rule landed, a rule order changed, a vector was found
  wrong).
  **Order:** write the baseline first, then run the cbor, uplc and ledger reports. The drivers refuse
  (with `NDC_SKIP_GRADLE=1`) a report older than any file under `conformance/ndc/`, and the ratchet is
  one of them, so a report produced before the rewrite is stale and has to be rerun.
- The report's `result` is `pass` exactly when the fixture's expectation was met (the suite scores
  only that); the ratchet records the observed name, so a changed predicate on a passing fixture is
  still caught. Per-fixture expectation, bean's message, route and structured variant go to
  `<module>/build/reports/ndc-details/ledger-rules.json`, outside the validated directory.

## Parameters bean does not apply

The fixtures' protocol parameters carry keys bean's ledger does not apply (`ParamPolicy` in the
`ledger-conway` test sources decides every key; `ParamPolicyTest` pins the table against the fixture
model, so a new key without a decision fails). Nothing is dropped silently:

- **applied**: carried into `ProtocolParams` (a fixture whose reference-script tier or cap differs
  from bean's fixed values is refused). `min_stake_pool_cost` is applied since NDC-4
  (`ProtocolParams.minPoolCost`, the bound of `StakePoolCostTooLowPOOL`), so an `$override` of it
  runs.
- **tolerated**: the shared preset's value runs and the report says so. `implementation.posture.
  parameters_not_applied` lists each key with its reason, the NDC item for the rule it would feed
  (none remains: the last one, `min_stake_pool_cost`, is applied), how many fixtures carry it and
  which it affects. The details file adds `params_not_applied` and `params_not_applied_affecting`
  per fixture. Tolerating a value is not a pass.
- **refused**: an `$override` of a tolerated key, a nonzero `min_utxo_deposit_constant`, and any key
  without a decision make the fixture unsupported. It is reported as a non-pass named
  `bean:Unsupported` and pinned by the ratchet; it is never run with inputs bean does not apply.

## Driver contract

`<driver>.sh OUT_DIR` writes `OUT_DIR/<scenario-id>.json`. Each report:

- has the pragma envelope: `schema_version: "1"`, `scenario: "<id>"`, `generated_at` (UTC,
  ISO-8601, run time) and `implementation: {"name": "cardano-bean", "language": "Java"}`;
- validates against `.cache/ndc/pragma/scenarios/<id>/schema.json` (`make ndc-validate`).

The tests behind each task carry the JUnit tags `ndc` and `ndc-<scenario>` (`test` excludes `ndc`;
`buildSrc/.../NdcSupport.kt`). They read the system properties `ndc.cache`, `ndc.cborDataset`,
`ndc.conformance` and `ndc.reportDir`, and write `<module>/build/reports/ndc/<scenario-id>.json`.
With `NDC_SKIP_GRADLE=1` a driver skips the Gradle run (done elsewhere, results copied back) and
only collects the report and checks the evidence exists.

## Validation and the local preview

- `validate.py --schemas <dir> <reports...>` (`make ndc-validate`) validates reports (`.json`,
  `.json.zst`, `.json.gz`) against `<dir>/<scenario>/schema.json`, one `OK`/`FAIL` line per report with
  JSON-pointer error paths; exit 1 on any failure or when no report is found. It is stdlib only (the
  devshell has no `jsonschema`) and fails closed: a schema keyword it does not implement, or a `$ref`
  that does not resolve (checked up front, in every branch), is an error. Input is read strictly: `NaN`,
  `Infinity`, numbers that overflow to infinity and duplicate object keys are errors.
  Self-test: `python3 -m unittest discover -s conformance/ndc/tests` (run inside `nix develop`, where
  `zstd` is available for the `.zst` reference reports).
- `preview.sh <reports-dir> <preview-dir>` (`make ndc-preview`) copies the verified pragma cache to
  `<preview-dir>/site-src`, adds `nodes/cardano-bean/` from `site/` and bean's reports as
  `scenarios/<id>/preview/cardano-bean.json`, drops the nodes whose reports `build.py` would download
  (Dingo; the build must stay offline and its denominators are unaffected, see the script header), runs
  `build.py --preview` with the network blocked (`offline_run.py`) and writes bean's scores to
  `<preview-dir>/bean-scores.json`. It only deletes a preview directory it created (`.ndc-preview-dir`),
  and never the repository, the cache, `$HOME` or any directory above one of them.
- Three of the eight reference reports in the pinned suite do not satisfy the suite's own schemas
  (the legacy CBOR cardano-node report has no envelope; amaru's turbo `generated_at` is an object;
  cardano-node's turbo report has a `partial` key). `tests/test_validate.py` pins this. A bean report
  must follow the schema, not those reports.
