---
type: Research
title: "SundaeSwap V3 - on-chain identifiers and active DEX decoder gaps"
---

# SundaeSwap V3 - on-chain identifiers and active DEX decoder gaps

Reference for the bean DEX decoder backlog
([../../plan/bean-cnt-dex-analytics.md](../../plan/bean-cnt-dex-analytics.md)). This is
research and backfill grounding for SundaeSwap V3 plus the remaining fixture and live-order gaps.
As of 2026-06-29, public Kalxas DEX rows include `MINSWAP_V1`, `MINSWAP_V2`, and
`SUNDAESWAP_V3`. `DexRegistry.mainnet()` also includes local `WINGRIDERS_V2` support, but
WingRiders is not yet part of the public row set.

Update 2026-07-01: the current alpha public row set additionally includes WingRiders V2
constant-product rows. This does not claim WingRiders stableswap or unproven variants.

Update 2026-06-29, status reconciliation: `bean-index` has an active
`com.zw3rk.bean.index.dex.SundaeSwapV3` pool-state decoder, `Dex.SUNDAESWAP_V3`, and
`DexRegistry.mainnet()` includes `new SundaeSwapV3()`. The production schema, filtered
backfill/load, `/v1/dex/coverage` update, public route evidence, and populated order-detail evidence
are complete for the current Sundae V3 public row set. `SundaeSwapV3TradeDecoder` is the
transaction-context seam for trades: it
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
`CntDexExportMain` can opt into the Sundae V3 transaction-context decoder with
`--experimental-sundae-v3-context-trades`. The decoder does not scan by address or policy; it walks
only the spending transaction's inputs and resolves each one with `QueryIndex.getMatch(OutputRef)`.
It accepts inline datums and hash-only datums resolved through `QueryIndex.datum(hash)`. This remains
the required guarded seam for Sundae trade export/backfill: deployments without it can identify pool
rows, but fail closed for trade rows instead of emitting reserve-delta approximations.

Fee compatibility update (2026-06-29): the current local/public row shape carries both the legacy
symmetric fee (`fee_numerator`/`fee_denominator`) and directional bid/ask fee fields
(`bid_fee_*`, `ask_fee_*`). `PoolState` exposes `hasDirectionalFees()`, the ClickHouse schema has
additive directional-fee columns, and the Worker SQL selects them. The Sundae V3 backfill/load and
route-evidence gates have passed for the current public rows; future reloads still need the same
evidence before they are accepted as healthy.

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

Fees are directional: `bid_fees_per_10_thousand` and `ask_fees_per_10_thousand`. The active row
model keeps the legacy single fee for compatibility while also carrying explicit bid/ask fee fields;
consumers that need exact Sundae V3 fee-side semantics should read the bid/ask fields.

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
decoder currently supports only `details = Constr(1, [offer, min_received])`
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
This began as the pool-state fixture slice. The current `dex` resources also pin real swap order
datums, scoop transaction contexts, real non-swap order datums, `Deposit`/`Withdrawal` non-swap
pool-spend fixtures, one official historical gross-output oracle row, and a bounded official app/API
comparison for the ADA/RobertKennedy current pool row and consumed-order spend link. `Record` orders,
remaining non-swap pool-spend variants, broader stake-address variants, and fuller oracle breakdown
rows remain open golden-vector work.

The legacy `defi` fixture comment now correctly identifies `000de140` as label 222. Keep
the durable `dex` resource above as the source for future decoder work instead of adding
more embedded hex literals.

Fixture acquisition path: use Koios `utxo_info`, `datum_info`, and `tx_cbor` for exact
UTxO/datum/transaction bytes, and optionally the public coordinator block-body route for
the containing block. Cardanoscan is not a no-secret machine source for these fixtures at
the moment: its API requires credentials and explorer pages are not reliable curl inputs.
For full-index runs, `:bean-index:sundaeV3OrderAudit` scans the order payment credential in an
off-heap index, classifies resolved order datums by kind, records address variants, and writes the
JSON evidence before any fail-closed requirement exits. Example:
`nix develop --accept-flake-config -c gradle :bean-index:sundaeV3OrderAudit
-PsundaeV3OrderAuditArgs="--off-heap-index=<mainnet-lsm-dir>
--out=lode/reports/<run>.json --require-record-order"`. Use
`--require-additional-stake-variant` when the run is meant to prove new address-variant coverage.
For pool-spend variant discovery, `:bean-index:sundaeV3PoolSpendAudit` scans spent decoded pool
UTxOs, links consumed order inputs and replacement pool outputs through secondary indexes, records
order kinds and pool-spend redeemer classes, and writes JSON evidence before fail-closed checks.
Example:
`nix develop --accept-flake-config -c gradle :bean-index:sundaeV3PoolSpendAudit
-PsundaeV3PoolSpendAuditArgs="--off-heap-index=<mainnet-lsm-dir>
--out=lode/reports/<run>-pool-spend.json --require-non-swap-order --require-after-pool-context"`.
Use targeted `--require-order-kind=<kind>` probes for missing fee-withdraw/update/donation/record
fixture searches.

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
- Real non-swap order datums are pinned for `Deposit`, `Withdrawal`, `Donation`, and `Strategy`
  under [`orders/`](../../../bean-index/src/test/resources/dex/sundae-v3/orders/).
