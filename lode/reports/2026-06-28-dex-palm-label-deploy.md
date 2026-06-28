---
type: Report
title: "DEX PALM label fix deploy - 2026-06-28"
---

# DEX PALM Label Fix Deploy - 2026-06-28

## Scope

Fix the public DEX volume label regression where `/v1/dex/volume?network=mainnet` rendered the
asset-name hex `50414c4d0a` as a bare raw pair side:

```text
ADA/50414c4d0a
```

The asset bytes are printable `PALM` with a trailing newline. The Worker and dashboard formatter now
trim only edge control/whitespace bytes for display, keep embedded controls on the fallback path, and
avoid returning short bare raw hex fragments as primary labels.

## Local Verification

```sh
make sentry-api-cf-test
bash scripts/test/dex-pair-label-audit-test.sh
git diff --check
make docs-check
make verify-rules
```

Results:

- Worker/panel tests: `178` passed.
- `dex-pair-label-audit-test`: passed, including a synthetic `/v1/dex/volume` raw-fragment failure
  for `ADA/50414c4d0a`.
- `docs-check`: passed with the existing ADR-numbering warnings.
- `verify-rules`: passed.

## Deploy

Command:

```sh
make sentry-api-cf-deploy
```

Deploy metadata:

- Worker version: `0.1.0+0a34d168cb42`
- Git SHA: `0a34d168cb42d33851f41bd915e4cbb7bfdac391`
- Deployed at: `2026-06-28T08:37:16Z`
- Build ID: `sentry-api-cf-20260628083716-0a34d168cb42`
- Cloudflare Worker version ID: `519aae11-63d8-4f71-b0c3-4fb2505f4646`

Public `/v1/status` after deploy:

```json
{
  "status": "ok",
  "worker_version": "0.1.0+0a34d168cb42",
  "git_sha": "0a34d168cb42d33851f41bd915e4cbb7bfdac391",
  "deployed_at": "2026-06-28T08:37:16Z",
  "build_id": "sentry-api-cf-20260628083716-0a34d168cb42",
  "implemented_dexes": ["MINSWAP_V1", "MINSWAP_V2", "SUNDAESWAP_V3"]
}
```

## Public Evidence

Exact previously failing row:

```sh
curl -fsS --max-time 30 \
  'https://sentry-api.kalxas.com/v1/dex/volume?network=mainnet&limit=120' |
  jq -c '.[] | select((.pair // "") == "ada|b7c5cd554f3e83c8aa0900a0c9053284a5348244d23d0406c28eaf4d.50414c4d0a")'
```

Result:

```json
{"network":"mainnet","pair":"ada|b7c5cd554f3e83c8aa0900a0c9053284a5348244d23d0406c28eaf4d.50414c4d0a","ada_volume":"9130350718106","trades":"12110","pair_label":"ADA/PALM"}
```

DEX pair-label audit:

```sh
bash scripts/dex-pair-label-audit.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --limit=50 \
  --trade-pair-limit=10 \
  --trade-limit=25 \
  --timeout=30 \
  --out=/tmp/dex-pair-label-audit-mainnet-after-palm.json
```

Result:

```text
✓ DEX pair-label audit: network=mainnet pools=200 pairs=200 volume=100 trades=228 labels=2712 shortened_raw_fallbacks=6
```

Summary:

```json
{
  "status": "ok",
  "rows_checked": 728,
  "pools_rows": 200,
  "pairs_rows": 200,
  "volume_rows": 100,
  "trade_rows": 228,
  "decoded_labels": 2706,
  "shortened_raw_fallbacks": 6,
  "errors": []
}
```

Broader public checks:

```sh
bash scripts/cip26-public-evidence.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --require-dex-order-detail \
  --timeout=30

bash scripts/cnt-label-audit.sh \
  --network=mainnet \
  --api-base=https://sentry-api.kalxas.com \
  --limit=50 \
  --detail-limit=10 \
  --timeout=30 \
  --out=/tmp/cnt-label-audit-mainnet-after-palm.json
```

Results:

- Public CNT evidence: `rows=100`, `cip26_rows=80`.
- Public DEX coverage: `MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`.
- Public DEX order-detail evidence: `rows=3`.
- Public HOSKY evidence: `label=HOSKY`, `ticker=HOSKY`, `supply=1000000000000001`,
  `holders=153340`.
- CNT label audit: `tokens=100`, `detail_rows=10`, `registry_rows=89`, `labels=110`,
  `shortened_raw_fallbacks=0`.

Current coverage still intentionally excludes WingRiders, MuesliSwap, GeniusYield, Splash/Spectrum,
and VyFinance until those protocol-specific decoder/backfill/load/public-evidence gates are complete.
