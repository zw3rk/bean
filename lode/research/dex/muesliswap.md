---
type: Research
title: "MuesliSwap - decoder research checklist"
---

# MuesliSwap - decoder research checklist

Reference for the open MuesliSwap decoder cycle in
[bean-cnt-dex-analytics.md](../../plan/bean-cnt-dex-analytics.md). Treat MuesliSwap as at least two
families: order-book contracts and AMM/pool contracts. They should not be collapsed into one
Minswap-shaped pool decoder.

## Primary sources to pin

- MuesliSwap Cardano FAQ, which links to contract sources:
  <https://docs.muesliswap.com/cardano/faq>
- Order validator V1 address:
  <https://github.com/MuesliSwapTeam/muesliswap-cardano-contracts/blob/main/order_validator_v1.addr>
- Order validator V1.1 address:
  <https://github.com/MuesliSwapTeam/muesliswap-cardano-contracts/blob/main/order_validator_v1.1.addr>
- Order validator source:
  <https://github.com/MuesliSwapTeam/muesliswap-cardano-contracts/blob/main/order-validator/src/Cardano/MuesliSwapOrderValidator/OrderValidator.hs>
- Pool contract repository:
  <https://github.com/MuesliSwapTeam/muesliswap-cardano-pool-contracts>
- Constant-product pool types:
  <https://github.com/MuesliSwapTeam/muesliswap-cardano-pool-contracts/blob/main/dex/src/MuesliSwapPools/ConstantProductPool/Types.hs>
- Batch-order types:
  <https://github.com/MuesliSwapTeam/muesliswap-cardano-pool-contracts/blob/main/dex/src/MuesliSwapPools/BatchOrder/Types.hs>

Pinned source revisions (verified 2026-06-27):

- `MuesliSwapTeam/muesliswap-cardano-contracts` `main`
  `bdd5b2f344697b3d866d12918e1a03c9009bc3e9`.
- `MuesliSwapTeam/muesliswap-cardano-pool-contracts` `main`
  `19f5418d385f698b5caa758b5dc9804d52e89aed`.

Pinned order-book source blobs:

- `order_validator_v1.addr` blob `8155dd217c33b3f5003433f42019031a7dad7351`.
- `order_validator_v1.plutus` blob `84c51ab035fa6c6b6d23cc410aad1922f01e1cee`.
- `order_validator_v1.1.addr` blob `2cc107c08aac3f22209c0c0d4262a4d4db4b70cd`.
- `order_validator_v1.1.plutus` blob `b470bdccf0ec07312a524870a6ba828a3b007e37`.
- `order-validator/src/Cardano/MuesliSwapOrderValidator/OrderValidator.hs` blob
  `65167e2bc03af6337d05ff6e61fd7840b9fc7441`.

Pinned AMM source blobs:

- `dex/src/MuesliSwapPools/MuesliSwapPools.hs` blob
  `9359657f812fd753e5d94f7094f4008c3d859219`.
- `dex/src/MuesliSwapPools/ConstantProductPool/Types.hs` blob
  `bedec4df0f2c5383a68511b0f9cad5539aac25df`.
- `dex/src/MuesliSwapPools/ConstantProductPool/OnChain.hs` blob
  `7e75df13a033fdd57de10e5fadb4e6e9d9f5d83b`.
- `dex/src/MuesliSwapPools/BatchOrder/Types.hs` blob
  `7d86a9f13e866a7da7bcfcab3dae8764225f382d`.
- `dex/src/MuesliSwapPools/BatchOrder/OnChain.hs` blob
  `061cb162f4cbb42d09cad7644e1d2105138f55f9`.
- `dex/src/MuesliSwapPools/Types/Coin.hs` blob
  `260c381b10bb47603bedc964d8bb10ade8c2ca91`.

## Identifiers and live confirmations

- Order validator V1 address: `addr1w84psng20ejqcj6a4gljemu9re65waefct7cnahlhmtcwnq63kxyq`
  with script payment credential
  `ea184d0a7e640c4b5daa3f2cef851e75477729c2fd89f6ffbed7874c`.
- Order validator V1.1 address: `addr1wy2mjh76em44qurn5x73nzqrxua7ataasftql0u2h6g88lc3gtgpz`
  with script payment credential
  `15b95fdaceeb507073a1bd198803373beeafbd82560fbf8abe9073ff`.
