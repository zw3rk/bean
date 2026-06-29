---
type: Report
title: "Public DEX/CNT recheck wrapper fix"
---

# Public DEX/CNT recheck wrapper fix

Date: 2026-06-30 KST / 2026-06-29 UTC

## Result

The no-secret public DEX/CNT wrapper now passes again against the live public API, and the current
public row set is unchanged.

Evidence bundle:
[`public-dex-cnt-recheck-20260629T160910Z/`](public-dex-cnt-recheck-20260629T160910Z/).

This fixes an evidence-wrapper regression only. It does not close WingRiders public coverage,
future DEX protocol coverage, recurring CNT/CIP-26 reload health, deterministic mempool proof, live
pending/filled proof, deploy/status evidence, or final fast-forward landing.

## Regression

The first continuation run of:

```sh
bash scripts/public-dex-cnt-recheck.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --run-id=<run>
```

failed in `cip26-public-evidence.sh` with:

```text
error: no MINSWAP_V1 pair produced populated DEX order-detail evidence; last error: DEX trades route has no populated order_ref rows
```

The public `/v1/dex/trades?network=mainnet&limit=5` route still had populated SundaeSwap V3
`order_ref` rows. The failure was caused by the wrapper passing the default public DEX set
(`MINSWAP_V1`, `MINSWAP_V2`, `SUNDAESWAP_V3`) into `cip26-public-evidence.sh` while also setting
`--require-dex-order-detail`. In that mode `cip26-public-evidence.sh` intentionally requires
order-context rows for each requested DEX. That is too strict for AMM protocols whose public row
coverage is valid without populated `order_ref` fields.

## Fix

`scripts/public-dex-cnt-recheck.sh` now keeps the order-detail proof global whenever
`--require-dex-order-detail` is enabled. Per-DEX public route/label coverage remains enforced by
`scripts/dex-pair-label-audit.sh --require-dex=<DEX>`.

Regression coverage in `scripts/test/public-dex-cnt-recheck-test.sh` now fails if the wrapper sends
default AMM DEX requirements down the order-detail-specific CIP-26 evidence path again.

Focused verification:

```sh
bash scripts/test/public-dex-cnt-recheck-test.sh
bash scripts/public-dex-cnt-recheck.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --run-id=20260629T160910Z
```

## Public status

`/v1/status` reported:

- Worker version: `0.1.0+220462deb1f7`
- git SHA: `220462deb1f71741458cdcc3059b05b0a7d7da18`
- deployed at: `2026-06-29T13:12:20Z`
- implemented DEXes: `MINSWAP_V1`, `MINSWAP_V2`, `SUNDAESWAP_V3`, `WINGRIDERS_V2`
- public row DEXes: `MINSWAP_V1`, `MINSWAP_V2`, `SUNDAESWAP_V3`

`/v1/dex/coverage?network=mainnet` reported the same implemented/public-row split.

## Evidence summary

- `cip26-public-evidence.sh` passed with 100 CNT rows and 80 CIP-26 rows.
- Public global DEX trades evidence returned 5 rows.
- Public order-detail evidence returned 3 populated rows.
- HOSKY still renders as `HOSKY` on list and detail routes.
- The public DEX pool sample still renders `PAW/CHICOIN`.
- `dex-pair-label-audit.sh` checked 5,754 sampled trades and 30,216 labels; it found 25 explicit
  shortened raw fallbacks and no errors.
- Required DEX evidence remains present for `MINSWAP_V1`, `MINSWAP_V2`, and `SUNDAESWAP_V3`.
- `cnt-label-audit.sh` checked 100 token rows and 25 detail rows; it found 102 registry-enriched rows
  and no errors.

## Open gates

- `WINGRIDERS_V2` remains implemented-only, not public row coverage.
- New public DEX rows still require their own export/backfill, ClickHouse load, Worker/static deploy,
  `/v1/dex/coverage`, label audit, and dashboard evidence.
- CNT/CIP-26 remains a recurring production-health gate for future refreshes.
- Deterministic mainnet mempool body capture and live pending/filled proof remain open.
