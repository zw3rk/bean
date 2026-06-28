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

Pinned source revision (verified 2026-06-27): `geniusyield/dex-contracts-api` `main`
`421b673bab0d0b3970aa1f30d475384416b87b74`.

- `geniusyield-dex-api/src/GeniusYield/Api/Dex/Constants.hs` blob
  `09f6e3b98510615a92faa56845e3dcaaf9c8348a`
- `geniusyield-onchain/src/GeniusYield/OnChain/DEX/PartialOrder/Types.hs` blob
  `ec68c85ea4f917adac22ad96b968039a0d3d3af9`
- `dex-v2-contracts/plutus.json` blob
  `51d236189d9f66f3d0f7ca09a2b944cd47ff8122`
- `dex-v2-contracts/lib/geniusyield/dex_v2/types/order.ak` blob
  `800445380528529c7ae6c75b1687d11995b57451`

Identifiers and live confirmations:

- Mainnet config addresses:
  `addr1w9zr09hgj7z6vz3d7wnxw0u4x30arsp5k8avlcm84utptls8uqd0z`
  and `addr1wxcqkdhe7qcfkqcnhlvepe7zmevdtsttv8vdfqlxrztaq2gge58rd`.
- Ref NFT policy: `fae686ea8f21d567841d703dea4d4221c2af071a6f2b433ff07c0af2`.
- V1 mainnet validator reference input:
  `062f97b0e64130bc18b4a227299a62d6d59a4ea852a4c90db3de2204a2cd19ea#2`;
  V1 mint reference input: the same transaction at `#1`; V1 ref NFT:
  `fae686ea8f21d567841d703dea4d4221c2af071a6f2b433ff07c0af2.4aff78908ef2dce98bfe435fb3fd2529747b1c4564dff5adebedf4e46d0fc63d`.
- V1.1 mainnet validator reference input:
  `c8adf3262d769f5692847501791c0245068ed5b6746e7699d23152e94858ada7#2`;
  V1.1 mint reference input: the same transaction at `#1`; V1.1 ref NFT:
  `fae686ea8f21d567841d703dea4d4221c2af071a6f2b433ff07c0af2.682fd5d4b0d834a3aa219880fa193869b946ffb80dba5532abca0910c55ad5cd`.
- V2 order hashes from `plutus.json`: mint
  `757fbf9389a9d65b5a6d5174614080afa6007e43614bf990fc2404b2`, spend
  `b3d5336486b95c0111e21acb79b03363f33313c03b0cf82b9d0a71f4`, stake cancel
  `bdbd054ac6fdc478fdaa42952214752183dd99defed59be2c29cc4cf`, stake fill
  `4cdd598594717af96c8629a43f87538b664a9997bd078e45b64a3bf8`.

Live mainnet audit (2026-06-28):
[GeniusYield live reference audit](../../reports/2026-06-28-geniusyield-live-reference-audit.md).
The audit confirms the source-listed V1/V1.1 config addresses, ref NFTs, mint refs, and validator
refs are live on mainnet. Koios reports the source-listed refs as live UTxOs but does not report
reference script bytes for them, so decoder fixtures still need a second source for script bytes if
required.

Fixture seed update (2026-06-28): the live V1/V1.1 config datum bytes are now persisted under
`bean-index/src/test/resources/dex/geniusyield/config/` and verified by
`GeniusYieldFixtureSeedTest`. The test pins datum hashes, ref NFTs, signer fields, fee address,
maker/taker fee fields, minimum deposit, and the guard that config seeds alone do not register
`GENIUSYIELD` in public mainnet coverage. The four source-listed V1/V1.1 mint/validator reference
UTxOs are also persisted under `bean-index/src/test/resources/dex/geniusyield/references/` and tested
for address credential, coin, block metadata, and Koios-reported no-datum/no-reference-script shape.
The V2 `plutus.json` script hashes are persisted under
`bean-index/src/test/resources/dex/geniusyield/v2/` with their duplicate manifest titles and explicit
flags showing that mainnet V2 deployment refs, config refs, and ref NFTs are not verified by that
source-only seed.

## Datum and model notes

V1 partial orders include offered/asked assets, price, order NFT name, partial-fill state,
maker/taker fees, contained fee, and payment information. V2 adds fixed/oracle price variants and
configuration datums.

Pinned V1 type fields:

- Config datum: signatories, required signatories, NFT symbol, fee address, maker flat fee,
  maker fee ratio, taker fee, and minimum deposit.
- Order datum: owner key/address, offered asset with original/current amount, asked asset, price,
  NFT token name, validity start/end, partial-fill flag, maker/taker lovelace flat fees, contained
  fee, and contained payment.
- Redeemer actions: partial cancel, partial fill with integer amount, and complete fill.

Pinned V2 type fields:

- `OrderDatum` constructor `0`: owner, payment address, NFT name, assets `a`/`b`, price, validity
  start/end, taker lovelace flat fee, taker fee ratio, maker fee ratio, and oracle freshness seconds.
- `OrderRedeemer`: `CancelOrder` constructor `0`, `FillOrder` constructor `1`.
- `Price`: `Fixed` constructor `0`, `DeltaOracle` constructor `1`; delta-oracle price computation
  has an explicit source TODO/FIXME around negative final prices, so implementation must fail closed
  instead of assuming positivity.

This does not fit the current pool-state-first analytics model:

- No pool reserve series for order-book trades.
- Trade reconstruction needs consumed orders, redeemers, payouts, fees, and config/reference inputs.
- Pending-order display must decode intent, not just match an address.

## Golden vectors needed

- Live V1 and V1.1 config datums and source-listed mint/validator reference UTxO shapes are pinned as
  durable fixture seeds. Koios reports no reference script bytes on those refs, so script bytes still
  need a second source if decoder work requires them. V2 deployment/config refs remain unresolved.
- V2 source script hashes are pinned from `dex-v2-contracts/plutus.json`, but that manifest still
  does not provide a complete mainnet deployment record with config address, reference inputs, or ref
  NFT.
- Live V1, V1.1, and V2 order UTxOs with value, inline datum, order NFT, and config/reference input.
  Order UTxOs still need chain capture.
- Partial fill, complete fill, cancel, multi-order fill, fee payout, and oracle-priced order txs.
- Malformed datum, wrong order NFT, missing config/reference, and unsupported price variant negatives.
- External oracle row from GeniusYield API/app or a reproducible on-chain capture.

## Code seams

- Do not implement as a simple `DexDef.decodePool`.
- Extend `PendingOrderDetector` from raw address hit to decoded order intent.
- Extend `DexTradeTracker`/`DexCntEnricher` to decode order-book executions from tx context.
- Decide whether `dex_swap` can represent order-book trades or whether a new ClickHouse/API row shape
  is needed before public registration.

## Still unverified

- Live V2 mainnet deployment refs/config address/ref NFT; `plutus.json` provides script hashes and
  schema but not a complete deployment record.
- Live mainnet/preprod order UTxO reads with full datum bytes, redeemers, script bytes where needed,
  and old/new state pairs.
- Live V1/V1.1/V2 order datum and redeemer golden vectors.
- External oracle payload and signature examples for `DeltaOracle` fills.
- `ConfigurationDatum` serialized field order against a live V2 config datum.