- Official AMM pool address:
  `addr1z9cy2gmar6cpn8yymll93lnd7lw96f27kn2p3eq5d4tjr7rshnr04ple6jjfc0cvcmcpcxmsh576v7j2mjk8tw890vespzvgwd`.
- Official AMM pool-without-stake-key address:
  `addr1w9cy2gmar6cpn8yymll93lnd7lw96f27kn2p3eq5d4tjr7qkh3tzd`.
- Official AMM batch-order address:
  `addr1w9e7m6yn74r7m0f9mf548ldr8j4v6q05gprey2lhch8tj5gsvyte9`.
- AMM pool NFT policy: `909133088303c49f3a30f1cc8ed553a73857a29779f6c6561cd8093f`.
- AMM LP/liquidity policy: `af3d70acf4bd5b3abb319a7d75c89fb3e56eafcdd46b2e9b57a2557f`.
- AMM factory policy: `de9b756719341e79785aa13c164e7fe68c189ed04d61c9876b2fe53f`.
- Any V2/audited order validator addresses not covered by the older repo remain future discovery.
- Datum-hash versus inline-datum behavior is now partially captured: V1/V1.1 open order seed outputs
  show hashless/hash-only behavior, and AMM pool/batch-order datum bytes are pinned. Matched
  order-book transactions, one-side-deposit AMM spends, and external comparison evidence remain open.

Live identifier audit (2026-06-28, Koios mainnet `address_info`; details in
[MuesliSwap live identifier audit](../../reports/2026-06-28-muesliswap-live-identifier-audit.md)):

| surface | source | live result |
| --- | --- | --- |
| Order V1 | `muesliswap-cardano-contracts` `order_validator_v1.addr` | script address, 31 live UTxOs; sample `76f3f1e5cd09910afe9135b08c2e94986c96e242ae505b836fbc9e410234dc03#0`, `5_000_000` lovelace, no datum hash |
| Order V1.1 | `muesliswap-cardano-contracts` `order_validator_v1.1.addr` | script address, 3,481 live UTxOs; sample `aa396017694d321766bb9d0e9015d641b198bcb80a3c8e77ea15cf5845467a9f#0`, `1_900_000` lovelace plus `100` XRAY, datum hash `b82abf8810614349470af5f822217644f8e4ff7c6494b4bcbe3069331e301ed0` |
| AMM pool | `muesliswap-cardano-pool-contracts` `dex/plutus/pool.addr` | script address, 33 live UTxOs; sample `6cba5eb7f7c9e31345b613d7175a8e621bb24465e027c1813d9a8dbe39cedaa2#2`, includes one NFT-policy asset, one factory-policy asset, and one liquidity asset |
| AMM batch order | `muesliswap-cardano-pool-contracts` `dex/plutus/batch_order.addr` | script address, 61 live UTxOs; sample `a6cfaa54d3dbe9b219ddf874f30fd48278e6c4009bdc30306dcf908576c07921#0`, `4_000_000` lovelace plus one LP-policy asset, datum hash `9584aacceeb2af339830dc5ae7037a44e399b57183e606a509043d6166c394b1` |
| AMM pool without stake key | `muesliswap-cardano-pool-contracts` `dex/plutus/pool_without_stake_key.addr` | no row returned by the same Koios `address_info` batch, so no current live UTxO was confirmed in this pass |

This proves that the official order-book V1/V1.1 addresses and the official AMM pool/batch-order
addresses are deployed on mainnet and currently hold UTxOs. The follow-up fixture increments below
add AMM pool/batch-order datum bytes, old/new AMM pool pairs, real `Withdraw`/`Deposit`
non-swap spends, and one matched V1 order-book `FullMatch`. They do not yet provide cancel
order-book transactions, V1.1 matched-fill coverage, a real AMM `OneSideDeposit`, or an external
oracle comparison row.

Fixture seed increment (2026-06-28, Koios mainnet `utxo_info`, `address_info`, and `datum_info`):

- `bean-index/src/test/resources/dex/muesliswap/orderbook/order-v1-lovelace-76f3.properties` records
  the V1 open order sample `76f3f1e5cd09910afe9135b08c2e94986c96e242ae505b836fbc9e410234dc03#0`.
  It has `5_000_000` lovelace, no datum hash, no inline datum, and no native assets.
