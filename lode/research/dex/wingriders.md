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

Pinned source revision (verified 2026-06-27): `WingRiders/cardano-datum-registry` `main`
`5b283330424a1b4a8a1a89d3e922f90a6c130679`.

- `projects/WingRidersDexV2/pool.cddl` blob
  `48048c4dee1fe030e14219ef9966057c0e1dbd45`
- `projects/WingRidersDexV2/request.cddl` blob
  `a6210f865c8410897a4fe690a474178a136f5ced`

Local background: [bean-index.md](../indexer/bean-index.md) describes WingRiders V2 as a pool/share
token protocol with reserves in the UTxO value and fee/asset pair fields in datum. Confirm that
against live mainnet UTxOs before implementation.

Pinned source read (2026-06-26, refreshed against the revision above on 2026-06-27): the official
CDDL encodes `Pool = Constr(0, [...])` with:

- `requestValidatorHash`
- asset A/B policy and token bytes
- `swapFeeInBasis`, `protocolFeeInBasis`, `projectFeeInBasis`, `reserveFeeInBasis`, and `feeBasis`
- `agentFeeAda`
- `lastInteraction`
- side-specific `treasury`, `projectTreasury`, and `reserveTreasury` balances
- optional project/reserve beneficiaries
- `poolSpecifics = ConstantProductPoolDatum / StableswapPoolDatum`

`ConstantProductPoolDatum = Constr(0, [])`; `StableswapPoolDatum = Constr(0,
[parameterD, scaleA, scaleB])`. The request datum encodes swap/add/withdraw/treasury actions;
`SwapAction = Constr(0, [swapDirection, minWantedTokens])`, with A-to-B/B-to-A directions as
constructors 0/1.

## Identifiers still to capture

The official datum-registry source does not publish deployed mainnet validator hashes or NFT/policy
identifiers. Those still need live UTxO or official deployment-source confirmation before code.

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

- Initial production scope is constant-product pools only. The first decoder must reject
  `StableswapPoolDatum` fail-closed until `PoolState`, export rows, public API shape, and pricing
  tests can represent stable-swap math.
- Publish only the user-facing swap fee as `swapFeeInBasis / feeBasis` in the current symmetric
  `PoolState` fee fields. Do not collapse `protocolFeeInBasis`, `projectFeeInBasis`, or
  `reserveFeeInBasis` into that value; keep them as decoder diagnostics/golden-vector evidence until
  the schema can expose them explicitly.
- Treat `agentFeeAda` as an order/batcher fee parameter, not a reserve quantity. Do not subtract it
  from pool reserves unless a live pool fixture proves it is held as a pool-side balance.
- For tradable reserves, the first decoder should read the UTxO value and subtract same-side
  `treasury`, `projectTreasury`, and `reserveTreasury` amounts from the corresponding asset before
  publishing reserves. Live old/new pool fixtures must prove this accounting before registration.
- If the UTxO has positive non-system assets outside datum asset A/B, if treasury subtraction would
  make either reserve non-positive, or if fee fields are negative/overflowing, reject fail-closed.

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
