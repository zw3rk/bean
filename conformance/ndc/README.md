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
