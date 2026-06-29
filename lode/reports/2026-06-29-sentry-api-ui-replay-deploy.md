---
title: "Sentry API pending-order UI replay deploy"
date: 2026-06-29
type: report
---

# Sentry API pending-order UI replay deploy

Scope: deploy the Worker/static bundle containing the pending-order mempool-table replay helpers and
tests from commit `1dc03aa60ec8b89395fd15cdb96cd5a466dd1019`. This does not claim new DEX public
rows.

## Deploy

- command: `nix develop --accept-flake-config .#coordinator-cf -c make sentry-api-cf-deploy`
- pre-deploy verification: `nix develop --accept-flake-config .#coordinator-cf -c make sentry-api-cf-test`
- Cloudflare Worker: `bean-sentry-api`
- Cloudflare version: `c4e66320-b034-4ab3-9696-b88d68ae69d7`
- worker version: `0.1.0+1dc03aa60ec8`
- git SHA: `1dc03aa60ec8b89395fd15cdb96cd5a466dd1019`
- deployed at: `2026-06-29T01:01:09Z`
- build id: `sentry-api-cf-20260629010109-1dc03aa60ec8`
- uploaded static assets: `/index.html`, `/panel-format.js`

## Public Evidence

Artifact directory:
`lode/reports/sentry-api-ui-replay-deploy-20260629T010109Z/`

- `status.json`: live `/v1/status` reports the deployed worker version, commit SHA, deploy
  timestamp, build id, `implemented_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2`, and
  `public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`.
- `dex-coverage.json`: live `/v1/dex/coverage?network=mainnet` matches `/v1/status` for both
  implemented and public-row protocol sets.
- `status-coverage-check.json`: records `status_coverage_match=true` and
  `wingriders_pool_rows=0`, which keeps WingRiders public coverage gated on a future production
  backfill/load.
- `cip26-public-evidence.txt`: public CIP-26, top-CNT, DEX coverage, DEX order-detail, pools, and
  pairs checks passed.
- `dex-pair-label-audit.json`: public DEX label audit passed with `rows_checked=2215`,
  `checked_labels=8660`, and `errors=[]`.
- `cnt-label-audit.json`: public CNT label audit passed with `rows_checked=125`,
  `registry_rows=102`, the required HOSKY fingerprint row, and `errors=[]`.
- `mempool-mainnet.json`, `dex-pools-mainnet.json`, `dex-pools-wingriders.json`,
  `cnt-tokens-mainnet.json`, and `observatory-index.html`: sampled live route/static artifacts.

Recurring full DEX/CNT operational evidence remains open for future DEX/CNT reloads and protocol
backfills, especially any claim that `WINGRIDERS_V2` has public row coverage.
