---
type: Report
title: "MuesliSwap AMM old/new pool vectors"
---

# MuesliSwap AMM old/new pool vectors

Date: 2026-06-28
Scope: add durable MuesliSwap AMM pool-state update vectors before any public registration. This
does not claim public MuesliSwap coverage; remaining non-swap batch-order variants, order-book fills,
backfill, and external oracle comparison remain open.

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
                     "2812c28542106117217617f5eee63e83cc8ff8239929b332e383d4a9d07bb467",
                     "1750fa665aca20b66e7b4ed8a346be6c7c082ff01f0f3308c6bb446c597db6da",
                     "71695aaaf12ac48039fe58400e0933efcb7ea30a3217a4a550aeb0680f7522e1"]}'

curl -fsS -X POST 'https://api.koios.rest/api/v1/utxo_info' \
  -H 'content-type: application/json' \
  -d '{"_utxo_refs":["227c332d9235ea73f95c9649dc4efabe37dfb5cc56324f417345074381b095f9#2",
                     "6cba5eb7f7c9e31345b613d7175a8e621bb24465e027c1813d9a8dbe39cedaa2#2",
                     "f569fb1358ccafe324686cff12f982b56bbc35fe7be9087aa4e3d49f59e0bcf6#4",
                     "2812c28542106117217617f5eee63e83cc8ff8239929b332e383d4a9d07bb467#3",
                     "a5ae92ce9b479d4e377cf9f3753b5f5ccf4fdf9ff6b931c594b5843d116c3054#1",
                     "1750fa665aca20b66e7b4ed8a346be6c7c082ff01f0f3308c6bb446c597db6da#1",
                     "c4ba583a286ad7ca9f212ea6f7b87bdcb83298f8f76f1eb23ff132c02a26bb3b#0",
                     "e4f42184a1b6572e1e73c5ab47d2f4d673080b92a14621f299725d046b1f183a#3",
                     "71695aaaf12ac48039fe58400e0933efcb7ea30a3217a4a550aeb0680f7522e1#1",
                     "fae7c02ec6eeaf41e40be583953452a6834bcbfa4821f45ec21f688b36347c60#0"],
       "_extended":true}'

curl -fsS -X POST 'https://api.koios.rest/api/v1/datum_info' \
  -H 'content-type: application/json' \
  -d '{"_datum_hashes":["0963890ce6dbfe95ce46bfff69040806fc2ac61dda65b8d4ee5ee09d2b498b65",
                       "a206b51f5e578c9f7e4e121211e3d366b2e08c0ef06d87f1396cec15bb0748c9",
                       "18a6500746620f047c71b1fcf01c571157fd8ea3118d46838c9accbab2027371",
                       "d4cf9ca0a1a52b37314f492f9a956cc6512bbcf78a9bf71cc4719482d5759200",
                       "c1c6d66ef7abd7dc35ca5593601cbaef247e9c19a33828f7663867877bda11c2",
                       "406e031fd7759089d7564178c4792f5d9567fb65ff7139eca52227de9721b708",
                       "33d2509041d3ec9ca18c20134382b3db1a8f5fdbd4f66cca329107ff6c694cd3"]}'

curl -fsS -X POST 'https://api.koios.rest/api/v1/tx_info' \
  -H 'content-type: application/json' \
  -d '{"_tx_hashes":["227c332d9235ea73f95c9649dc4efabe37dfb5cc56324f417345074381b095f9",
                     "6cba5eb7f7c9e31345b613d7175a8e621bb24465e027c1813d9a8dbe39cedaa2",
                     "f569fb1358ccafe324686cff12f982b56bbc35fe7be9087aa4e3d49f59e0bcf6",
                     "2812c28542106117217617f5eee63e83cc8ff8239929b332e383d4a9d07bb467",
                     "a5ae92ce9b479d4e377cf9f3753b5f5ccf4fdf9ff6b931c594b5843d116c3054",
                     "c4ba583a286ad7ca9f212ea6f7b87bdcb83298f8f76f1eb23ff132c02a26bb3b",
                     "1750fa665aca20b66e7b4ed8a346be6c7c082ff01f0f3308c6bb446c597db6da",
                     "e4f42184a1b6572e1e73c5ab47d2f4d673080b92a14621f299725d046b1f183a",
                     "fae7c02ec6eeaf41e40be583953452a6834bcbfa4821f45ec21f688b36347c60",
                     "71695aaaf12ac48039fe58400e0933efcb7ea30a3217a4a550aeb0680f7522e1"]}'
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

## Vector C - worldmobiletoken Withdraw batch order

The transaction `1750fa665aca20b66e7b4ed8a346be6c7c082ff01f0f3308c6bb446c597db6da` consumes a
batch-order UTxO and a pool UTxO:

- batch-order ref:
  `c4ba583a286ad7ca9f212ea6f7b87bdcb83298f8f76f1eb23ff132c02a26bb3b#0`
- batch-order datum hash:
  `d4cf9ca0a1a52b37314f492f9a956cc6512bbcf78a9bf71cc4719482d5759200`
