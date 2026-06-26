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

## Identifiers still to capture

- Payment credentials for order validators V1 and V1.1.
- Any V2/audited order validator addresses not covered by the older repo.
- AMM pool, factory, pool NFT, LP/liquidity policies, and batch-order script credentials.
- Datum-hash versus inline-datum behavior for both order and pool outputs.

## Datum and model notes

The order validator source models an order with creator, buy currency, buy token, and buy amount;
actions include cancel and full match. Matching consumes two script inputs, so trades are not
pool-reserve deltas.

The AMM repository describes pools built around a constant-product pool datum with coin A/B, total
liquidity, and swap fee, plus batch-order datums for deposit, withdraw, one-side-deposit, receiver,
batcher fee, output ADA, pool NFT token name, and script version.

Current bean DEX analytics can fit the AMM pool state more naturally than the order-book path. The
order-book path likely needs tx-level decoding of inputs, datum witnesses, redeemers, and payouts,
plus a schema/API shape beyond `dex_pool_state` and reserve-delta `dex_swap`.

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