- `bean-index/src/test/resources/dex/muesliswap/orderbook/order-v1-cardogeo-2adf.properties` records
  a second V1 open order sample
  `2adf8b97ddaedc27dba02a82d9b8d843080143473aa21d9a68fac8646dae025b#0` whose datum hash now
  resolves through Koios `datum_info`. The datum pins the legacy
  `OrderDatum = Constr(0, [Order])` / `Order = Constr(0, [creator, buyPolicy, buyTokenName,
  buyAmount])` shape with requested token label `Cardogeo` and amount `10_000`.
- `bean-index/src/test/resources/dex/muesliswap/orderbook/order-v1_1-xray-aa39.properties` records
  the V1.1 open order sample `aa396017694d321766bb9d0e9015d641b198bcb80a3c8e77ea15cf5845467a9f#0`.
  It has `1_900_000` lovelace, `100` XRAY, and datum hash
  `b82abf8810614349470af5f822217644f8e4ff7c6494b4bcbe3069331e301ed0`; Koios `datum_info` did not
  return datum bytes for that hash in this pass.
- `bean-index/src/test/resources/dex/muesliswap/amm/pool-muesliswaptestpool-6cba.properties` records
  the AMM pool sample `6cba5eb7f7c9e31345b613d7175a8e621bb24465e027c1813d9a8dbe39cedaa2#2`, datum
  hash `0963890ce6dbfe95ce46bfff69040806fc2ac61dda65b8d4ee5ee09d2b498b65`, top constructor `0`
  with 4 fields, total liquidity `1_563_005`, swap fee `30`, NFT quantity `1`, pool token quantity
  `684_954`, and factory token quantity `1`.
- `bean-index/src/test/resources/dex/muesliswap/amm/batch-order-a6cf.properties` records the AMM
  batch-order sample `a6cfaa54d3dbe9b219ddf874f30fd48278e6c4009bdc30306dcf908576c07921#0`, datum
  hash `9584aacceeb2af339830dc5ae7037a44e399b57183e606a509043d6166c394b1`, top constructor `0`
  with 8 fields, and LP-policy asset quantity `242`.

`MuesliSwapFixtureSeedTest` verifies the AMM datum hashes against `Blake2b.hash256`, decodes the
Plutus constructor shape, checks the AMM pool liquidity/fee fields, pins the resolved legacy V1
order-book datum shape, and preserves the order-book datum-availability distinction before decoder
work starts.

AMM old/new vector increment (2026-06-28, Koios mainnet `tx_utxos`, `utxo_info`, `datum_info`, and
`tx_info`; details in
[MuesliSwap AMM old/new pool vectors](../../reports/2026-06-28-muesliswap-amm-swap-vector.md)):

- `pool-muesliswaptestpool-before-6cba.properties` plus the existing
  `pool-muesliswaptestpool-6cba.properties` pin a `DirectSwap` redeemer update from
  `227c332d9235ea73f95c9649dc4efabe37dfb5cc56324f417345074381b095f9#2` to
  `6cba5eb7f7c9e31345b613d7175a8e621bb24465e027c1813d9a8dbe39cedaa2#2`, with reserve delta
  `+18_122` lovelace and `-3_487` `MuesliSwapTestPool`.
- `pool-worldmobile-before-2812.properties`, `pool-worldmobile-after-2812.properties`, and
  `swap-worldmobile-2812.properties` pin a second old/new reserve-delta pair for
  `worldmobiletoken`, with reserve delta `+617_137_331` lovelace and `-3_308_809_402` token units.

These close the first old/new AMM pool-state vector gap.

Non-swap AMM vector increment (2026-06-28, Koios mainnet `tx_utxos`, `utxo_info`, `datum_info`, and
`tx_info`; details in
[MuesliSwap AMM old/new pool vectors](../../reports/2026-06-28-muesliswap-amm-swap-vector.md)):

- `batch-order-withdraw-worldmobile-c4ba.properties`,
  `pool-worldmobile-withdraw-before-1750.properties`,
  `pool-worldmobile-withdraw-after-1750.properties`, and `withdraw-worldmobile-1750.properties` pin
  a real `Withdraw` batch-order spend. `odStep` constructor `1` consumes `488_850_848` LP units, the
  pool reserves move by `-265_512_667` lovelace and `-1_060_545_776` `worldmobiletoken`, and the
  pool datum total-liquidity field decreases by the consumed LP amount.
