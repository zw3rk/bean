---
type: Report
title: "No-secret public drift evidence - 2026-06-30"
---

# No-secret public drift evidence - 2026-06-30

Scope: no-secret public route/source refresh for the current deployed Sentry API while production
inputs remain parked. This is drift evidence only. It does not close production DEX coverage,
recurring CNT/CIP-26 reload, Worker/static deploy evidence, deterministic mempool/live order proof,
or Splash/Spectrum and VyFinance source-authority gates.

## Run

- Run id: `20260630T044213Z`
- Branch: `work/cnt-dex-followups`
- Public API base: `https://sentry-api.kalxas.com`
- Result: all three requested public/no-secret commands passed.

Commands:

```sh
RUN=$(date -u +%Y%m%dT%H%M%SZ)
bash scripts/public-dex-cnt-recheck.sh --network=mainnet --api-base=https://sentry-api.kalxas.com --run-id="$RUN"
bash scripts/public-mempool-recheck.sh --network=mainnet --api-base=https://sentry-api.kalxas.com --run-id="$RUN"
bash scripts/source-authority-recheck.sh --run-id="$RUN"
```

The concrete `RUN` value used for all commands was `20260630T044213Z`.

## Artifacts

- [`public-dex-cnt-recheck-20260630T044213Z/`](public-dex-cnt-recheck-20260630T044213Z/):
  `command.log`, `status.json`, `dex-coverage.json`, `cip26-public-evidence.txt`,
  `dex-pair-label-audit.{txt,json}`, and `cnt-label-audit.{txt,json}`.
- [`public-mempool-recheck-20260630T044213Z/`](public-mempool-recheck-20260630T044213Z/):
  `command.log`, `status.json`, `public-mempool.json`, and `public-mempool-summary.json`.
- [`source-authority-recheck-20260630T044213Z/`](source-authority-recheck-20260630T044213Z/):
  `command.log`, `source-urls.txt`, GitHub/source snapshots, summary JSON, headers, keyword scan,
  and SHA-256 files.

## Evidence Summary

Public DEX/CNT recheck passed:

- Worker status: `worker_version=0.1.0+220462deb1f7`,
  `git_sha=220462deb1f71741458cdcc3059b05b0a7d7da18`,
  `deployed_at=2026-06-29T13:12:20Z`.
- DEX coverage remains split between implemented and public rows:
  `implemented_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2`;
  `public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`.
- CNT/CIP-26 evidence passed with `rows=100`, `cip26_rows=80`.
- Public DEX global trades evidence returned `rows=5`; order-detail evidence returned `rows=3`.
- HOSKY still renders as `HOSKY` on list/detail routes with `holders=153340`.
- DEX pair-label audit passed with `pools=200`, `pairs=200`, `volume=100`,
  `orderbook_fills=0`, `trades=5754`, `labels=30216`, and `shortened_raw_fallbacks=25`.
- CNT label audit passed with `tokens=100`, `detail_rows=25`, `registry_rows=102`,
  `labels=125`, and `shortened_raw_fallbacks=0`.

Public mempool recheck passed as route/schema evidence, but the public route remains empty:

- `capture_at=2026-06-30T04:45:30Z`
- `row_count=0`
- `body_rows=0`
- `id_only_rows=0`
- `freshest_last_seen=""`

Source-authority recheck passed as a public snapshot refresh, but it did not provide authority
closure:

- `spectrum-settings.sha256=c1368ac76db49a769626ec6f9d9029f6d1f651c3f344266da5950c12d400b64c`
  with `operation_like_keys=20`.
- Splash pools overview summary remains `row_count=1217` across `cfmm:v1`, `cfmm:v2`,
  `cfmm:v4`, `cfmm:v5`, `cfmm:v6`, `stable:v1`, `weighted:v1`, and `weighted:v2`.
- `vyfi-lp.sha256=9ee90a30d530925bd5cc09e037f884aac43673cb844a27f27cbbde4e2c5f2a30`
  with `row_count=307` and `307` unique pool/order validator UTxO addresses.
- `vyfi-dex-doc.sha256=52a8daf5d3662f3802b1bbd66b47fafa577f5170ac493e3207e214d6ea445b54`.

## Gate Status

This report does not close any production acceptance gate. In particular, it does not close
production coverage, production reload, production deploy, deterministic mempool/live order proof, or
source-authority gates. WingRiders remains implemented-only until production export/load/public
evidence exists; public mempool remains route evidence only until controlled body/live-order evidence
exists; Splash/Spectrum and VyFinance remain blocked until durable deployed-source/hash authority
exists.
