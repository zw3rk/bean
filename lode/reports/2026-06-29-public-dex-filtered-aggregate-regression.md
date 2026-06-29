---
type: Report
title: "Public DEX filtered aggregate regression - 2026-06-29"
---

# Public DEX filtered aggregate regression - 2026-06-29

Scope: no-credential public evidence recheck against `https://sentry-api.kalxas.com` while continuing
the DEX/CNT backlog. This report records the public failure that exposed the local Worker SQL fix.

## Commands

```bash
nix develop --accept-flake-config -c bash scripts/cip26-public-evidence.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --require-dex-order-detail

nix develop --accept-flake-config -c bash scripts/dex-pair-label-audit.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --require-dex=MINSWAP_V1 \
  --require-dex=MINSWAP_V2 \
  --require-dex=SUNDAESWAP_V3

nix develop --accept-flake-config -c bash scripts/cnt-label-audit.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com
```

## Public Results

- `scripts/cnt-label-audit.sh` passed:
  `tokens=100`, `detail_rows=25`, `registry_rows=102`, `labels=125`,
  `shortened_raw_fallbacks=0`.
- `scripts/cip26-public-evidence.sh --require-dex-order-detail` failed before route validation because
  public `GET /v1/dex/trades?network=mainnet&limit=5` returned HTTP 400 with `{"error":"bad pair"}`.
  The local branch already has the no-pair `/v1/dex/trades` fix and regression tests; public deploy
  evidence remains open.
- `scripts/dex-pair-label-audit.sh --require-dex=...` failed because filtered public
  `/v1/dex/pairs?network=mainnet&dex=<DEX>&limit=200` returned HTTP 502. The ClickHouse error was:
  `Aggregate function any(dex) AS dex is found in WHERE in query`.

## Local Fix

The filtered aggregate failure is caused by ClickHouse alias substitution: selecting `any(dex) AS dex`
and filtering `WHERE dex = '<DEX>'` can substitute the aggregate alias into the `WHERE` clause. The
local Worker SQL now emits the validated filtered DEX as a string literal on filtered aggregate routes
instead of `any(dex) AS dex`.

This is a local code fix only. Public DEX evidence remains open until the Worker is deployed and the
public evidence scripts pass against the deployed route set.
