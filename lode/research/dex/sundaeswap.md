---
type: Research
title: "SundaeSwap V3 - on-chain identifiers and active DEX decoder gaps"
---

# SundaeSwap V3 - on-chain identifiers and active DEX decoder gaps

Reference for the bean DEX decoder backlog
([../../plan/bean-cnt-dex-analytics.md](../../plan/bean-cnt-dex-analytics.md)). This is
research-ready, not production-registered in the active `dex` pipeline:
`DexRegistry.mainnet()` currently registers only Minswap V1/V2.

Update 2026-06-27: `bean-index` now has an unregistered active
`com.zw3rk.bean.index.dex.SundaeSwapV3` pool-state decoder and
`Dex.SUNDAESWAP_V3`. The decoder is deliberately not in `DexRegistry.mainnet()` until the
directional fee model, export/runtime threading, DEX export/backfill, and public coverage work are
finished. `SundaeSwapV3TradeDecoder` also exists as an unregistered transaction-context seam: it
decodes the current pool output from a scoop transaction and emits the existing aggregate `DexTrade`
only when exactly one consumed `Swap` order datum matches pool id, direction, offer amount, and
minimum-receive amount. Focused regression tests live in
[`SundaeSwapV3PoolDecoderTest.java`](../../../bean-index/src/test/java/com/zw3rk/bean/index/dex/SundaeSwapV3PoolDecoderTest.java)
and
[`SundaeSwapV3OrderDecoderTest.java`](../../../bean-index/src/test/java/com/zw3rk/bean/index/dex/SundaeSwapV3OrderDecoderTest.java),
with scoop reconstruction coverage in
[`SundaeSwapV3TradeDecoderTest.java`](../../../bean-index/src/test/java/com/zw3rk/bean/index/dex/SundaeSwapV3TradeDecoderTest.java).
`DexDef` now also has an address-aware `decodePool` overload; `Pools.latestPerPool`
passes the output address, and Sundae V3 rejects spoofed pool values unless the payment
credential matches the pool script.

Update 2026-06-27, context threading: `DexTradeTracker`, `DexCntEnricher`, and
`CntDexExportMain` can opt into the hidden Sundae V3 transaction-context decoder with
`--experimental-sundae-v3-context-trades`. The decoder does not scan by address or policy; it walks
only the spending transaction's inputs and resolves each one with `QueryIndex.getMatch(OutputRef)`.
It accepts inline datums and hash-only datums resolved through `QueryIndex.datum(hash)`. This is an
operator/developer seam for backfill experiments, not public protocol registration.

Fee compatibility decision (2026-06-27): the current public/exported pool-state shape has one
symmetric fee (`fee_numerator`/`fee_denominator`). Until the directional fee schema is implemented,
the unregistered Sundae V3 decoder accepts only pools whose bid and ask fees are equal and rejects
directional-fee pools fail-closed. Before registration/backfill, quantify skipped asymmetric-fee
pools or complete the directional fee model.

## Confirmed identifiers

- Pool spend script: `e0302560ced2fdcbfcb2602697df970cd0d6a38f94b32703f51c312b`
- Pool mint policy: `e0302560ced2fdcbfcb2602697df970cd0d6a38f94b32703f51c312b`
- Order spend script/payment credential: `fa6a58bbe2d0ff05534431c8e2f0ef2cbdc1602a8456e4b13c8f3077`
- Pool manage script: `e0fccbbfb75923bff6dac5f23805dcf6cecfaae8aa3a6d3e474ee670`
- Settings spend/mint: `6d9d7acac59a4469ec52bb207106167c5cbfa689008ffa6ee92acc50`
- Pool stake script: `4399813dad91bb78a5eb17c26ff50852bc75d3fa7b6e9ae87232ccc1`

Pool identity should be detected from a pool NFT under the pool mint policy with the
CIP-67 label-222 prefix `000de140`. The pool id is the 28-byte suffix after that prefix,
not the full CIP-67 asset name.

## CIP-67 labels

- Label 100 reference token: `000643b0`
- Label 222 pool NFT: `000de140`
- Label 333 LP token: `0014df10`

Sundae derives the pool id as `blake2b_256(txHash || 0x23 || outputIndex)`, then drops the
first 4 bytes to get a 28-byte identifier.

## Pool datum and reserves

`PoolDatum = Constr(0, [identifier, assets, circulating_lp, bid_fees_per_10_thousand,
ask_fees_per_10_thousand, fee_manager, market_open, protocol_fees])`.

Reserves come from the pool UTxO value, not datum reserve fields. The datum `assets` pair
defines canonical asset order. `protocol_fees` is an accumulated ADA amount on the UTxO,
not a percentage. When ADA is one reserve side, ADA reserve is `coin - protocol_fees`. For
token/token pools, ADA on the UTxO is protocol/min-ADA, not a reserve.

