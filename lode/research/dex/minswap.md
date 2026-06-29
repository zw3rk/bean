---
type: Research
title: "Minswap — on-chain identifiers & datum schemas (mainnet)"
---

# Minswap — on-chain identifiers & datum schemas (mainnet)

Reference for the bean DEX decoder ([../../plan/bean-cnt-dex-analytics.md](../../plan/bean-cnt-dex-analytics.md),
[../../decisions/0028-dex-cnt-analytics-architecture.md](../../decisions/0028-dex-cnt-analytics-architecture.md)).
Sourced from the Minswap SDK (`minswap/sdk` `constants.ts`/`pool.ts`/`order.ts`/`asset.ts`),
the V2 spec (`minswap/minswap-dex-v2` `amm-v2-docs/`), and Cardanoscan. **Match pools/orders on
the payment script hash, not a full bech32** (stake parts vary). Confidence flags at the end.

## V1 (classic AMM, Plutus V1)
- **Pool** payment script hash (bech32): `script1uychk9f04tqngfhx4qlqdlug5ntzen3uzc62kzj7cyesjk0d9me`
  (live pool addr `addr1z8snz7c4974vzdpxu65ruphl3zjdvtxw8strf2c2tmqnxzf6g882n6sa2gxnk42heavu7uddl5jdl0ektf5f204mmc7s3ykuf9`).
- **Policies (hex):** pool-NFT `0be55d262b29f564998ff81efe21bdc0022621c12f15af08d0f2ddb1`,
  factory `13aa2accf2e1561723aa26871e071fdf32c867cff7e7d50ad470d62f`,
  LP `e4214b7cce62ac6fbba385d164df48e157eae5863521b4b67ca71d86`, factory asset-name `4d494e53574150` (`MINSWAP`).
  `poolNft = poolNftPolicy ++ poolId`, `lpAsset = lpPolicy ++ poolId` (same asset-name = the pool id).
- **Order** base addr `addr1zxn9efv2f6w82hagxqtn62ju4m293tqvw0uhmdl64ch8uw6j2c79gy9l76sdg0xwhd7r0c0kna0tycz4y5s6mlenh8pq6s3z70`
  (also a `…pqgjw6pl` stake variant — match the order payment script hash).
- **Pool datum** (Constr 0): `[0]assetA `Asset(Constr0[policyId,tokenName])`, `[1]assetB`, `[2]totalLiquidity Int`,
  `[3]rootKLast Int`, `[4]feeSharing Option`. **Reserves are NOT in the datum** — read from the pool UTxO
  value (quantities of assetA/assetB, excluding factory/pool-NFT/LP tokens). **Fee fixed 0.3% = 3/1000** (protocol constant).
- **Order datum** (Constr 0): `[0]sender Address`, `[1]receiver Address`, `[2]receiverDatumHash Maybe`,
  `[3]step Step`, `[4]batcherFee Int`, `[5]depositADA Int`. Step Constr: 0 `SwapExactIn[desiredAsset,minReceived]`,
  1 `SwapExactOut[desiredAsset,expectedReceived]`, 2 `Deposit[minLP]`, 3 `Withdraw[minA,minB]`, 4 `ZapIn[desiredAsset,minLP]`.

Implementation note (2026-06-27): `bean-index` decodes Minswap V1 `SwapExactIn` and
`SwapExactOut` pending-order intent for the overlay event path. The offered ADA amount is
`coin - batcherFee - depositADA`; otherwise the offered native asset is the positive non-desired
asset in the order UTxO value. This is covered by synthetic positive/negative tests; the live
mainnet pending-order proof remains gated on deterministic inbound mempool traffic.

## V2 (multi-validator AMM)
- **Pool** payment script hash `ea07b733d932129c378af627436e7cbc2ef0bf96e0036bb51b3bde6b`
  (`script1agrmwv7exgffcdu27cn5xmnuhsh0p0ukuqpkhdgm800xksw7e2w`).
- **One "authen" policy** `f5808c2c990d86da54bfc97d89cee6efa20cd8461616359478d96b4c` for all NFTs/LP, by asset-name:
  Pool NFT `4d5350` (`MSP`), factory `4d5346` (`MSF`), global-setting `4d534753` (`MSGS`); LP asset-name = the
  pool hash = `SHA256(SHA256(assetA) ‖ SHA256(assetB))`.
- **Order** payment script hash `c3e28c36c3447315ba5a56f33da6a6ddc1770a876a8d9f0cb3a97c4c`
  (enterprise addr `addr1w8p79rpkcdz8x9d6tft0x0dx5mwuzac2sa4gm8cvkw5hcnqst2ctf`); batcher executes via the
  pool-batching stake cred `stake17y02a946720zw6pw50upt2arvxsvvpvaghjtl054h0f0gjsfyjz59`.
- **Pool datum** (treat Constr 0 — verify vs a live datum): `[0]poolBatchingStakeCredential`, `[1]assetA`, `[2]assetB`,
  `[3]totalLiquidity Int`, `[4]reserveA Int`, `[5]reserveB Int`, `[6]baseFeeANumerator Int`,
  `[7]baseFeeBNumerator Int`, `[8]feeSharingNumeratorOpt Option`, `[9]allowDynamicFee Bool`. **Reserves are in BOTH
  the datum and the UTxO value** (validator cross-checks them; value is authoritative). **Fee = numerator/10000** (SDK
  denominator), numerator range 5–2000 per direction.
- **Order datum**: `[0]canceller`, `[1]refundReceiver Address`, `[2]refundReceiverDatum`, `[3]successReceiver Address`,
  `[4]successReceiverDatum`, `[5]lpAsset Asset` (binds order→pool), `[6]step Step`, `[7]maxBatcherFee Int`,
  `[8]expiredSettingOpt Option`. Step types (indices to confirm vs SDK enum): SwapExactIn, StopLoss, OCO, SwapExactOut,
  Deposit, Withdraw, ZapOut, PartialSwap, WithdrawImbalance, SwapMultiRouting, Donation.

Implementation note (2026-06-29): V2 pending-order intent remains fail-closed in the production
`PendingOrderDetector` because an order datum only carries `lpAsset`, direction, amount option, and
minimum received; publishing asset-labeled offer/receive amounts requires a trusted pool-pair lookup.
The fixture slice now pins one live hash-only `SwapExactIn` order and its matching ADA/Ethereum pool
under `bean-index/src/test/resources/dex/minswap-v2/`. The focused regression
`MinswapV2PendingOrderContextTest` proves that, with trusted pool-pair context, the same order
normalizes to `Ethereum -> lovelace`; the order-only detector still emits no decoded intent.

Fixture acquisition command/runbook:

```sh
ORDER_REF=509723d7596c98804fb41376b3f7a258982276805fd17a4cb09c407aeb287d47#1
curl -sS -H 'content-type: application/json' \
  -d "{\"_utxo_refs\":[\"$ORDER_REF\"],\"_extended\":true}" \
  https://api.koios.rest/api/v1/utxo_info |
  jq '.[0] | {tx_hash,tx_index,address,value,payment_cred,block_height,block_time,datum_hash,inline_datum,asset_list}'