- `batch-order-deposit-sundae-fae7.properties`,
  `pool-sundae-deposit-before-7169.properties`, `pool-sundae-deposit-after-7169.properties`, and
  `deposit-sundae-7169.properties` pin a real `Deposit` batch-order spend. `odStep` constructor `0`
  deposits `10_000_000_324` SUNDAE units, the pool reserves move by `+43_206_479` lovelace and
  `+10_000_000_324` SUNDAE units, and the pool datum total-liquidity field grows by `+618_890_993`.

This closes the first negative and positive same-sign AMM liquidity movement evidence slices.
Remaining AMM gaps are a real `OneSideDeposit` vector, external oracle/app comparison, production
backfill/load, and public coverage.

Matched order-book increment (2026-06-29, Koios mainnet `tx_utxos`, `utxo_info`, `datum_info`, and
`tx_cbor`):

- `bean-index/src/test/resources/dex/muesliswap/orderbook/fullmatch-v1-cardogeo-c15c.properties`
  pins transaction `c15cae1ad6b31018e3eb3de4865dea727034cd2cb5c6dd0d740c9e56bcbed04d` in block
  `6547803` as a V1 `FullMatch`.
- The two order inputs are `5cf2d919...#0` at spend redeemer index `1` and `ec164d3f...#0` at spend
  redeemer index `4`; both redeemer payloads are constructor `1` (`FullMatch`).
- Both order datum hashes resolve to bytes. The datums use the source-shaped V1 encoding
  `OrderDatum { odOrder = Order creator buyCurrency buyToken buyAmount }`: one order requests
  `10_000` Cardogeo units, the other requests `1_000_000` lovelace.
- The creator payouts are pinned at outputs `#1` and `#2`. Output `#1` pays the first creator
  credential with `10_000` Cardogeo plus the required `1_500_000` lovelace; output `#2` pays the
  second creator credential with `1_000_000 + 1_500_000` lovelace.

This closes the first matched-fill fixture gap for local MuesliSwap V1 order-book decoding. Public
coverage remains open until cancellation/V1.1 or broader matched-fill evidence, production
backfill/load, `/v1/dex/orderbook/fills` route evidence, and dashboard/public coverage checks are
completed.

Bounded `OneSideDeposit` search (2026-06-28, details in
[MuesliSwap AMM OneSideDeposit bounded search](../../reports/2026-06-28-muesliswap-oneside-search.md)):
current live batch-order UTxOs and the newest 500 consumed batch-order refs from the newest 1000
Koios address transactions contained only `Deposit` and `Withdraw` constructors. The real
`OneSideDeposit` vector remains open and likely needs a local mainnet chain/index scan, a paginated
dbsync/Koios mirror, or a future live candidate.

Audit-output follow-up (2026-06-29): `MuesliSwapAmmOneSideDepositAudit` still does not provide real
`OneSideDeposit` evidence by itself, but its JSON is no longer counts-only. It now emits capped
examples for batch-order candidates, spent candidates, parsed `Deposit`/`Withdraw`/`OneSideDeposit`
step classes, split unspent/spent `OneSideDeposit` examples, malformed rows, and wrong-address rows.
Examples carry output refs, tx ids/indexes, created slots, datum kind/hash locators, spend locators
when spent, and conservative redeemer presence/hash/class fields when a redeemer is indexed. When a
complete mainnet LSM is available, rerun `:bean-index:muesliAmmOneSideDepositAudit` with
`--off-heap-index=$MAINNET_LSM_DIR --require-one-side-deposit` and archive the JSON before changing
coverage status.

## Datum and model notes

Pinned source read on 2026-06-27:

- Legacy order-book `Order = { oCreator, oBuyCurrency, oBuyToken, oBuyAmount }`.
- `OrderAction = CancelOrder | FullMatch`.
- `OrderDatum = { odOrder }`.
- `CancelOrder` requires the creator signature.
- `FullMatch` requires exactly two script inputs at the same validator address and requires the
  creator to receive the ordered value plus `1_500_000` lovelace.

The AMM repository describes pools built around a constant-product pool datum with coin A/B, total
liquidity, and swap fee, plus batch-order datums for deposit, withdraw, one-side-deposit, receiver,
batcher fee, output ADA, pool NFT token name, and script version.

Pinned AMM source read on 2026-06-27:

