---
type: Report
title: "VyFinance provisional fixture seed"
---

# VyFinance provisional fixture seed

## Summary

Keep VyFinance public registration blocked.

This pass pins one local-only ADA/VYFI pool/order seed from the mutable official VyFinance API plus
independent Koios ledger evidence. The fixture is useful for future decoder research, but it is not
deployed-contract authority because the official sources still do not publish validator hashes, a
static deployed script manifest, or reproducible source/build artifacts.

## Sources

- Official API: <https://api-v3.vyfi.io/lp>
- Official static app version: <https://app-vyfi-static.s3.amazonaws.com/version.json>
- Koios `address_utxos`: <https://api.koios.rest/api/v1/address_utxos>
- Koios `datum_info`: <https://api.koios.rest/api/v1/datum_info>
- Koios `tx_info`: <https://api.koios.rest/api/v1/tx_info>

The static app version remained `1.0.159`; its published `dateUpdated` value is
`2025-11-07T50:40:24.220Z`, including the invalid hour already noted in the source recheck.

## Seed

- Pair: `ADA/VYFI`
- Units pair: `lovelace/804f5544c1962a40546827cab750a88404dc7108c0f588b72964754f56594649`
- Pool address:
  `addr1z9es6px68rlmwatqwg6qxwqf3szyz0n4lm0m2e5j38nu0062a6yhtrq8a4cxg2trrtzddev7v974nafzmx4xaegv2ngqky7khv`
- Pool credential: `730d04da38ffb7756072340338098c04413e75fedfb5669289e7c7bf`
- Order address: `addr1wy6z9sfat2t7drl8yhfaws9hl9ktx90rk3xs8g479zrrh6cqv5m2x`
- Order credential: `3422c13d5a97e68fe725d3d740b7f96cb315e3b44d03a2be28863beb`

Pool output:

- Ref: `2c823c53163dfe939932943790afcef59c10231b526e7e7c410dccbd50b0a368#0`
- Block: `13608832`, slot `191089904`
- Datum hash: `7586d7df401f59b3ba8365c0f8aaa868503b4292e6e7bbd8741e0d633928a9ce`
- Datum bytes: `d8799f1a0d3ebdae1a16d57c211b000001635c501dfbff`
- Value: `249969412002` lovelace, `10124011849225` VYFI, one main NFT under policy
  `c285d6d7e61163b7f7a918f28e450e37d55dc684450d87b96750d8db`

Order output:

- Ref: `edbb40be7c60bf2049dc35fae0b7dceb21cc72312ca61466b3909500f8844239#0`
- Block: `12840386`, slot `175460165`
- Datum hash: `e78d9d6fc37f4594d4f1f07dd3e18d28cdb37dfa567918408ffe3cd25dc779bd`
- Datum bytes:
  `d8799f583901f7b9bc2bb569075ed646065d48ee427cdda3b228134c62cbd513bdb370fb456adc0030e384e0d926e4260e81bff8f736248cc659b4bd9034d87d9f1a0007581effff`
- Value: `3900000` lovelace, `5000000` VYFI

## Local artifacts

- `bean-index/src/test/resources/dex/vyfinance/provisional/pool-ada-vyfi.properties`
- `bean-index/src/test/resources/dex/vyfinance/provisional/order-ada-vyfi.properties`
- `VyFinanceFixtureSeedTest`

The test verifies address credentials, datum hashes, Plutus top-level datum shapes, API/ledger
provenance fields, pool/order value assets, explicit non-authoritative flags, and
`DexRegistry.mainnet()` absence.

Focused verification:

```sh
nix develop --accept-flake-config -c gradle :bean-index:test --tests \
  com.zw3rk.bean.index.dex.VyFinanceFixtureSeedTest --rerun-tasks
```
