---
type: Report
title: "Public DEX/CNT route recheck"
---

# Public DEX/CNT route recheck

Date: 2026-06-30 KST / 2026-06-29 UTC

## Result

No public DEX/CNT drift was found in this no-secret recheck.

Evidence bundles are archived under:

- [`public-dex-cnt-recheck-20260629T150700Z/`](public-dex-cnt-recheck-20260629T150700Z/)
- [`public-dex-cnt-recheck-20260629T174704Z/`](public-dex-cnt-recheck-20260629T174704Z/)
- [`public-dex-cnt-recheck-20260629T191421Z/`](public-dex-cnt-recheck-20260629T191421Z/)
- [`public-dex-cnt-recheck-20260629T200735Z/`](public-dex-cnt-recheck-20260629T200735Z/)

These are drift checks for the already-public row set only. They do not close future DEX protocol
coverage, future CNT/CIP-26 reload health, deterministic mempool, live pending/filled proof, or
fast-forward-only landing gates.

## Public status

`/v1/status` reported:

- service: `bean-sentry-api`
- app version: `0.1.0`
- Worker version: `0.1.0+220462deb1f7`
- git SHA: `220462deb1f71741458cdcc3059b05b0a7d7da18`
- deployed at: `2026-06-29T13:12:20Z`
- implemented DEXes: `MINSWAP_V1`, `MINSWAP_V2`, `SUNDAESWAP_V3`, `WINGRIDERS_V2`
- public row DEXes: `MINSWAP_V1`, `MINSWAP_V2`, `SUNDAESWAP_V3`

`/v1/dex/coverage?network=mainnet` reported the same implemented/public-row split.

## Evidence commands

```sh
bash scripts/public-dex-cnt-recheck.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --run-id=20260629T150700Z
```

The wrapper uses `set -euo pipefail`, captures the script transcripts through `tee`, and verifies all
expected artifacts are non-empty. It is intentionally scoped to no-secret public drift evidence; use
`scripts/dex-cnt-operational-evidence.sh` for operator-run deploy/reload acceptance.

## Evidence summary

- `cip26-public-evidence.sh` passed with 100 CNT rows and 80 CIP-26 rows.
- Public DEX global trades evidence returned 5 rows.
- Public DEX order-detail evidence returned 3 rows.
- HOSKY still renders as `HOSKY` on list and detail routes, with supply
  `1000000000000001` and 153,340 holders.
- The public DEX pool sample still renders `PAW/CHICOIN`.
- `dex-pair-label-audit.sh` checked 7,754 rows and 30,216 labels across pools, pairs, volume,
  order-book fills, and sampled trades; it found 25 explicit shortened raw fallbacks and no errors.
- Required DEX samples were present for `MINSWAP_V1`, `MINSWAP_V2`, and `SUNDAESWAP_V3`.
- `cnt-label-audit.sh` checked 100 token rows and 25 detail rows; it found 102 registry-enriched rows,
  50 decimal-adjusted supply rows, zero shortened raw fallbacks, and no errors.

## Continuation Recheck

The later `20260629T174704Z` run used the same wrapper command and again passed. It reported:

- Worker version `0.1.0+220462deb1f7`, git SHA
  `220462deb1f71741458cdcc3059b05b0a7d7da18`, deployed at `2026-06-29T13:12:20Z`.
- Implemented DEXes: `MINSWAP_V1`, `MINSWAP_V2`, `SUNDAESWAP_V3`, `WINGRIDERS_V2`.
- Public row DEXes: `MINSWAP_V1`, `MINSWAP_V2`, `SUNDAESWAP_V3`.
- `cip26-public-evidence.sh` passed with 100 CNT rows and 80 CIP-26 rows.
- Public global DEX trades evidence returned 5 rows and order-detail evidence returned 3 rows.
- HOSKY still renders as `HOSKY` on list and detail routes.
- `dex-pair-label-audit.sh` checked 200 pools, 200 pairs, 100 volume rows, 0 order-book fills, 5,754
  sampled trades, and 30,216 labels; it found 25 explicit shortened raw fallbacks and no errors.
- `cnt-label-audit.sh` checked 100 token rows and 25 detail rows; it found 102 registry-enriched rows
  and no errors.

## Latest Continuation Recheck

The later `20260629T191421Z` run used the same wrapper command and again passed. It reported:

- Worker version `0.1.0+220462deb1f7`, git SHA
  `220462deb1f71741458cdcc3059b05b0a7d7da18`, deployed at `2026-06-29T13:12:20Z`.
- Implemented DEXes: `MINSWAP_V1`, `MINSWAP_V2`, `SUNDAESWAP_V3`, `WINGRIDERS_V2`.
- Public row DEXes: `MINSWAP_V1`, `MINSWAP_V2`, `SUNDAESWAP_V3`.
- `cip26-public-evidence.sh` passed with 100 CNT rows and 80 CIP-26 rows.
- Public global DEX trades evidence returned 5 rows and order-detail evidence returned 3 rows.
- HOSKY still renders as `HOSKY` on list and detail routes.
- `dex-pair-label-audit.sh` checked 200 pools, 200 pairs, 100 volume rows, 0 order-book fills, 5,754
  sampled trades, and 30,216 labels; it found 25 explicit shortened raw fallbacks and no errors.
- `cnt-label-audit.sh` checked 100 token rows and 25 detail rows; it found 102 registry-enriched rows
  and no errors.

## Post-worker-refresh Recheck

The later `20260629T200735Z` run used the same wrapper command after the parallel worker refresh and
again passed. It reported:

- Worker version `0.1.0+220462deb1f7`, git SHA
  `220462deb1f71741458cdcc3059b05b0a7d7da18`, deployed at `2026-06-29T13:12:20Z`.
- Implemented DEXes: `MINSWAP_V1`, `MINSWAP_V2`, `SUNDAESWAP_V3`, `WINGRIDERS_V2`.
- Public row DEXes: `MINSWAP_V1`, `MINSWAP_V2`, `SUNDAESWAP_V3`.
- `cip26-public-evidence.sh` passed with 100 CNT rows and 80 CIP-26 rows.
- Public global DEX trades evidence returned 5 rows and order-detail evidence returned 3 rows.
- HOSKY still renders as `HOSKY` on list and detail routes.
- The public DEX pool sample still renders `PAW/CHICOIN`.
- `dex-pair-label-audit.sh` checked 200 pools, 200 pairs, 100 volume rows, 0 order-book fills, 5,754
  sampled trades, and 30,216 labels; it found 25 explicit shortened raw fallbacks and no errors.
- `cnt-label-audit.sh` checked 100 token rows and 25 detail rows; it found 102 registry-enriched rows
  and no errors.

## Open gates

- `WINGRIDERS_V2` remains implemented-only, not public row coverage.
- New public DEX rows still require their own export/backfill, ClickHouse load, Worker/static deploy,
  `/v1/dex/coverage`, label audit, and dashboard evidence.
- CNT/CIP-26 remains a recurring production-health gate for future refreshes.
- Deterministic mainnet mempool body capture and live pending/filled proof remain open.
