---
type: Report
title: "DEX order-book fills route fail-soft deploy - 2026-06-28"
---

# DEX Order-Book Fills Route Fail-Soft Deploy - 2026-06-28

## Scope

Fix the public placeholder route for future order-book fills. Before this deploy,
`/v1/dex/orderbook/fills?network=mainnet&limit=5` returned HTTP `502` because the future
ClickHouse table `sentry.dex_orderbook_fill` has not been created/loaded yet.

The route now treats only a missing `sentry.dex_orderbook_fill` table as optional and returns an empty
array. Other ClickHouse failures still surface as `502`.

This does not claim MuesliSwap or GeniusYield order-book public coverage. Those remain blocked on
real matched/cancelled/redeemer/payout/fill fixtures, decoders, export/load, public routes with data,
and UI evidence.

## Local Verification

```sh
make sentry-api-cf-test
git diff --check
make docs-check
make verify-rules
```

Results:

- Worker/panel tests: `180` passed.
- New regressions prove:
  - normal `/v1/dex/orderbook/fills` rows are still label-enriched;
  - missing `sentry.dex_orderbook_fill` returns `[]`;
  - unrelated ClickHouse failures still return `502`;
  - malformed pair filters still reject before ClickHouse.
- `docs-check`: passed with the existing ADR-numbering warnings.
- `verify-rules`: passed.

## Deploy

Command:

```sh
make sentry-api-cf-deploy
```

Deploy metadata:

- Worker version: `0.1.0+6aaae430e907`
- Git SHA: `6aaae430e9071dffd3157db72e10938d3e852b80`
- Deployed at: `2026-06-28T08:46:30Z`
- Build ID: `sentry-api-cf-20260628084630-6aaae430e907`
- Cloudflare Worker version ID: `86ad3b91-d562-45b5-9dcf-d9bc472c5fd0`

Public `/v1/status` after deploy:

```json
{
  "status": "ok",
  "worker_version": "0.1.0+6aaae430e907",
  "git_sha": "6aaae430e9071dffd3157db72e10938d3e852b80",
  "deployed_at": "2026-06-28T08:46:30Z",
  "build_id": "sentry-api-cf-20260628084630-6aaae430e907",
  "implemented_dexes": ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3"]
}
```

Public order-book fill route after deploy:

```sh
curl -sS --max-time 30 -i \
  'https://sentry-api.kalxas.com/v1/dex/orderbook/fills?network=mainnet&limit=5'
```

Result:

```text
HTTP/2 200
content-type: application/json
cache-control: public, max-age=5

[]
```

Public evidence after deploy:

```sh
bash scripts/cip26-public-evidence.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --require-dex-order-detail \
  --timeout=30

bash scripts/dex-pair-label-audit.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --limit=50 \
  --trade-pair-limit=10 \
  --trade-limit=25 \
  --timeout=30 \
  --out=/tmp/dex-pair-label-audit-mainnet-after-orderbook.json
```

Results:

- Public CNT evidence: `rows=100`, `cip26_rows=80`.
- Public DEX coverage: `MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`.
- Public DEX order-detail evidence: `rows=3`.
- Public HOSKY evidence: `label=HOSKY`, `ticker=HOSKY`, `supply=1000000000000001`,
  `holders=153340`.
- DEX pair-label audit: `pools=200`, `pairs=200`, `volume=100`, `trades=228`,
  `labels=2712`, `shortened_raw_fallbacks=6`.
