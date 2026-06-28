---
title: "Sentry API Worker boundary hardening deploy"
date: 2026-06-28
type: report
---

# Sentry API Worker boundary hardening deploy

Scope: deploy the Worker changes through `scripts/sentry-api-cf-deploy.sh` after the status/coverage
evidence hardening and pending-order body/query network-boundary fix. This does not claim new DEX
protocol coverage.

## Deploy

- command: `nix develop --accept-flake-config .#coordinator-cf -c make sentry-api-cf-deploy`
- Cloudflare Worker: `bean-sentry-api`
- Cloudflare version: `74ffab68-6511-4f65-ab12-ab4fb50b2beb`
- worker version: `0.1.0+2e7ab7462469`
- git SHA: `2e7ab746246914b6b4fd7328c90ce862f573ee59`
- deployed at: `2026-06-28T14:47:06Z`
- build id: `sentry-api-cf-20260628144706-2e7ab7462469`

Pre-deploy local verification:

- `nix develop --accept-flake-config .#coordinator-cf -c make sentry-api-cf-test`

## Public Evidence

Artifact directory:
`lode/reports/sentry-api-worker-boundary-deploy-20260628T144706Z/`

- `status.json`: public `/v1/status` reports `version_source=env`, the deployed worker version,
  commit SHA, deploy timestamp, build id, and `implemented_dexes`.
- `dex-coverage.json`: public `/v1/dex/coverage?network=mainnet` still reports
  `MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`.
- `status-coverage-check.json`: public status and coverage `implemented_dexes` sets match.
- `dex-pair-label-audit.json`: public DEX label audit passed with pools, pairs, volume, and trade
  samples.
- `cnt-label-audit.json`: public CNT label audit passed with token-list and token-detail samples.
- `cip26-public-evidence.txt`: CIP-26/top-CNT evidence and public DEX order-detail evidence passed.
- `dex-pools-mainnet.json` and `cnt-tokens-mainnet.json`: sampled public route bodies.

The full ClickHouse-backed `scripts/dex-cnt-operational-evidence.sh` bundle was not run from this
shell because neither `clickhouse-client` nor `CLICKHOUSE_HTTP_URL` was available in the environment.
Keep the recurring full operational evidence gate open for DEX/CNT reloads and protocol backfills.