- Real non-swap pool spends are pinned under
  [`pool-spends/`](../../../bean-index/src/test/resources/dex/sundae-v3/pool-spends/) for two
  `Deposit` txs (`c3480c4327b97ca48a68c351404a3ced91786db5e04a239aa94e90f642e6d823`,
  `5adc961e1a9ce19f3fdf2549c2f34d15d6a8f5925e4fc55dfbe7266f2409bfb4`) and one `Withdrawal` tx
  (`18db60e7c0627ff8775ec009e2a0643a37a8e12d3d2e673bc3dce4608d1008d6`). These fixtures carry
  old/new pool datums, consumed non-swap order datums, raw `tx_cbor`, and same-sign reserve deltas;
  `SundaeSwapV3PoolSpendFixtureTest` proves they do not emit swaps.
- The ADA/RobertKennedy asymmetric scoop fixture now carries the official Sundae GraphQL historical
  gross-output row for order
  `8eeea4ec79d9a7c8386d42a06f2e4a21b33030d9a5d141d146df136e08084adf#0`: slot `130028382`,
  offer `20205` RobertKennedy, minimum `148573` lovelace, and decoded received `297168` lovelace.
  The source row does not include an explicit external fee-side/protocol-fee/payout-output breakdown.
- Official app/API current-state comparison for the ADA/RobertKennedy pool id
  `c330233b694b8729a4bf95c796aaad91603a4fa0498bb90e68547c0f` is pinned in
  [`sundae-robertkennedy-official-2026-06-29.json`](oracle-fixtures/sundae-robertkennedy-official-2026-06-29.json).
  [`SundaeSwapV3OfficialOracleTest.java`](../../../bean-index/src/test/java/com/zw3rk/bean/index/dex/SundaeSwapV3OfficialOracleTest.java)
  compares the official V3 fee fields, current reserves, RobertKennedy asset identity, LP asset id,
  and `transactionOutput` spent hash against the durable pool/order/scoop fixtures. This is not a
  historical decoded trade oracle: `pools.byId.current` is a current-state row, and the API
  `protocolFees` value is not the on-chain pool datum `protocol_fees` field used by the decoder.
- Real non-swap pool spends are pinned under
  [`pool-spends/`](../../../bean-index/src/test/resources/dex/sundae-v3/pool-spends/) for two
  `Deposit` txs (`c3480c4327b97ca48a68c351404a3ced91786db5e04a239aa94e90f642e6d823`,
  `5adc961e1a9ce19f3fdf2549c2f34d15d6a8f5925e4fc55dfbe7266f2409bfb4`) and one `Withdrawal` tx
  (`18db60e7c0627ff8775ec009e2a0643a37a8e12d3d2e673bc3dce4608d1008d6`). These fixtures carry
  old/new pool datums, consumed non-swap order datums, raw `tx_cbor`, and same-sign reserve deltas;
  `SundaeSwapV3PoolSpendFixtureTest` proves they do not emit swaps.
- The ADA/RobertKennedy asymmetric scoop fixture now carries the official Sundae GraphQL historical
  gross-output row for order
  `8eeea4ec79d9a7c8386d42a06f2e4a21b33030d9a5d141d146df136e08084adf#0`: slot `130028382`,
  offer `20205` RobertKennedy, minimum `148573` lovelace, and decoded received `297168` lovelace.
  The source row does not include an explicit external fee-side/protocol-fee/payout-output breakdown.
- The executable fixture inventory is
  [`fixture-inventory.tsv`](../../../bean-index/src/test/resources/dex/sundae-v3/fixture-inventory.tsv).
  [`SundaeSwapV3FixtureInventoryTest.java`](../../../bean-index/src/test/java/com/zw3rk/bean/index/dex/SundaeSwapV3FixtureInventoryTest.java)
  proves every pinned pool/order/scoop/pool-spend/oracle resource exists and that the intentional
  open gaps are still only `Record` order datum, remaining non-swap pool-spend variants, full oracle
  fee/payout breakdowns, and additional order-address variants.

