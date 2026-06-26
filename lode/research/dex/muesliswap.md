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

## Identifiers still to capture

- Order validator V1 address: `addr1w84psng20ejqcj6a4gljemu9re65waefct7cnahlhmtcwnq63kxyq`
  with script payment credential
  `ea184d0a7e640c4b5daa3f2cef851e75477729c2fd89f6ffbed7874c`.
- Order validator V1.1 address: `addr1wy2mjh76em44qurn5x73nzqrxua7ataasftql0u2h6g88lc3gtgpz`
  with script payment credential
  `15b95fdaceeb507073a1bd198803373beeafbd82560fbf8abe9073ff`.
- Any V2/audited order validator addresses not covered by the older repo.
- AMM pool, factory, pool NFT, LP/liquidity policies, and batch-order script credentials.
- Datum-hash versus inline-datum behavior for both order and pool outputs.
- Proof that the pinned AMM scripts above are the deployed mainnet contracts. The source generator writes
  pool, factory, NFT, liquidity, and batch-order scripts, but the repository pin alone does not publish
  live payment credentials, policy IDs, or reference inputs.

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
identifiers and live fixtures are captured. That path can plausibly produce `PoolState` rows from the
pool UTxO value plus `PoolDatum`.

Legacy order-book support is a separate analytics family. It must not be registered as DEX pool
coverage and should not be forced through reserve-delta swap reconstruction, because `FullMatch`
consumes paired order UTxOs rather than mutating a standing pool. It needs tx-level order-book trade
rows or a schema/API extension that records consumed order datums, redeemers, payout outputs, and
creator/taker semantics.

AMM batch orders are not swaps by themselves. Treat `Deposit`, `Withdraw`, and `OneSideDeposit` as
non-swap order intents until paired with a pool old/new state or a direct-swap fixture. Fail closed on
them in the first decoder.

## Golden vectors needed

- Open order UTxOs at V1 and V1.1 validators.
- Matched two-order transaction.
- Cancel transaction.
- Malformed datum and wrong-address negative fixtures.
- AMM pool-state UTxO.
- Old/new AMM swap or direct-swap transaction.
- Deposit, withdraw, and one-side-deposit non-swap transactions.
- External oracle row from Muesli docs/app/API or a reproducible on-chain capture.

## Code seams

- Split implementation into order-book and AMM modules or clearly versioned `DexDef` classes.
- AMM pools may use `DexDef.decodePool`; order-book trades need `DexTradeTracker`/`DexCntEnricher`
  to understand consumed orders and payouts directly.
- `DexTrade` may need order refs/trader/source fields or a separate order-book trade row shape.
- Do not register public coverage until both implemented scope and omitted scope are explicit.
