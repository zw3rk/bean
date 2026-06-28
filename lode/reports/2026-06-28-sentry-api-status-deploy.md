---
type: Report
title: "Sentry API status route deploy evidence - 2026-06-28"
---

# Sentry API status route deploy evidence - 2026-06-28

At `2026-06-28T06:24:24Z`, Worker `bean-sentry-api` was deployed with:

- Cloudflare Worker version id: `7f09c79a-8bb1-4b69-9256-d2ce031638a4`
- Custom domains: `sentry.kalxas.com`, `sentry-api.kalxas.com`
- Scheduled trigger: `*/5 * * * *`
- Asset upload: no updated asset files

Public route evidence after deploy:

- `GET https://sentry-api.kalxas.com/v1/status`
  returned `status=ok`, `service=bean-sentry-api`, `app_version=0.1.0`,
  `worker_version=0.1.0`, `version_source=default`, and
  `implemented_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`.
- `GET https://sentry-api.kalxas.com/v1/dex/coverage?network=mainnet`
  returned implemented DEX coverage for `MINSWAP_V1`, `MINSWAP_V2`, and `SUNDAESWAP_V3`.
- `scripts/cip26-public-evidence.sh --network=mainnet --api-base=https://sentry-api.kalxas.com --require-dex-order-detail`
  passed with `rows=100`, `cip26_rows=80`, `order-detail rows=3`, top-CNT `HOSKY`,
  public DEX pool label `PAW/CHICOIN`, and 200 aggregate pair rows checked for raw-label leaks.
- `nix develop --accept-flake-config .#coordinator-cf -c make sentry-api-cf-smoke`
  passed local Wrangler smoke for health/status, SSE init, push update, auth rejection, and WebSocket init.

Pre-deploy status-route check:

- `GET https://sentry-api.kalxas.com/v1/status?network=mainnet` returned `404`, proving the public
  status route was not already live before the deploy.

Open follow-ups:

- Future Worker/static deploys and DEX/CNT reloads must still archive fresh route counts, decoded
  labels, coverage set, status payload, and UI evidence.
- `WORKER_VERSION`/`WORKER_GIT_SHA`/`WORKER_DEPLOYED_AT`/`WORKER_BUILD_ID` were not set in the deployed
  Worker vars; `/v1/status` therefore reports `version_source=default`.
