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
| `uplc-turbo` | the 10,000 benchmark ids of the reference report, measured | `turbo.sh` | `:plutus-uplc:ndcTurboReport` |

## Running it

```
make ndc-fetch      # NETWORK, explicit: every pin in pins.env (+ the CBOR dataset pin) into .cache/
make ndc-reports    # offline: cbor + uplc + ledger reports, then validate every report present
make ndc-turbo      # offline, opt-in, bounded by NDC_TURBO_TIMEOUT (seconds)
make ndc-preview    # offline: a local site preview with bean included (NDC_PREVIEW_DIR)
```

Reports land in `build/reports/ndc/<scenario-id>.json`. None of these targets is part of
`make check` or `make policy-check`.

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
  this run (`lib.sh`), and that the report file exists.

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
- The report's `result` is `pass` exactly when the fixture's expectation was met (the suite scores
  only that); the ratchet records the observed name, so a changed predicate on a passing fixture is
  still caught. Per-fixture expectation, bean's message, route and structured variant go to
  `<module>/build/reports/ndc-details/ledger-rules.json`, outside the validated directory.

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
  devshell has no `jsonschema`) and fails closed: a schema keyword it does not implement is an error.
  Self-test: `python3 -m unittest discover -s conformance/ndc/tests` (run inside `nix develop`, where
  `zstd` is available for the `.zst` reference reports).
- `preview.sh <reports-dir> <preview-dir>` (`make ndc-preview`) copies the verified pragma cache to
  `<preview-dir>/site-src`, adds `nodes/cardano-bean/` from `site/` and bean's reports as
  `scenarios/<id>/preview/cardano-bean.json`, drops the nodes whose reports `build.py` would download
  (Dingo; the build must stay offline and its denominators are unaffected, see the script header), runs
  `build.py --preview` with the network blocked (`offline_run.py`) and writes bean's scores to
  `<preview-dir>/bean-scores.json`. It only deletes a preview directory it created (`.ndc-preview-dir`).
- Three of the eight reference reports in the pinned suite do not satisfy the suite's own schemas
  (the legacy CBOR cardano-node report has no envelope; amaru's turbo `generated_at` is an object;
  cardano-node's turbo report has a `partial` key). `tests/test_validate.py` pins this. A bean report
  must follow the schema, not those reports.