Fees are directional: `bid_fees_per_10_thousand` and `ask_fees_per_10_thousand`. The active
`DexDef.feeOf()` model returns one `Fee`, so production support needs a directional fee
model or a deliberately documented compatibility choice before registration.

## Order datum

`OrderDatum = Constr(0, [pool_ident, owner, max_protocol_fee, destination, details,
extension])`.

`pool_ident` is Aiken `Option<Ident>` where `Some = Constr(0, [bytes])`,
`None = Constr(1, [])`, and `Ident = ByteArray`. `destination` is
`Fixed = Constr(0, [Address, Datum])` or `Self = Constr(1, [])`.

`details` constructor indexes from the contract types and blueprint:

- `0 Strategy { auth }`
- `1 Swap { offer, min_received }`
- `2 Deposit { assets }`
- `3 Withdrawal { amount }`
- `4 Donation { assets }`
- `5 Record { policy }`

`SingletonValue = (PolicyId, AssetName, Int)` encodes as a Plutus data list:
`[policy_id_bytes, asset_name_bytes, amount_int]`, not as a constructor. The active
unregistered decoder currently supports only `details = Constr(1, [offer, min_received])`
for pure `Swap` intent extraction; Deposit, Withdrawal, Donation, Record, and Strategy remain
open for full order/trade analytics.

Match order UTxOs by the payment credential `fa6a58...f3077`, not a full bech32 address,
because stake parts can vary.

## Existing local evidence

[SundaeSwapV3Adapter.java](../../../bean-index/src/main/java/com/zw3rk/bean/index/defi/SundaeSwapV3Adapter.java)
proves the pool script/policy above is live, that ADA reserve must subtract datum field 7
`protocol_fees`, and that system assets under the pool policy must be excluded from traded
reserves. It is a legacy `defi.PoolAdapter`, not an active `DexDef`: it only handles
ADA/token pools with exactly one non-system native asset, and it does not implement order
recognition, directional fees, token/token pools, or trade reconstruction.

[MainnetFixturesTest.java](../../../bean-index/src/test/java/com/zw3rk/bean/index/defi/MainnetFixturesTest.java)
contains a live ADA/ChairmanMeow fixture:

- Pool NFT name: `000de140865c2402b4b4fa28357c91ce0bd0ef409b49cb7a312be852675cf2d5`
- Token policy: `eda69ce0f80d0f2ff78892b07fe648ec5bf5375afc1ed545278cb150`
- Token name: `43686169726d616e4d656f77`
- Coin: `738123299`
- Protocol fees: `177896000`
- Expected ADA reserve: `560227299`
- Token reserve: `14597756`

The active `dex` regression now loads the same pool data from the durable fixture file
[`ada-chairman-meow.properties`](../../../bean-index/src/test/resources/dex/sundae-v3/pools/ada-chairman-meow.properties).
This is only the pool-state fixture slice; tx ref, order/scoop, non-swap, redeemer, and oracle rows
remain open golden-vector work.

The legacy `defi` fixture comment now correctly identifies `000de140` as label 222. Keep
the durable `dex` resource above as the source for future decoder work instead of adding
more embedded hex literals.

Fixture acquisition path: use Koios `utxo_info`, `datum_info`, and `tx_cbor` for exact
UTxO/datum/transaction bytes, and optionally the public coordinator block-body route for
the containing block. Cardanoscan is not a no-secret machine source for these fixtures at
the moment: its API requires credentials and explorer pages are not reliable curl inputs.

Concrete candidates now pinned in durable test resources:

- ADA/token pool UTxO `47dfc0dd87b7cd3cd5e922e14fc2ba4819269c8da3710d51d329d3d456a12dc6#0`:
  [`ada-nikegirl.properties`](../../../bean-index/src/test/resources/dex/sundae-v3/pools/ada-nikegirl.properties).
- Token/token scoop tx `ecbc105be75abe9c8bb6925943a5ff0e973bec30ccd7feaa001dc4f9e8a9606f`
  with consumed order `11cc2058b7df4c9d4f05832bddc3cd39d7a4c165f690d85bcfd7595e9b7310d8#0`:
  `night-usdm-before-ecbc.properties`, `night-usdm-after-ecbc.properties`,
  `swap-night-usdm-11cc.properties`, and `night-usdm-ecbc.properties`.
- Second token/token scoop tx `9ecfe3e7514d30d5ec17bbe3714071c59fa1fc381e9ce07dbd19487342e764f0`:
  `night-usda-before-9ecf.properties`, `night-usda-after-9ecf.properties`,
  `swap-night-usda-d442.properties`, and `night-usda-9ecf.properties`.