Remaining fixture gaps:

- Real `Record` order datum and any additional stake-address variants not represented by the current
  order fixtures. Use the full-index `sundaeV3OrderAudit` command above before accepting that the
  fixture is unavailable in a local/offline data source.
- Non-swap pool spend/redeemer fixtures: fee withdrawal/update, donation, record, and any additional
  variants not represented by the pinned deposit/withdrawal pool spends. Use the full-index
  `sundaeV3PoolSpendAudit` command above before accepting that a missing variant is unavailable in a
  local/offline data source.
- Full external oracle/comparison rows that include fee-side, protocol-fee, and payout-output
  breakdowns; the currently pinned Sundae GraphQL row is a gross-output comparison only.

## Active decoder work remaining

- [x] Add `SUNDAESWAP_V3` to `Dex`.
- [x] Implement `SundaeSwapV3 implements DexDef` for pool-state decoding.
- [x] Register it in `DexRegistry.mainnet()`.
- [x] Implement `poolIdOf()` by detecting policy `e030...312b` plus label-222 prefix
  `000de140`, returning the 56-hex inner id.
- [x] Override `decodePool()` to parse datum assets, preserve canonical order, subtract
  `protocol_fees`, and reject malformed or no-inline pool datums. Current tests also reject wrong
  policy, missing pool NFT, wrong CIP-67 label, extra traded assets, `protocol_fees > coin`, and
  datum pool-id mismatch. Directional bid/ask fees are represented in `PoolState`.
- [x] Thread output addresses through the pool decode seam and enforce the Sundae pool payment
  credential when block folding calls the decoder.
- [x] Replace the initial symmetric-fee compatibility mode with directional bid/ask fee fields in
  `PoolState`, export rows, ClickHouse, Worker SQL, and UI formatting.
- [x] Implement `isOrderAddress()` by matching payment credential `fa6a58...f3077`.
- [x] Decode pure `Swap` order datums into pool id, offered asset/amount, and minimum received
  asset/amount for the pending-order path, using official constructor indexes and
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
  rows: they are not sufficient for exact order-level rows. Public rows now carry order ref, gross
  input/output, payout, minimum output, and fee-side details.
- [x] Extend the schema/API for exact order-level gross input/output, payout, order ref, and fee-side
  details used by public Sundae coverage.
- Wire decoded order intent into the production pending-order stream after live inbound mempool
  evidence exists; do not close this from historical backfill evidence alone.
- Continue active `dex` golden-vector and negative-fixture hardening for future Sundae decoder
  changes. New Sundae fixture resources must update `fixture-inventory.tsv`.

## Golden data still missing

- Full directional-fee oracle data for a real scoop, including external selected bid-vs-ask fee side,
  payout output, and protocol-fee breakdown. The ADA/RobertKennedy fixture pins an official gross
  received amount and the current-state oracle fixture pins official pool fields, but neither provides
  that full historical fee/payout breakdown.
- Non-swap pool spends: fee withdrawal, fee update, donation, record, and any additional variants
  beyond the pinned deposit/withdrawal fixtures; the indexed `sundaeV3PoolSpendAudit` command is the
  repeatable acquisition path once a complete mainnet index is available.
- Order UTxO datum samples for `Record` and additional stake-address variants. `Swap`, `Deposit`,
  `Withdrawal`, `Donation`, and `Strategy` fixtures are present.
- Additional negative fixtures where current tests do not already cover the case: malformed spend
  redeemers and any future order/pool datum variant discovered during fixture collection.

## Sources

- [`sundae-contracts`](https://github.com/SundaeSwap-finance/sundae-contracts)
- [`plutus.json`](https://github.com/SundaeSwap-finance/sundae-contracts/blob/main/plutus.json)
- [`lib/types/pool.ak`](https://github.com/SundaeSwap-finance/sundae-contracts/blob/main/lib/types/pool.ak)
- [`lib/types/order.ak`](https://github.com/SundaeSwap-finance/sundae-contracts/blob/main/lib/types/order.ak)
- [`validators/pool.ak`](https://github.com/SundaeSwap-finance/sundae-contracts/blob/main/validators/pool.ak)
- [SundaeSwap V3 whitepaper](https://cdn.sundaeswap.finance/SundaeV3.pdf)
- [SundaeSwap V3 audit](https://cdn.sundaeswap.finance/audits/sundae-v3.pdf)