- batch-order top constructor/field count: `0` / `8`
- `odStep` constructor: `1`, which the pinned source maps to `Withdraw`
- consumed LP:
  `af3d70acf4bd5b3abb319a7d75c89fb3e56eafcdd46b2e9b57a2557f.f6602f7b01ba8ca752f4859092d403d753ea425061eb78bc13bb9d328e221608`
  quantity `488,850,848`

Before pool:

- ref: `a5ae92ce9b479d4e377cf9f3753b5f5ccf4fdf9ff6b931c594b5843d116c3054#1`
- block: `13381037`
- slot: `186451716`
- lovelace reserve: `26,840,089,421`
- `worldmobiletoken` reserve: `107,208,231,315`
- datum total liquidity: `49,416,853,073`

After pool:

- ref: `1750fa665aca20b66e7b4ed8a346be6c7c082ff01f0f3308c6bb446c597db6da#1`
- block: `13381118`
- slot: `186452958`
- lovelace reserve: `26,574,576,754`
- `worldmobiletoken` reserve: `106,147,685,539`
- datum total liquidity: `48,928,002,225`

Expected deltas:

- ADA side: `-265,512,667`
- `worldmobiletoken` side: `-1,060,545,776`
- datum total liquidity: `-488,850,848`, matching the consumed LP quantity.

Both reserves decrease, so this is a liquidity withdrawal, not a reserve-delta swap. The local
regression asserts `Swaps.fromDelta` returns empty and that `DexTradeTracker`/`DexCntEnricher` do not
emit a swap row for the pool update.

## Vector D - SUNDAE Deposit batch order

The transaction `71695aaaf12ac48039fe58400e0933efcb7ea30a3217a4a550aeb0680f7522e1` consumes a
batch-order UTxO and a pool UTxO:

- batch-order ref:
  `fae7c02ec6eeaf41e40be583953452a6834bcbfa4821f45ec21f688b36347c60#0`
- batch-order datum hash:
  `33d2509041d3ec9ca18c20134382b3db1a8f5fdbd4f66cca329107ff6c694cd3`
- batch-order top constructor/field count: `0` / `8`
- `odStep` constructor: `0`, which the pinned source maps to `Deposit`
- deposited asset:
  `9a9693a9a37912a5097918f97918d15240c92ab729a0b7c4aa144d77.53554e444145`
  quantity `10,000,000,324`
- expected minimum LP field: `600,324,258`

Before pool:

- ref: `e4f42184a1b6572e1e73c5ab47d2f4d673080b92a14621f299725d046b1f183a#3`
- block: `13049223`
- slot: `179718988`
- lovelace reserve: `211,723,707`
- `SUNDAE` reserve: `49,002,769,174`
- datum total liquidity: `3,032,737,154`

After pool:

- ref: `71695aaaf12ac48039fe58400e0933efcb7ea30a3217a4a550aeb0680f7522e1#1`
- block: `13191752`
- slot: `182614128`
- lovelace reserve: `254,930,186`
- `SUNDAE` reserve: `59,002,769,498`
- datum total liquidity: `3,651,628,147`

Expected deltas:

- ADA side: `+43,206,479`
- `SUNDAE` side: `+10,000,000,324`
- datum total liquidity: `+618,890,993`

Both reserves increase, so this is a liquidity deposit, not a reserve-delta swap. The local regression
asserts `Swaps.fromDelta` returns empty and that `DexTradeTracker`/`DexCntEnricher` do not emit a
swap row for the pool update.

## Repository artifacts

- `bean-index/src/test/resources/dex/muesliswap/amm/pool-worldmobile-before-2812.properties`
- `bean-index/src/test/resources/dex/muesliswap/amm/pool-worldmobile-after-2812.properties`
- `bean-index/src/test/resources/dex/muesliswap/amm/swap-worldmobile-2812.properties`
- `bean-index/src/test/resources/dex/muesliswap/amm/pool-worldmobile-withdraw-before-1750.properties`
- `bean-index/src/test/resources/dex/muesliswap/amm/pool-worldmobile-withdraw-after-1750.properties`
- `bean-index/src/test/resources/dex/muesliswap/amm/batch-order-withdraw-worldmobile-c4ba.properties`
- `bean-index/src/test/resources/dex/muesliswap/amm/withdraw-worldmobile-1750.properties`
- `bean-index/src/test/resources/dex/muesliswap/amm/pool-sundae-deposit-before-7169.properties`
- `bean-index/src/test/resources/dex/muesliswap/amm/pool-sundae-deposit-after-7169.properties`
- `bean-index/src/test/resources/dex/muesliswap/amm/batch-order-deposit-sundae-fae7.properties`
- `bean-index/src/test/resources/dex/muesliswap/amm/deposit-sundae-7169.properties`
- `bean-index/src/test/resources/dex/muesliswap/amm/pool-muesliswaptestpool-before-6cba.properties`
- `bean-index/src/test/resources/dex/muesliswap/amm/swap-muesliswaptestpool-6cba.properties`

Local verification:

```sh
nix develop --accept-flake-config -c gradle :bean-index:test \
  --tests com.zw3rk.bean.index.dex.MuesliSwapFixtureSeedTest \
  --tests com.zw3rk.bean.index.dex.MuesliSwapAmmPoolDecoderTest --rerun-tasks
```
