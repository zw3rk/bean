---
type: Report
title: "Public DEX/CNT route recheck - 2026-06-29"
---

# Public DEX/CNT route recheck - 2026-06-29

Scope: public-route recheck that requires no Box A, Box B, Cloudflare, or mainnet-index operator
access. This confirms the current accepted public row set and label/CIP-26 health, but does not close
any recurring reload/deploy gate or any future-protocol public coverage gate.

Artifact directory:
`lode/reports/public-dex-cnt-recheck-20260629T000000Z/`

## Commands

```bash
curl -fsS --max-time 30 'https://sentry-api.kalxas.com/v1/status' \
  -o lode/reports/public-dex-cnt-recheck-20260629T000000Z/status.json
curl -fsS --max-time 30 'https://sentry-api.kalxas.com/v1/dex/coverage?network=mainnet' \
  -o lode/reports/public-dex-cnt-recheck-20260629T000000Z/dex-coverage.json
bash scripts/dex-pair-label-audit.sh --network=mainnet --limit=200 \
  --trade-pair-limit=20 --trade-limit=100 \
  --out=lode/reports/public-dex-cnt-recheck-20260629T000000Z/dex-pair-label-audit.json \
  2>&1 | tee lode/reports/public-dex-cnt-recheck-20260629T000000Z/dex-pair-label-audit.txt
bash scripts/cnt-label-audit.sh --network=mainnet --limit=100 --detail-limit=25 \
  --out=lode/reports/public-dex-cnt-recheck-20260629T000000Z/cnt-label-audit.json \
  2>&1 | tee lode/reports/public-dex-cnt-recheck-20260629T000000Z/cnt-label-audit.txt
bash scripts/cip26-public-evidence.sh --network=mainnet --require-dex-order-detail \
  2>&1 | tee lode/reports/public-dex-cnt-recheck-20260629T000000Z/cip26-public-evidence.txt
```

## Observed State

- `/v1/status`: Worker `0.1.0+1dc03aa60ec8`, git
  `1dc03aa60ec8b89395fd15cdb96cd5a466dd1019`, deployed at `2026-06-29T01:01:09Z`.
- `/v1/status` and `/v1/dex/coverage?network=mainnet` agree:
  `implemented_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2` and
  `public_row_dexes=MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3`.
- `cip26-public-evidence.sh --require-dex-order-detail` passed:
  `rows=100`, `cip26_rows=80`, DEX order-detail rows `3`, HOSKY label/ticker preserved, and
  PAW/CHICOIN still decoded on public DEX pools.
- `dex-pair-label-audit.sh` passed:
  `pools=200`, `pairs=200`, `volume=100`, `orderbook_fills=0`, `trades=1715`,
  `labels=8660`, `shortened_raw_fallbacks=6`.
- `cnt-label-audit.sh` passed:
  `tokens=100`, `detail_rows=25`, `registry_rows=102`, `labels=125`,
  `shortened_raw_fallbacks=0`.

## Interpretation

This recheck confirms the current public route facts used in the open todo ledger:

- Public DEX rows are still accepted only for `MINSWAP_V1`, `MINSWAP_V2`, and `SUNDAESWAP_V3`.
- `WINGRIDERS_V2` remains implemented-only until its production backfill/load and
  `--require-dex=WINGRIDERS_V2` public evidence pass.
- CNT/CIP-26 metadata and DEX pair-label evidence are healthy for the current public load, but remain
  recurring gates for future CNT refreshes and future DEX protocol loads.
- Deterministic mainnet mempool capture, live pending/filled proof, Minswap V2 production pending-intent
  evidence, Muesli/GeniusYield/Splash/Spectrum/VyFinance public coverage, and final linear landing all
  remain open.