- `PoolDatum = { pdCoinA, pdCoinB, pdTotalLiquidity, pdSwapFee }`.
- `PoolRedeemer = ApplyPool { apBatcherAddress, apLicenseIndex } | DirectSwap { dsLicenseIndex }`.
- `PoolParams = { ppNftSymbol, ppLiquiditySymbol, ppFactoryCoin, ppBatcherLicenseSymbol,
  ppSwapperLicenseSymbol }`.
- Batch-order `OrderStep = Deposit | Withdraw | OneSideDeposit`.
- Batch-order `OrderDatum = { odSender, odReceiver, odReceiverDatumHash, odStep, odBatcherFee,
  odOutputADA, odPoolNftTokenName, odScriptVersion }`, with `scriptVersion = "MuesliSwap_AMM"`.

Current bean DEX analytics can fit the AMM pool state more naturally than the order-book path. The
order-book path likely needs tx-level decoding of inputs, datum witnesses, redeemers, and payouts,
plus a schema/API shape beyond `dex_pool_state` and reserve-delta `dex_swap`.

## Scope decision

Initial implementation scope is **MuesliSwap AMM constant-product pools only**, after deployed pool
identifiers and live fixtures are captured. `MuesliSwapAmm` now decodes the first pinned pool datum
locally into a `PoolState`, using the pool NFT as pool id, the source-pinned pool payment credential,
factory token, datum asset order, reserve values, and fee `30/10000`. It remains absent from
`DexRegistry.mainnet()`, ClickHouse export coverage, Worker `/v1/dex/coverage`, and observatory copy
until `OneSideDeposit`, remaining non-swap/negative vectors, external comparison, backfill/load, and
public route/UI evidence exist.
Current local tests also prove the default mainnet registry stays silent, a local registry can emit a
pool-state row, batch-order outputs do not decode as pools, and missing/duplicate/non-one pool NFTs,
missing factory/datum, wrong address, malformed datum, extra assets, and missing reserve all fail
closed. Hash-only AMM pool outputs can now decode locally when DEX pool folding is given a
`QueryIndex` that already contains the witness datum; the fold verifies the resolved bytes against the
output datum hash, still emits no pool without a resolver, and keeps `DexRegistry.mainnet()` silent.
`MuesliSwapAmm` also recognizes the source-pinned AMM batch-order address in local registries and
parses `odStep` as `Deposit`, `Withdraw`, or source-shaped constructor `2`/`OneSideDeposit`. The
`OneSideDeposit` guard now follows the pinned source arity of two fields: desired coin and minimum LP.
This only surfaces undecoded local pending-order visibility; `decodeOrderIntent` remains empty for
these non-swap liquidity steps and default mainnet coverage stays silent.

Legacy order-book support is a separate analytics family. It must not be registered as DEX pool
coverage and should not be forced through reserve-delta swap reconstruction, because `FullMatch`
consumes paired order UTxOs rather than mutating a standing pool. It needs tx-level order-book trade
rows or a schema/API extension that records consumed order datums, redeemers, payout outputs, and
creator/taker semantics.
`MuesliSwapOrderBook` now provides a local-only, unregistered recognizer for the source-pinned V1 and
V1.1 order validator credentials. A local registry can surface the pinned open-order UTxOs through
`PendingOrderDetector`, but the recognizer deliberately returns no pending intent, no pools, no swaps,
and no `dex_orderbook_fill` rows. It remains absent from `DexRegistry.mainnet()` and public
`/v1/dex/coverage`. The first real V1 `FullMatch` transaction-context decoder fixture is now pinned
locally, but cancel/V1.1/backfill/load/public evidence still gate public coverage.

AMM batch orders are not swaps by themselves. Treat `Deposit`, `Withdraw`, and `OneSideDeposit` as
non-swap order intents unless a separate transaction-context decoder proves a swap-like effect. The
first real `Withdraw` and `Deposit` vectors now prove negative and positive same-sign reserve deltas
must not be emitted as reserve-delta swap rows.

## Legacy order-book fill model

This is the pre-decoder contract for MuesliSwap's legacy order-book family. It intentionally maps to
`Dex.MUESLISWAP_ORDERBOOK` and `sentry.dex_orderbook_fill`, not to `dex_pool_state`, reserve-delta
`dex_swap`, DEX volume, or OHLC. Public `/v1/dex/coverage` must not name MuesliSwap until real
fixtures, decoder tests, backfill/load, and route evidence exist.

### Decoder input

