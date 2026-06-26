---
type: Research
title: "GeniusYield - decoder research checklist"
---

# GeniusYield - decoder research checklist

Reference for the open GeniusYield decoder cycle in
[bean-cnt-dex-analytics.md](../../plan/bean-cnt-dex-analytics.md). GeniusYield is primarily a
partial-order / order-book protocol, not a Minswap-style pool protocol.

## Primary sources to pin

- Constants and mainnet refs/config addresses:
  <https://github.com/geniusyield/dex-contracts-api/blob/main/geniusyield-dex-api/src/GeniusYield/Api/Dex/Constants.hs>
- V1 partial-order datum/redeemer types:
  <https://github.com/geniusyield/dex-contracts-api/blob/main/geniusyield-onchain/src/GeniusYield/OnChain/DEX/PartialOrder/Types.hs>
- V2 Aiken contract manifest:
  <https://github.com/geniusyield/dex-contracts-api/blob/main/dex-v2-contracts/plutus.json>
- V2 order datum/configuration types:
  <https://github.com/geniusyield/dex-contracts-api/blob/main/dex-v2-contracts/lib/geniusyield/dex_v2/types/order.ak>

Observed source identifiers to verify against live UTxOs:

- Mainnet config addresses:
  `addr1w9zr09hgj7z6vz3d7wnxw0u4x30arsp5k8avlcm84utptls8uqd0z`
  and `addr1wxcqkdhe7qcfkqcnhlvepe7zmevdtsttv8vdfqlxrztaq2gge58rd`.
- Ref NFT policy: `fae686ea8f21d567841d703dea4d4221c2af071a6f2b433ff07c0af2`.
- V2 order hashes from `plutus.json`: mint
  `757fbf9389a9d65b5a6d5174614080afa6007e43614bf990fc2404b2`, spend
  `b3d5336486b95c0111e21acb79b03363f33313c03b0cf82b9d0a71f4`, stake cancel
  `bdbd054ac6fdc478fdaa42952214752183dd99defed59be2c29cc4cf`, stake fill
  `4cdd598594717af96c8629a43f87538b664a9997bd078e45b64a3bf8`.

## Datum and model notes

V1 partial orders include offered/asked assets, price, order NFT name, partial-fill state,
maker/taker fees, contained fee, and payment information. V2 adds fixed/oracle price variants and
configuration datums.

This does not fit the current pool-state-first analytics model:

- No pool reserve series for order-book trades.
- Trade reconstruction needs consumed orders, redeemers, payouts, fees, and config/reference inputs.
- Pending-order display must decode intent, not just match an address.

## Golden vectors needed

- Live V1, V1.1, and V2 order UTxOs with value, inline datum, order NFT, and config/reference input.
- Partial fill, complete fill, cancel, multi-order fill, fee payout, and oracle-priced order txs.
- Malformed datum, wrong order NFT, missing config/reference, and unsupported price variant negatives.
- External oracle row from GeniusYield API/app or a reproducible on-chain capture.

## Code seams

- Do not implement as a simple `DexDef.decodePool`.
- Extend `PendingOrderDetector` from raw address hit to decoded order intent.
- Extend `DexTradeTracker`/`DexCntEnricher` to decode order-book executions from tx context.
- Decide whether `dex_swap` can represent order-book trades or whether a new ClickHouse/API row shape
  is needed before public registration.
