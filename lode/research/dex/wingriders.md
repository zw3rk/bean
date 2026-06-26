---
type: Research
title: "WingRiders - decoder research checklist"
---

# WingRiders - decoder research checklist

Reference for the open WingRiders decoder cycle in
[bean-cnt-dex-analytics.md](../../plan/bean-cnt-dex-analytics.md). This note is not a production
decoder spec yet; it records the primary-source trail, fixture needs, and model gaps to close before
adding a `DexDef`.

## Primary sources to pin

- WingRiders Cardano datum registry:
  <https://github.com/WingRiders/cardano-datum-registry/tree/main/projects/WingRidersDexV2>
- Pool datum CDDL:
  <https://github.com/WingRiders/cardano-datum-registry/blob/main/projects/WingRidersDexV2/pool.cddl>
- Request datum CDDL:
  <https://github.com/WingRiders/cardano-datum-registry/blob/main/projects/WingRidersDexV2/request.cddl>

Local background: [bean-index.md](../indexer/bean-index.md) describes WingRiders V2 as a pool/share
token protocol with reserves in the UTxO value and fee/asset pair fields in datum. Confirm that
against live mainnet UTxOs before implementation.

## Identifiers still to capture

- Mainnet pool script payment credential(s).
- Request/order script payment credential(s).
- Pool NFT, share/LP, license, agent, and batcher-related policies.
- Version boundaries between constant-product and stableswap pools.

## Datum and model notes

The pool CDDL exposes fields for request validator hash, asset A/B, multiple fee buckets, treasury
or reward fields, and constant-product versus stableswap-specific data. The request CDDL exposes
swap, add-liquidity, withdraw-liquidity, treasury, and related actions.

Current bean DEX analytics assume:

- two reserve sides in `PoolState`
- one symmetric `feeNumerator`/`feeDenominator`
- spot price as a simple reserve ratio
- swaps reconstructed by reserve delta

WingRiders may require an explicit scope decision before code:

- Support only constant-product pools first, or also stableswap.
- Decide how to represent swap/protocol/project/reserve fees and `agentFeeAda`.
- Decide whether treasury/reserve-held values must be subtracted from UTxO balances.
- Reject stableswap pools fail-closed if the current model cannot price them correctly.

## Golden vectors needed

- One real constant-product pool UTxO.
- One real stableswap pool UTxO, if live and in scope.
- One old/new pool pair from a swap tx.
- Add-liquidity, withdraw-liquidity, treasury/reward extraction, and other non-swap pool spends.
- Request UTxOs for swap A-to-B, swap B-to-A, add liquidity, withdraw liquidity, and treasury paths.
- Negative fixtures for wrong policy, malformed/no inline datum, extra value assets, and unsupported
  stableswap if deferred.
- External oracle row for reserves/price/trade comparison.

## Code seams

- Add `WINGRIDERS_V2` to `Dex`.
- Add `WingRidersV2 implements DexDef`.
- Register only after fixtures and model decisions are complete.
- Extend `DexGoldenVectorsTest`, `DexRegistryTest`, and `PendingOrderDetectorTest`.
- If fee/stableswap support exceeds the current model, update `PoolState`, `DexApi`,
  `DexCntEnricher`, ClickHouse schema, and public Worker responses before backfill.
