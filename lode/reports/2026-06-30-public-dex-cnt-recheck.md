---
type: Report
title: "Public DEX/CNT route recheck"
---

# Public DEX/CNT route recheck

Date: 2026-06-30 KST / 2026-06-29 UTC

## Result

No public DEX/CNT drift was found in this no-secret recheck.

The evidence bundle is archived under
[`public-dex-cnt-recheck-20260629T150700Z/`](public-dex-cnt-recheck-20260629T150700Z/). This is a
drift check for the already-public row set only. It does not close future DEX protocol coverage,
future CNT/CIP-26 reload health, deterministic mempool, live pending/filled proof, or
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
set -euo pipefail

OUT=lode/reports/public-dex-cnt-recheck-20260629T150700Z
mkdir -p "$OUT"
curl -fsS --max-time 30 https://sentry-api.kalxas.com/v1/status > "$OUT/status.json"
curl -fsS --max-time 30 'https://sentry-api.kalxas.com/v1/dex/coverage?network=mainnet' > "$OUT/dex-coverage.json"
bash scripts/cip26-public-evidence.sh --network=mainnet --api-base=https://sentry-api.kalxas.com --require-dex-order-detail --timeout=30 2>&1 | tee "$OUT/cip26-public-evidence.txt"
bash scripts/dex-pair-label-audit.sh --network=mainnet --api-base=https://sentry-api.kalxas.com --require-dex=MINSWAP_V1 --require-dex=MINSWAP_V2 --require-dex=SUNDAESWAP_V3 --timeout=30 --out="$OUT/dex-pair-label-audit.json" 2>&1 | tee "$OUT/dex-pair-label-audit.txt"
bash scripts/cnt-label-audit.sh --network=mainnet --api-base=https://sentry-api.kalxas.com --timeout=30 --out="$OUT/cnt-label-audit.json" 2>&1 | tee "$OUT/cnt-label-audit.txt"

test -s "$OUT/status.json"
test -s "$OUT/dex-coverage.json"
test -s "$OUT/cip26-public-evidence.txt"
test -s "$OUT/dex-pair-label-audit.txt"
test -s "$OUT/dex-pair-label-audit.json"
test -s "$OUT/cnt-label-audit.txt"
test -s "$OUT/cnt-label-audit.json"
```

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

## Open gates

- `WINGRIDERS_V2` remains implemented-only, not public row coverage.
- New public DEX rows still require their own export/backfill, ClickHouse load, Worker/static deploy,
  `/v1/dex/coverage`, label audit, and dashboard evidence.
- CNT/CIP-26 remains a recurring production-health gate for future refreshes.
- Deterministic mainnet mempool body capture and live pending/filled proof remain open.