Remaining fixture gaps:

- Real non-swap order/pool spend fixtures: Deposit, Withdrawal, Donation, Record, Strategy, fee
  withdrawal/update, and stake-address variants.
- External decoded oracle/comparison row from a primary or approved source.

## Active decoder work remaining

- [x] Add `SUNDAESWAP_V3` to `Dex`.
- [x] Implement `SundaeSwapV3 implements DexDef` for pool-state decoding.
- Register it in `DexRegistry.mainnet()`.
- [x] Implement `poolIdOf()` by detecting policy `e030...312b` plus label-222 prefix
  `000de140`, returning the 56-hex inner id.
- [x] Override `decodePool()` to parse datum assets, preserve canonical order, subtract
  `protocol_fees`, and reject malformed or no-inline pool datums. Current tests also reject wrong
  policy, missing pool NFT, wrong CIP-67 label, extra traded assets, `protocol_fees > coin`,
  datum pool-id mismatch, and unequal bid/ask fees while the symmetric fee model remains in place.
- [x] Thread output addresses through the pool decode seam and enforce the Sundae pool payment
  credential when block folding calls the decoder.
- [x] Document the initial symmetric-fee compatibility mode: accept equal bid/ask fees; reject unequal
  bid/ask fees until the schema/model can publish them exactly.
- Extend the fee model for directional bid/ask fees before registering/backfilling any pools where
  unequal bid/ask fees are material.
- [x] Implement `isOrderAddress()` by matching payment credential `fa6a58...f3077`.
- [x] Decode pure `Swap` order datums into pool id, offered asset/amount, and minimum received
  asset/amount for the unregistered pending-order path, using official constructor indexes and
  fail-closed synthetic positive/negative fixtures.
- Decode Deposit, Withdrawal, Donation, Record, and Strategy order datums where trade/order
  analytics need them.
- [x] Add real mainnet `Swap` order datum fixtures to the pure order-intent decoder.
- [x] Add a bounded transaction-context trade decoder seam that combines old pool state, a real
  scoop transaction's new pool output, and consumed `Swap` order datums before emitting the aggregate
  reserve-delta `DexTrade`.
- [x] Thread the transaction-context seam through `DexTradeTracker`, `DexCntEnricher`, and
  `CntDexExportMain` behind `--experimental-sundae-v3-context-trades`, using per-input
  `QueryIndex.getMatch()` plus datum lookup.
- [x] Decide whether aggregate `DexTrade`/`dex_swap` rows are sufficient for public Sundae trade
  rows: they are not sufficient for exact order-level rows. Keep them as aggregate experimental rows
  only until the schema/API can publish order ref, gross input/output, payout, and fee-side details.
- Extend the schema/API for exact order-level gross input/output, payout, order ref, and fee-side
  details before public Sundae registration.
- Wire decoded order intent into the production pending-order stream after live inbound mempool
  evidence exists and Sundae registration is gated.
- Add active `dex` golden vectors and negative fixtures before production registration.

## Golden data still missing

- Directional-fee/gross-output oracle data for a real scoop, including the selected bid-vs-ask fee
  side, payout output, protocol fee, and external comparison row.
- Non-swap pool spends: fee withdrawal, fee update, deposit, withdrawal, donation, record.
- Order UTxO datum samples for Swap, Deposit, Withdrawal, and Strategy, including
  stake-address variants. Swap fixtures are present; non-swap and stake-address variants remain
  open.
- External oracle comparison row from a Sundae/Cardano primary source or an already
  approved repository fixture.
- Negative fixtures: wrong policy, missing pool NFT, malformed datum, no inline datum,
  extra traded assets, `protocol_fees > coin`, malformed spend redeemers, and non-swap order spends.

## Sources

- [`sundae-contracts`](https://github.com/SundaeSwap-finance/sundae-contracts)
- [`plutus.json`](https://github.com/SundaeSwap-finance/sundae-contracts/blob/main/plutus.json)
- [`lib/types/pool.ak`](https://github.com/SundaeSwap-finance/sundae-contracts/blob/main/lib/types/pool.ak)
- [`lib/types/order.ak`](https://github.com/SundaeSwap-finance/sundae-contracts/blob/main/lib/types/order.ak)
- [`validators/pool.ak`](https://github.com/SundaeSwap-finance/sundae-contracts/blob/main/validators/pool.ak)
- [SundaeSwap V3 whitepaper](https://cdn.sundaeswap.finance/SundaeV3.pdf)
- [SundaeSwap V3 audit](https://cdn.sundaeswap.finance/audits/sundae-v3.pdf)
