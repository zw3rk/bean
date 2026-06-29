---
type: Report
title: "Sentry API db6014a deploy and filtered volume regression - 2026-06-29"
---

# Sentry API db6014a deploy and filtered volume regression - 2026-06-29

Scope: public Worker deploy from `work/cnt-dex-followups` to push the local no-pair
`/v1/dex/trades` and filtered DEX aggregate fixes, then capture no-credential public route evidence.

## Deploy

Command:

```bash
nix develop --accept-flake-config .#coordinator-cf -c bash scripts/sentry-api-cf-deploy.sh
```

Wrangler deployed `bean-sentry-api` with:

- Worker version: `0.1.0+db6014a012fb`
- Git SHA: `db6014a012fb6ad889e8d11df7a5ad9172e5e856`
- Deployed at: `2026-06-29T13:04:34Z`
- Build id: `sentry-api-cf-20260629130434-db6014a012fb`
- Cloudflare version id: `5c63b87c-791c-45d0-b30b-4bc7202323a7`

The archived status response is
[`public-worker-status-after-deploy.json`](sentry-api-worker-deploy-db6014a-20260629T130434Z/public-worker-status-after-deploy.json).

## Public Evidence

The deploy fixed the previously public stale routes:

- `GET /v1/dex/trades?network=mainnet&limit=5` returned HTTP 200 with `5` decoded rows in
  [`public-dex-trades-global.json`](sentry-api-worker-deploy-db6014a-20260629T130434Z/public-dex-trades-global.json).
- `GET /v1/dex/pairs?network=mainnet&dex=MINSWAP_V1&limit=5` returned HTTP 200 with filtered rows in
  [`public-dex-pairs-MINSWAP_V1.json`](sentry-api-worker-deploy-db6014a-20260629T130434Z/public-dex-pairs-MINSWAP_V1.json).

The same public check exposed a new filtered volume regression:

- `GET /v1/dex/volume?network=mainnet&dex=MINSWAP_V1&limit=5` returned HTTP 502.
- `GET /v1/dex/volume?network=mainnet&dex=MINSWAP_V2&limit=5` returned HTTP 502.
- `GET /v1/dex/volume?network=mainnet&dex=SUNDAESWAP_V3&limit=5` returned HTTP 502.

The archived failure bodies are:

- [`public-dex-volume-MINSWAP_V1-failed.txt`](sentry-api-worker-deploy-db6014a-20260629T130434Z/public-dex-volume-MINSWAP_V1-failed.txt)
- [`public-dex-volume-MINSWAP_V2-failed.txt`](sentry-api-worker-deploy-db6014a-20260629T130434Z/public-dex-volume-MINSWAP_V2-failed.txt)
- [`public-dex-volume-SUNDAESWAP_V3-failed.txt`](sentry-api-worker-deploy-db6014a-20260629T130434Z/public-dex-volume-SUNDAESWAP_V3-failed.txt)

All three failures report:

```text
Code: 43. DB::Exception: Illegal type String of argument for aggregate function sum.
```

## Local Fix

The filtered `/v1/dex/volume` path selected `toString(sum(ada_volume)) AS ada_volume` and then ordered
by `sum(ada_volume)`. On ClickHouse 24.3 this can resolve `ada_volume` inside the later aggregate to
the selected string alias, producing `sum(String)`.

The local Worker SQL now computes `sum(ada_volume) AS volume_raw` in a subquery, then stringifies
`volume_raw` only in the outer select and orders by `volume_raw`. Regression tests reject the old
`toString(sum(ada_volume)) AS ada_volume` and `ORDER BY sum(ada_volume)` patterns on the filtered route.

Public evidence remains open until this follow-up Worker is deployed and the full public evidence
scripts pass against the deployed route set.