A future transaction-context decoder needs the full transaction plus a `QueryIndex` lookup for spent
order outputs. Candidate inputs are only script inputs whose payment credential is the source-pinned V1
or V1.1 order validator credential. The decoder must recover:

- consumed order ref (`tx_id#index`);
- order version from the validator credential (`v1` or `v1.1`);
- consumed order datum (`OrderDatum { odOrder }`);
- redeemer action (`CancelOrder` or `FullMatch`);
- consumed output value, including ADA and exactly the offered asset quantity;
- creator payout output and address from `oCreator`;
- source transaction slot/block and tx id.

Missing datum bytes, missing redeemer bytes, unsupported validator credentials, malformed datum,
ambiguous multi-asset value, or missing consumed-output lookup are fail-closed conditions.

### Row mapping

For a proven `FullMatch`, emit order-book fill rows with:

- `dex = MUESLISWAP_ORDERBOOK`;
- `tx_id = spending transaction id`;
- `order_ref = consumed order ref`;
- `fill_index = stable decoder output order by input index`;
- `order_version = v1` or `v1.1`;
- `redeemer_action = FullMatch`;
- `config_ref = ''` because the legacy fixed-price contracts have no separate config input;
- `asset_in` / `amount_in = asset and amount consumed from the order UTxO as the maker offer`;
- `asset_out` / `amount_out = oBuyCurrency/oBuyToken/oBuyAmount paid to the creator`;
- `maker_fee = 0` and `taker_fee = 0` until a real fixture proves a protocol-side fee split;
- `contained_fee = extra ADA/value retained outside the creator payout only when the transaction
  proves it unambiguously; otherwise fail closed rather than guessing`;
- `payout_address = oCreator`;
- `payout_ref = output ref that pays the creator`;
- `oracle_ref = ''` and `oracle_metadata = ''` for legacy fixed-price rows.

The source validator requires a `FullMatch` to consume exactly two script inputs at the same validator
address. The decoder should therefore verify the reciprocal order pair before emitting either row:
each consumed order's requested asset/amount must be satisfied by the other order's offered value and
each creator payout must include the requested value plus the contract-required ADA. Mixed V1/V1.1
pairing, more or fewer than two order inputs, underpaid creator outputs, missing creator outputs, or
leftover ambiguous value must fail closed.

`CancelOrder` is not a fill. It should produce no `dex_orderbook_fill` row; later cancellation
telemetry may get a separate row family if product needs it.

### Aggregation rule

The order-book fill route is raw fill evidence. Do not include MuesliSwap legacy rows in DEX
`volume`, `pairs`, or OHLC rollups until a de-duplication rule is implemented. If the decoder emits
one row per consumed reciprocal order, summing `ada_volume` directly can double-count a matched pair.
Any future order-book market-volume query must group by the matched pair identity from the spending
transaction, not blindly sum row-level ADA volume.

## Golden vectors needed

- Open order UTxOs at V1 and V1.1 validators. Seed samples are pinned, including one resolved V1
  datum; matched/cancel spends and datum bytes for the V1.1 hash-only order remain open.
- Matched two-order transaction. One V1 `FullMatch` fixture is pinned; V1.1 and broader matched-fill
  backfill coverage remain open.
- Cancel transaction.
- Malformed datum and wrong-address negative fixtures.
- Mixed V1/V1.1, more/fewer-than-two order inputs, underpaid creator payout, and ambiguous extra-value
  negative fixtures.
- AMM pool-state UTxO. One pool datum seed plus two old/new swap/direct-swap vectors are pinned.
- Real `OneSideDeposit` non-swap transaction. Real `Withdraw` and `Deposit` vectors are pinned.
- Malformed and wrong-address AMM negative fixtures beyond current local pool-decoder coverage.
- External oracle row from Muesli docs/app/API or a reproducible on-chain capture.

## Code seams

- Split implementation into order-book and AMM modules or clearly versioned `DexDef` classes. The
  first local AMM class is `MuesliSwapAmm`; it must stay unregistered until public evidence gates pass.
- AMM pools may use `DexDef.decodePool`; order-book trades need `DexTradeTracker`/`DexCntEnricher`
  to understand consumed orders and payouts directly.
- Use `DexTransactionContextOrderBookFillDecoder` and `DexOrderBookFill` for legacy order-book fills;
  do not extend `DexTrade` or use reserve-delta swap rows for this family.
- Do not register public coverage until both implemented scope and omitted scope are explicit.
