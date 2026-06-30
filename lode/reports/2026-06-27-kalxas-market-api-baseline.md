---
type: Report
title: "Kalxas market API public baseline - 2026-06-27"
---

# Kalxas market API public baseline - 2026-06-27

**Purpose:** Public-route evidence for the TapTools-plus comparison and roadmap:
[taptools-plus-kalxas-comparison.md](../research/dex/taptools-plus-kalxas-comparison.md) and
[kalxas-taptools-plus-roadmap.md](../plan/kalxas-taptools-plus-roadmap.md).

**Network:** `mainnet`

**API base:** `https://sentry-api.kalxas.com`

**Date checked:** 2026-06-27

**Current-state note:** This is a historical baseline. It predates the later SundaeSwap V3
backfill/load/deploy, after which current public rows include `MINSWAP_V1`, `MINSWAP_V2`, and
`SUNDAESWAP_V3`.

## Public route checks

Commands:

```bash
base=https://sentry-api.kalxas.com
curl -fsSL "$base/v1/dex/coverage?network=mainnet" | jq -c '{network,implemented_dexes,next_decoders}'
curl -fsSL "$base/v1/dex/pools?network=mainnet" | jq 'length'
curl -fsSL "$base/v1/dex/volume?network=mainnet" | jq 'length'
curl -fsSL "$base/v1/cnt/tokens?network=mainnet" | jq 'length'
pair="$(curl -fsSL "$base/v1/dex/volume?network=mainnet" | jq -r '.[0].pair')"
curl -fsSL --get "$base/v1/dex/trades" \
  --data-urlencode network=mainnet \
  --data-urlencode "pair=$pair" \
  --data-urlencode limit=3 | jq 'length'
curl -fsSL --get "$base/v1/dex/ohlc" \
  --data-urlencode network=mainnet \
  --data-urlencode "pair=$pair" \
  --data-urlencode interval=3600 | jq 'length'
curl -fsSL "$base/v1/mempool?network=mainnet" | jq 'length'
```

Observed summary:

| Route | Observation |
|---|---|
| `/v1/dex/coverage?network=mainnet` | `implemented_dexes=["MINSWAP_V1","MINSWAP_V2"]`; `next_decoders=["SUNDAESWAP_V3","WINGRIDERS","MUESLISWAP","GENIUSYIELD","SPLASH_SPECTRUM","VYFINANCE"]`. |
| `/v1/dex/pools?network=mainnet` | 200 rows. |
| `/v1/dex/volume?network=mainnet` | 100 rows. |
| `/v1/cnt/tokens?network=mainnet` | 100 rows. |
| `/v1/dex/trades?network=mainnet&pair=<top-pair>&limit=3` | 3 rows for the selected top pair. |
| `/v1/dex/ohlc?network=mainnet&pair=<top-pair>&interval=3600` | 27,045 rows for the selected top pair. |
| `/v1/mempool?network=mainnet` | 0 rows during this check. |

Selected top pair from `/v1/dex/volume`:

```json
{
  "network": "mainnet",
  "pair": "279c909f348e533da5808898f87f9a14bb2c3dfbbacccd631d927a3f.534e454b|ada",
  "ada_volume": "1312737364129420",
  "trades": "407290",
  "pair_label": "SNEK/ADA"
}
```

Selected top CNT row from `/v1/cnt/tokens`:

```json
{
  "network": "mainnet",
  "policy_id": "a0028f350aaabe0545fdcb56b039bfb08e4bb4d8c4d7c3c7d481c235",
  "asset_name": "484f534b59",
  "fingerprint": "asset17q7r59zlc3dgw0venc80pdv566q6yguw03f0d9",
  "supply": "1000000000000001",
  "holder_count": "153340",
  "first_mint_slot": "44584222",
  "ticker": "HOSKY",
  "decimals": 0,
  "name": "HOSKY Token",
  "asset_name_label": "HOSKY",
  "label": "HOSKY"
}
```

## Public evidence script

Command:

```bash
scripts/cip26-public-evidence.sh --network=mainnet --timeout=30
```

Observed output:

```text
public CNT evidence: network=mainnet rows=100 cip26_rows=80
public DEX coverage: implemented_dexes=MINSWAP_V1,MINSWAP_V2
public mainnet HOSKY evidence: label=HOSKY ticker=HOSKY supply=1000000000000001 holders=153340
public mainnet DEX pools evidence: pair_label=PAW/CHICOIN
public mainnet DEX pairs evidence: checked 200 aggregate row(s) for raw-label leaks
```

## Health routes

Commands:

```bash
curl -fsSL "$base/v1/health" | jq -c .
curl -fsSL "$base/v1/networks" | jq -c .
```

Observed output:

```json
{"status":"ok"}
```

```json
[
  {"network":"mainnet","events":"2215369","sensors":"12","latest":"2026-06-27 06:47:19.477438976"},
  {"network":"preprod","events":"2003205","sensors":"12","latest":"2026-06-27 06:47:20.892094976"},
  {"network":"preview","events":"1370738","sensors":"12","latest":"2026-06-27 06:47:19.008504832"}
]
```

## Notes and gaps

- `/v1/dex/trades` is pair-scoped. A baseline or evidence script should derive a valid `pair` from
  `/v1/dex/volume`, `/v1/dex/pairs`, or `/v1/dex/pools` before querying trades.
- The public health route currently does not expose a Worker version or deployment revision. Add a
  public version/status field in the API-product milestone before requiring Worker-version evidence
  for every public route bundle.
- This baseline proved public Minswap/CNT coverage only at the time. It predates later public
  SundaeSwap V3 rows and still does not prove wallet, NFT, lending, global trade stream, or PnL
  coverage.