LP_POLICY=f5808c2c990d86da54bfc97d89cee6efa20cd8461616359478d96b4c
LP_NAME=544188bb0cef476d81426abade5275c24d93e2a6fc33903617edc571baf9bd1a
POOL_CRED=ea07b733d932129c378af627436e7cbc2ef0bf96e0036bb51b3bde6b
curl -sS -H 'content-type: application/json' \
  -d "{\"_asset_list\":[[\"$LP_POLICY\",\"$LP_NAME\"]],\"_extended\":true}" \
  https://api.koios.rest/api/v1/asset_utxos |
  jq ".[] | select(.payment_cred==\"$POOL_CRED\") | {tx_hash,tx_index,address,value,payment_cred,block_height,block_time,datum_hash,inline_datum,asset_list}"
```

Schema cross-check: `minswap/minswap-dex-v2` `lib/amm_dex_v2/types.ak` defines `OrderDatum.lp_asset`,
`OrderDatum.step`, and `OrderStep.SwapExactIn { a_to_b_direction, swap_amount_option, minimum_receive,
killable }`; `PoolDatum` defines `asset_a`/`asset_b` for the trusted pair context.

V2 pending-order context contract (documented 2026-06-29):

- Detection may identify a V2 order output by the order payment credential and should preserve inline
  datum bytes and the raw order value.
- Normalized `DexOrderIntent` must stay empty until a trusted resolver maps datum field `[5] lpAsset`
  to exactly one decoded Minswap V2 pool pair.
- The trusted resolver must start from indexed pool state, not from the order output alone: the pool
  must be a decoded V2 pool UTxO under the pool payment credential, carry the authen-policy pool NFT
  and LP asset, and have datum/value asset-pair consistency.
- Ambiguous, missing, stale, wrong-policy, wrong-name, or hash-only-unresolved context must fail
  closed with a visible pending order and no normalized intent.
- Positive V2 intent decoding requires live order datum fixtures plus pool-context fixtures for
  ADA/native and native/native pairs before public overlay enablement.

## Swap shape (both)
A single batcher tx consumes `1 pool UTxO + N order UTxOs` → `1 new pool UTxO + 1 payout per order + batcher change`.
Executed trade = pool reserve delta (Δ assetA vs Δ assetB) and/or each order's step amounts. CPMM `x·y=k`;
`out ≈ (amountIn·(denom−feeNum)·reserveOut) / (reserveIn·denom + amountIn·(denom−feeNum))` (V1 3/1000, V2 feeNum/10000).
Exact V2 integer/rounding: `amm-v2-docs/formula.md` (verify before exact math).

## ADA
ADA/lovelace = empty policy + empty name. In a datum: `Asset = Constr 0 [h'', h'']`; in a UTxO value = the lovelace
entry. So an ADA/X pair has `assetA`/`assetB` = `Constr0[h'',h'']` and the reserve = the lovelace quantity.

## Confidence flags (verify against a live datum before production enforcement)
- V2 `SwapExactIn` order constructor is source/live-fixture confirmed for the pinned order; other
  order step constructors still need live fixtures before decoding.
- Address stake-credential variants — match on the **payment script hash** (hashes above), not full bech32.
- Fee denominators (V1 3/1000, V2 /10000) from docs+SDK; the V2 spec states only the 5–2000 numerator range.
- Cardanoscan page fetch was 403; V1 pool addr confirmed via its search index.
