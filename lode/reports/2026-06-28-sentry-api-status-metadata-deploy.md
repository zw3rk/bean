---
type: Report
title: "bean-sentry-api status metadata deploy - 2026-06-28"
---

# bean-sentry-api status metadata deploy - 2026-06-28

Purpose: close the public `/v1/status` metadata gap from the previous status-route deploy. The route
already existed, but it reported `version_source=default` with null git/deploy/build fields.

## Deploy

Command:

```sh
nix develop --accept-flake-config .#coordinator-cf -c make sentry-api-cf-deploy
```

Deploy metadata emitted by `scripts/sentry-api-cf-deploy.sh`:

```text
WORKER_VERSION=0.1.0+4b07179a0ad2
WORKER_GIT_SHA=4b07179a0ad26fa983ade6ef2782974b9ef691ae
WORKER_DEPLOYED_AT=2026-06-28T06:37:44Z
WORKER_BUILD_ID=sentry-api-cf-20260628063744-4b07179a0ad2
```

Cloudflare deploy result:

```text
Current Version ID: db29b10a-23c1-46c3-b73f-c2af155faedc
custom domains: sentry.kalxas.com, sentry-api.kalxas.com
schedule: */5 * * * *
asset upload: no updated asset files
```

## Public status

Checked:

```sh
curl -fsS --max-time 30 https://sentry-api.kalxas.com/v1/status | jq .
```

Result summary:

```json
{
  "status": "ok",
  "service": "bean-sentry-api",
  "app_version": "0.1.0",
  "worker_version": "0.1.0+4b07179a0ad2",
  "version_source": "env",
  "git_sha": "4b07179a0ad26fa983ade6ef2782974b9ef691ae",
  "deployed_at": "2026-06-28T06:37:44Z",
  "build_id": "sentry-api-cf-20260628063744-4b07179a0ad2",
  "implemented_dexes": ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3"]
}
```

## Regression checks

```sh
bash scripts/test/sentry-api-cf-deploy-test.sh
bash scripts/test/dex-cnt-operational-evidence-test.sh
nix develop --accept-flake-config .#coordinator-cf -c make sentry-api-cf-test
nix develop --accept-flake-config .#coordinator-cf -c make sentry-api-cf-smoke
git diff --check
make docs-check
make verify-rules
```

Public DEX/CNT evidence after deploy:

```sh
bash scripts/cip26-public-evidence.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --require-dex-order-detail \
  --timeout=30
```

Output summary:

```text
rows=100
cip26_rows=80
implemented_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3
order-detail rows=3
HOSKY label/ticker present
PAW/CHICOIN pool label present
200 aggregate pair rows checked for raw-label leaks
```

## Result

The status metadata gap is closed for this deploy. Future Worker/static deploys and DEX/CNT reloads
still need their own evidence bundles with `/v1/status`, route counts, coverage set, decoded labels,
top-CNT registry rows, and UI evidence.
