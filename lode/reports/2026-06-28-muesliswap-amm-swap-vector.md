---
type: Report
title: "MuesliSwap AMM old/new pool vectors"
---

# MuesliSwap AMM old/new pool vectors

Date: 2026-06-28
Scope: add two durable MuesliSwap AMM pool-state update vectors before any public registration. This
does not claim public MuesliSwap coverage; non-swap batch-order spends, order-book fills, backfill,
and external oracle comparison remain open.

## Source

The vector was captured from Koios mainnet using the official MuesliSwap AMM pool address and
identifiers pinned in [muesliswap.md](../research/dex/muesliswap.md):

- pool address:
  `addr1z9cy2gmar6cpn8yymll93lnd7lw96f27kn2p3eq5d4tjr7rshnr04ple6jjfc0cvcmcpcxmsh576v7j2mjk8tw890vespzvgwd`
- pool NFT policy: `909133088303c49f3a30f1cc8ed553a73857a29779f6c6561cd8093f`
- factory token: `de9b756719341e79785aa13c164e7fe68c189ed04d61c9876b2fe53f.4d7565736c69537761705f414d4d`

Command shapes:

```sh
curl -fsS -X POST 'https://api.koios.rest/api/v1/address_info' \
  -H 'content-type: application/json' \
  -d '{"_addresses":["<pool-address>"]}'

curl -fsS -X POST 'https://api.koios.rest/api/v1/tx_utxos' \
  -H 'content-type: application/json' \
  -d '{"_tx_hashes":["6cba5eb7f7c9e31345b613d7175a8e621bb24465e027c1813d9a8dbe39cedaa2",
                     "2812c28542106117217617f5eee63e83cc8ff8239929b332e383d4a9d07bb467"]}'

curl -fsS -X POST 'https://api.koios.rest/api/v1/utxo_info' \
  -H 'content-type: application/json' \
  -d '{"_utxo_refs":["227c332d9235ea73f95c9649dc4efabe37dfb5cc56324f417345074381b095f9#2",
                     "6cba5eb7f7c9e31345b613d7175a8e621bb24465e027c1813d9a8dbe39cedaa2#2",
                     "f569fb1358ccafe324686cff12f982b56bbc35fe7be9087aa4e3d49f59e0bcf6#4",
                     "2812c28542106117217617f5eee63e83cc8ff8239929b332e383d4a9d07bb467#3"],
       "_extended":true}'

curl -fsS -X POST 'https://api.koios.rest/api/v1/datum_info' \
  -H 'content-type: application/json' \
  -d '{"_datum_hashes":["0963890ce6dbfe95ce46bfff69040806fc2ac61dda65b8d4ee5ee09d2b498b65",
                       "a206b51f5e578c9f7e4e121211e3d366b2e08c0ef06d87f1396cec15bb0748c9"]}'

curl -fsS -X POST 'https://api.koios.rest/api/v1/tx_info' \
  -H 'content-type: application/json' \
  -d '{"_tx_hashes":["227c332d9235ea73f95c9649dc4efabe37dfb5cc56324f417345074381b095f9",
                     "6cba5eb7f7c9e31345b613d7175a8e621bb24465e027c1813d9a8dbe39cedaa2",
                     "f569fb1358ccafe324686cff12f982b56bbc35fe7be9087aa4e3d49f59e0bcf6",
                     "2812c28542106117217617f5eee63e83cc8ff8239929b332e383d4a9d07bb467"]}'
```

## Vector A - DirectSwap over existing fixture pool

The transaction `6cba5eb7f7c9e31345b613d7175a8e621bb24465e027c1813d9a8dbe39cedaa2`
consumes:

- before pool ref: `227c332d9235ea73f95c9649dc4efabe37dfb5cc56324f417345074381b095f9#2`
- block: `7841693`
- slot: `73345590`
- lovelace reserve: `3,548,746`
- `MuesliSwapTestPool` reserve: `688,441`
- datum hash: `0963890ce6dbfe95ce46bfff69040806fc2ac61dda65b8d4ee5ee09d2b498b65`

It recreates the already-pinned seed:

- after pool ref: `6cba5eb7f7c9e31345b613d7175a8e621bb24465e027c1813d9a8dbe39cedaa2#2`
- block: `7845202`
- slot: `73416789`
- lovelace reserve: `3,566,868`
- `MuesliSwapTestPool` reserve: `684,954`
- same datum hash and datum bytes.

`tx_info` reports the pool script credential
`7045237d1eb0199c84dffe58fe6df7dc5d255eb4d418e4146d5721f8` with redeemer constructor `1` and
field integer `3`. The pinned source maps constructor `1` to `DirectSwap`.

Expected reserve delta:

- ADA side: `+18,122`
- `MuesliSwapTestPool` side: `-3,487`

## Vector B - worldmobiletoken reserve delta

The transaction `2812c28542106117217617f5eee63e83cc8ff8239929b332e383d4a9d07bb467` consumes:

- before pool ref: `f569fb1358ccafe324686cff12f982b56bbc35fe7be9087aa4e3d49f59e0bcf6#4`
- block: `13597478`
- slot: `190861295`
- lovelace reserve: `22,602,843,783`
- `worldmobiletoken` reserve:
  `124,859,619,717`
- datum hash: `a206b51f5e578c9f7e4e121211e3d366b2e08c0ef06d87f1396cec15bb0748c9`

It recreates:

- after pool ref: `2812c28542106117217617f5eee63e83cc8ff8239929b332e383d4a9d07bb467#3`
- block: `13602652`
- slot: `190966010`
- lovelace reserve: `23,219,981,114`
- `worldmobiletoken` reserve:
  `121,550,810,315`
- same datum hash and datum bytes.

Pool identity:

- pool NFT:
  `909133088303c49f3a30f1cc8ed553a73857a29779f6c6561cd8093f.f6602f7b01ba8ca752f4859092d403d753ea425061eb78bc13bb9d328e221608`
- traded asset:
  `1d7f33bd23d85e1a25d87d86fac4f199c3197a2f7afeb662a0f34e1e.776f726c646d6f62696c65746f6b656e`
- factory token:
  `de9b756719341e79785aa13c164e7fe68c189ed04d61c9876b2fe53f.4d7565736c69537761705f414d4d`

Expected reserve delta:

- ADA side: `+617,137,331`
- `worldmobiletoken` side: `-3,308,809,402`

`Swaps.fromDelta` therefore classifies the pool update as ADA in and `worldmobiletoken` out.

## Repository artifacts

- `bean-index/src/test/resources/dex/muesliswap/amm/pool-worldmobile-before-2812.properties`
- `bean-index/src/test/resources/dex/muesliswap/amm/pool-worldmobile-after-2812.properties`
- `bean-index/src/test/resources/dex/muesliswap/amm/swap-worldmobile-2812.properties`
- `bean-index/src/test/resources/dex/muesliswap/amm/pool-muesliswaptestpool-before-6cba.properties`
- `bean-index/src/test/resources/dex/muesliswap/amm/swap-muesliswaptestpool-6cba.properties`

Local verification:

```sh
nix develop --accept-flake-config -c gradle :bean-index:test \
  --tests com.zw3rk.bean.index.dex.MuesliSwapFixtureSeedTest \
  --tests com.zw3rk.bean.index.dex.MuesliSwapAmmPoolDecoderTest --rerun-tasks
```
