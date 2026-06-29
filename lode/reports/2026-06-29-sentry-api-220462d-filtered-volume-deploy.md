---
type: Report
title: "Sentry API filtered volume deploy - 2026-06-29"
---

# Sentry API filtered volume deploy - 2026-06-29

Scope: deploy and verify the follow-up Worker fix for filtered `/v1/dex/volume?dex=<DEX>` after the
`db6014a` deploy exposed ClickHouse `sum(String)` failures.

## Deploy

Command:

```bash
nix develop --accept-flake-config .#coordinator-cf -c bash scripts/sentry-api-cf-deploy.sh
```

Wrangler deployed `bean-sentry-api` with:

- Worker version: `0.1.0+220462deb1f7`
- Git SHA: `220462deb1f71741458cdcc3059b05b0a7d7da18`
- Deployed at: `2026-06-29T13:12:20Z`
- Build id: `sentry-api-cf-20260629131220-220462deb1f7`
- Cloudflare version id: `bd621efe-b169-4990-be65-ef1bf63165ed`

The archived status response is
[`public-worker-status-after-deploy.json`](sentry-api-worker-deploy-220462d-20260629T131220Z/public-worker-status-after-deploy.json).

## Public Route Evidence

The no-pair trades route and filtered aggregate routes now return HTTP 200:

- `GET /v1/dex/trades?network=mainnet&limit=5`: `5` rows in
  [`public-dex-trades-global.json`](sentry-api-worker-deploy-220462d-20260629T131220Z/public-dex-trades-global.json).
- `GET /v1/dex/pairs?network=mainnet&dex=MINSWAP_V1&limit=5`: archived as
  [`public-dex-pairs-MINSWAP_V1.json`](sentry-api-worker-deploy-220462d-20260629T131220Z/public-dex-pairs-MINSWAP_V1.json).
- `GET /v1/dex/pairs?network=mainnet&dex=MINSWAP_V2&limit=5`: archived as
  [`public-dex-pairs-MINSWAP_V2.json`](sentry-api-worker-deploy-220462d-20260629T131220Z/public-dex-pairs-MINSWAP_V2.json).
- `GET /v1/dex/pairs?network=mainnet&dex=SUNDAESWAP_V3&limit=5`: archived as
  [`public-dex-pairs-SUNDAESWAP_V3.json`](sentry-api-worker-deploy-220462d-20260629T131220Z/public-dex-pairs-SUNDAESWAP_V3.json).
- `GET /v1/dex/volume?network=mainnet&dex=MINSWAP_V1&limit=5`: `100` rows in
  [`public-dex-volume-MINSWAP_V1.json`](sentry-api-worker-deploy-220462d-20260629T131220Z/public-dex-volume-MINSWAP_V1.json).
- `GET /v1/dex/volume?network=mainnet&dex=MINSWAP_V2&limit=5`: `100` rows in
  [`public-dex-volume-MINSWAP_V2.json`](sentry-api-worker-deploy-220462d-20260629T131220Z/public-dex-volume-MINSWAP_V2.json).
- `GET /v1/dex/volume?network=mainnet&dex=SUNDAESWAP_V3&limit=5`: `100` rows in
  [`public-dex-volume-SUNDAESWAP_V3.json`](sentry-api-worker-deploy-220462d-20260629T131220Z/public-dex-volume-SUNDAESWAP_V3.json).

The public status response still reports current public row coverage as
`MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`; this deploy does not claim WingRiders or additional protocol
coverage.

## Evidence Scripts

Commands:

```bash
bash scripts/cip26-public-evidence.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --require-dex-order-detail

bash scripts/dex-pair-label-audit.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --require-dex=MINSWAP_V1 \
  --require-dex=MINSWAP_V2 \
  --require-dex=SUNDAESWAP_V3 \
  --out=lode/reports/sentry-api-worker-deploy-220462d-20260629T131220Z/dex-pair-label-audit.json

bash scripts/cnt-label-audit.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --out=lode/reports/sentry-api-worker-deploy-220462d-20260629T131220Z/cnt-label-audit.json
```

Results:

- [`cip26-public-evidence.txt`](sentry-api-worker-deploy-220462d-20260629T131220Z/cip26-public-evidence.txt)
  passed with public DEX order-detail rows, HOSKY list/detail evidence, PAW/CHICOIN pool evidence, and
  aggregate pair-label checks.
- [`dex-pair-label-audit.txt`](sentry-api-worker-deploy-220462d-20260629T131220Z/dex-pair-label-audit.txt)
  passed with `pools=200`, `pairs=200`, `volume=100`, `trades=5754`, and `shortened_raw_fallbacks=25`.
- [`cnt-label-audit.txt`](sentry-api-worker-deploy-220462d-20260629T131220Z/cnt-label-audit.txt)
  passed with `tokens=100`, `detail_rows=25`, `registry_rows=102`, and `shortened_raw_fallbacks=0`.
