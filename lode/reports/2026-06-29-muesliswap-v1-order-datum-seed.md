---
type: Report
title: "MuesliSwap V1 open-order datum seed"
---

# MuesliSwap V1 open-order datum seed

Date: 2026-06-29

## Result

Koios now resolves datum bytes for one live MuesliSwap legacy V1 open order at the source-pinned V1
order validator. The fixture is pinned at:

```text
bean-index/src/test/resources/dex/muesliswap/orderbook/order-v1-cardogeo-2adf.properties
```

UTxO:

```text
2adf8b97ddaedc27dba02a82d9b8d843080143473aa21d9a68fac8646dae025b#0
```

Koios endpoints:

```text
https://api.koios.rest/api/v1/credential_utxos
https://api.koios.rest/api/v1/datum_info
```

The resolved datum hash is:

```text
abdb751747d745c9672ed1a520e3c1511dd678573be1f64a588b86953f2b17bb
```

The datum matches the source-documented legacy order shape:

```text
OrderDatum = Constr(0, [Order])
Order = Constr(0, [creator, buyPolicy, buyTokenName, buyAmount])
```

For this row, the requested asset is token name `Cardogeo` under policy
`d030b626219d81673bd32932d2245e0c71ae5193281f971022b23a78`, amount `10000`.

## Caveat

This is only an open-order datum seed. It does not provide a matched fill, cancel, redeemer, payout,
or external app/API execution comparison row. MuesliSwap order-book public coverage remains blocked
until those execution vectors and the production backfill/load evidence exist.
