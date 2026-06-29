---
type: Research
title: "Splash/Spectrum - decoder research checklist"
---

# Splash/Spectrum - decoder research checklist

Reference for the open Splash/Spectrum decoder cycle in
[bean-cnt-dex-analytics.md](../../plan/bean-cnt-dex-analytics.md). Treat Spectrum legacy and Splash
current contracts as related but versioned targets.

## Primary sources to pin

- Spectrum legacy contracts:
  <https://github.com/spectrum-finance/cardano-dex-contracts>
- Spectrum pool constants:
  <https://github.com/spectrum-finance/cardano-dex-contracts/blob/master/cardano-dex-contracts-onchain/ErgoDex/PConstants.hs>
- Spectrum pool datum code:
  <https://github.com/spectrum-finance/cardano-dex-contracts/blob/master/cardano-dex-contracts-onchain/ErgoDex/PContracts/PPool.hs>
- Spectrum proxy swap code:
  <https://github.com/spectrum-finance/cardano-dex-contracts/blob/master/cardano-dex-contracts-onchain/ErgoDex/Contracts/Proxy/Swap.hs>
- Splash current contracts:
  <https://github.com/splashprotocol/splash-core>
- Splash/Spectrum SDK:
  <https://github.com/splashprotocol/protocol-sdk>
- Splash analytics API:
  <https://analytics.splash.trade/platform-api/v1/pools/overview?verified=true&duplicated=false>
- Splash/Spectrum live settings:
  <https://spectrum.fi/settings.json>
- Spectrum sunset notice:
  <https://spectrum.fi/sunset-notice>

Pinned source revisions (verified 2026-06-27):

- `spectrum-finance/cardano-dex-contracts` `master`
  `c25c8ab7daf52871d29efd00d3dac236cc9d6a36`
- `splashprotocol/splash-core` `main`
  `f10d67840c62ef302cba1984c99ccc726a6456ae`
- `splashprotocol/protocol-sdk` `main`
  `ebc01e8871284c6ac450c35e8d5e3bcab7d5fb56`
- Spectrum sunset notice page build id observed: `eSWuMBG76XCHfcZaBaspU`

Pinned source blobs:

- Spectrum `cardano-dex-contracts-onchain/ErgoDex/PConstants.hs`
  `aa0873d0bfefbc869a108d84198a397a5df5984e`
- Spectrum `cardano-dex-contracts-onchain/ErgoDex/PContracts/PPool.hs`
  `e1aa7f50b9d544acec58b613e1d9dff04423d860`
- Spectrum `cardano-dex-contracts-onchain/ErgoDex/Contracts/Proxy/Swap.hs`
  `42647a6658e8ca64b2f999e31a2764d8f8cbcbac`
- Splash `plutarch-validators/WhalePoolsDex/PConstants.hs`
  `dffde644590a6a2d1472e1cbf29fd700b45209bc`
- Splash `plutarch-validators/WhalePoolsDex/PContracts/PPool.hs`
  `bee3b254839950f2060a439ea0046c12a6e823c0`
- Splash `plutarch-validators/WhalePoolsDex/PContracts/PPoolBFee.hs`
  `692c5931051534e924284b7d5920070f8a514f21`
- Splash `plutarch-validators/WhalePoolsDex/PContracts/PBalancePool.hs`
  `047947d29d34d70796059efc7019ae07a6a08874`
- Splash `validators_v2/validators/stable_pool/pool.ak`
  `db5e4ccdf04e8438a2cdce371f74072a31e4ad2a`
- Splash `validators_v2/lib/splash/stableswap/types.ak`
  `99747cac83f40824e84a684eabe613fa61b5da30`
- Splash `validators_v2/validators/beacon.ak`
  `9c4ecd62440eac797138ea10a3a8a278de7645c7`
- Splash `validators_v3/plutus.json`
  `8d82ca115d07f278024dc8136cdc13906df084c9`
- SDK `packages/api/.../RawSplashPool.ts`
  `8368dd314387ea889962f3e38fe29185a1a7e06a`
- SDK `packages/api/.../mapRawPoolToPool.ts`
  `c5d88cd3837ee95c70374a0ac17e21463d9ee261`
- SDK `packages/core/src/models/pool/cfmm/common/CfmmPoolType.ts`
  `aa724107cf2c1b71ab096eb7454e3af4762afaf2`
- SDK `packages/core/src/models/pool/cfmm/CfmmPool.ts`
  `f44755e1a08bb26d889d9fedc4eb8de2c3abe403`
- SDK `packages/core/src/models/pool/stable/StablePool.ts`
  `2edf318d062132035e6ec58d2fa198e3f73e3f0d`
- SDK `packages/core/src/models/pool/weighted/WeightedPool.ts`
  `89a5c2216e8973feb44af2a8267ca7c35e0b5bc1`

Observed Spectrum legacy pool validator hash from source:
`e628bfd68c07a7a38fcd7d8df650812a9dfdbee54b1ed4c25c87ffbf`.

## Datum and model notes

Spectrum legacy CFMM pool datum includes pool NFT, pool X, pool Y, pool LQ, fee numerator, and LQ
bound fields. This may fit the current two-reserve `PoolState` with a custom `DexDef`.

Pinned Spectrum facts:

- `PConstants.hs` confirms pool validator hash
  `e628bfd68c07a7a38fcd7d8df650812a9dfdbee54b1ed4c25c87ffbf`.
- Pool datum/config fields: `poolNft`, `poolX`, `poolY`, `poolLq`, `feeNum`,
  `stakeAdminPolicy`, and `lqBound`.
- Reserves are derived from UTxO value, not stored directly in the datum; liquidity is
  `maxLqCap - poolLq quantity`.
- Pool redeemer action indexes: deposit `0`, redeem `1`, swap `2`, destroy `3`,
  change-staking-pool `4`.
- Legacy proxy swap datum/config fields: base, quote, pool NFT, fee numerator, execution-fee
  numerator/denominator, reward payment key hash, optional stake key hash, base amount, and minimum
  quote amount.

Splash appears broader: legacy CFMM, BFee, balance/weighted pools, stable pools, royalty/fee-switch
variants, order validators, and beacon policy all need classification. Stable, weighted, or
multi-asset pools do not fit two reserves, one fee, or simple reserve-delta swaps without a model
extension or a scoped exclusion.

Pinned Splash facts:

- Splash Plutarch pool hash constant:
  `cb684a69e78907a9796b21fc150a758af5f2805e5ed5d5a8ce9f76f1`; stake validator hash constant:
  `b2f6abf60ccde92eae1a2f4fdf65f2eaf6208d872c6f0e597cc10b07`.
- Splash Plutarch CFMM `PoolConfig` adds treasury and DAO fields (`treasuryFee`, `treasuryX/Y`,
  `DAOPolicy`, `treasuryAddress`, `nonce`); reserves are computed after treasury subtraction.
- `PPoolBFee` has bidirectional fees (`feeNumX`, `feeNumY`).
- `PBalancePool` is a separate weighted/balance-style two-asset validator, not plain Spectrum CFMM.
- Stable pool V2 datum is list-based and includes `n`, tradable assets, multipliers, protocol fees,
  invariant, fee numerators, and DAO witness; it does not fit a simple two-reserve decoder.
- Beacon policy mints token name `#01`; positive mint requires the first input to match the
  parameterized output reference, while burn is allowed.
- Generated Splash V2 hashes include stable pool
  `eb216127f690a1df987d90d222551c0384ea3a9ec37d1dfe7c6454ce`, limit order
  `ba7d2c5a39720d3e42e45cef60f0aea321bea0ead46f72d38552b67d`, and beacon
  `95c393d81a8c0bf94ea6226b2da4193a08bf71c1c6afb3c14e01ae58`.
- Caveat: top-level `plutus.json` and `validators_v2/plutus.json` disagree for
  `orders/instant_order.*` hashes; choose an authoritative artifact only after live/deployment
  confirmation.

Pinned SDK facts:

- SDK `AnyPool` is `CfmmPool | WeightedPool | StablePool`.
- Raw pool API exposes `poolType` as `cfmm`, `weighted`, or `stable`; CFMM versions are `v1` through
  `v6`.
- SDK maps CFMM `v3` to bidirectional fees, `v4`/`v5` to fee-switch, and other CFMM versions to the
  default shape.
- Fee denominators differ: default CFMM uses `1000`; bidirectional/fee-switch, stable, and weighted
  use `100000`.
- SDK still includes a legacy `spectrumSwapDatum` matching the Spectrum proxy swap fields.

Spectrum sunset notice facts:

- Notice date: August 7, 2025.
- SPF holder snapshot date stated by the notice: September 20, 2025.
- Smart-contract addresses, including ADA/SPF liquidity pools, are excluded from reimbursement
  snapshots.
- The notice says Spectrum is winding down while team focus shifts to Cardano trading tools and
  Splash-related work.

## Live-family audit

[`2026-06-28-splash-spectrum-live-family-audit.md`](../../reports/2026-06-28-splash-spectrum-live-family-audit.md)
records a partial live-family audit. It does not close the research todo yet.

[`2026-06-29-splash-spectrum-authority-recheck.md`](../../reports/2026-06-29-splash-spectrum-authority-recheck.md)
updates the live-state notes after the parallel authority recheck. It confirms source heads and
`settings.json` are unchanged, `cfmm:v2`, `cfmm:v4`, `stable:v1`, and both `weighted:v1` credentials
remain live but source-artifact unresolved, stable mainnet refs still look like a mainnet/preprod
settings bug, and beacon plus consumed-order evidence remain open.

[`2026-06-29-source-authority-recheck.md`](../../reports/2026-06-29-source-authority-recheck.md)
archives the current source snapshots and supersedes the stale 2026-06-28 locator refs for the
unresolved `stable:v1` and second `weighted:v1` rows. It refreshes local locator seeds only; it does
not close the Splash/Spectrum authority gate or authorize public coverage.

[`2026-06-30-source-authority-refresh.md`](../../reports/2026-06-30-source-authority-refresh.md)
refreshes the same no-secret primary-source set. Source heads and settings are unchanged, live family
counts stay the same, and unresolved families remain blocked on source-to-deployed-script authority,
corrected stable refs or explicit exclusion, beacon/order boundaries, and consumed-order context.

Observed 2026-06-28 facts:

- Pinned source refs still match the 2026-06-27 source snapshot:
  `spectrum-finance/cardano-dex-contracts` `c25c8ab7daf52871d29efd00d3dac236cc9d6a36`,
  `splashprotocol/splash-core` `f10d67840c62ef302cba1984c99ccc726a6456ae`, and
  `splashprotocol/protocol-sdk` `ebc01e8871284c6ac450c35e8d5e3bcab7d5fb56`.
- The official Splash analytics API returned 1,217 verified non-duplicated pools:
  `cfmm:v1=18`, `cfmm:v2=76`, `cfmm:v4=56`, `cfmm:v5=782`, `cfmm:v6=224`,
  `stable:v1=1`, `weighted:v1=35`, and `weighted:v2=25`.
- Koios resolved all 1,217 Splash API output refs. All had inline datum bytes and datum hashes.
- The source-mapped Spectrum legacy `cfmm:v1` sample
  `e022c85728cad2c448c8f4d20b7bc31149ebeee951fa28f5ffa8598ec2584e24#0`, Splash/Spectrum
  `cfmm:v5` sample `a8662f38a372eb34462335903022d828cb4c8f07f73a9536f6f851909b9b0162#0`,
  Splash/Spectrum `cfmm:v6` sample
  `89bbd06b030e72b4f0f3453e929c845a60c3b7217893dda7453bea7bd4cd9e27#1`, and
  Splash/Spectrum `weighted:v2` sample
  `2435d87d98a9d59290ea10223be7ad6f0448471ca37881b3d8fb5751f072bf8e#1` are now persisted under
  `bean-index/src/test/resources/dex/splash-spectrum/` and tested by
  `SplashSpectrumFixtureSeedTest`. The seeds pin Koios output fields, inline datum bytes, Splash API
  pool fields, source revision/path evidence, and explicit false decoder/public-coverage flags.
- One `cfmm:v5` API row resolved as already spent despite `duplicated=false`; exclude or explain this
  stale-row anomaly before using the API as a fixture oracle. The local policy-gate manifest now
  records this as `exclude_from_golden_source_until_api_filter_or_documented_exclusion`.
- `spectrum.fi/settings.json` exposed 20 operation scripts. Most configured reference-script refs
  resolved on Koios and their reference-script hash matched the settings credential.
- The configured stable operation reference transaction
  `763ae98e8832e614173da19e360b8763a45a6b554edd5ac9690a95631fdd4250` did not resolve on Koios
  mainnet; `tx_status` returned `num_confirmations:null`. This affects `depositStable` and
  `redeemStable` and must be resolved before closing the research gate. Follow-up verification showed
  the same refs are published for `preprod` and do resolve there with matching reference-script hashes,
  so treat this as a settings mainnet/preprod config bug until corrected mainnet refs are published.
  The local policy-gate manifest records both stable operation refs as excluded from mainnet coverage
  until Splash publishes corrected mainnet refs.

Live pool credentials from the audit:

| Family | Payment credential | Rows | Sample ref |
|---|---|---:|---|
| `cfmm:v1` | `e628bfd68c07a7a38fcd7d8df650812a9dfdbee54b1ed4c25c87ffbf` | 18 | `e022c85728cad2c448c8f4d20b7bc31149ebeee951fa28f5ffa8598ec2584e24#0` |
| `cfmm:v2` | `6b9c456aa650cb808a9ab54326e039d5235ed69f069c9664a8fe5b69` | 76 | `2ae608671beb7e1e3a81b85ac5cad19d283285029fe58900d7d65b0ca2e25999#2` |
| `cfmm:v4` | `f002facfd69d51b63e7046c6d40349b0b17c8dd775ee415c66af3ccc` | 56 | `d67a76d8161911c674b7619298d9461ddde0071aa480e19d78f71e92f5ee0352#1` |
| `cfmm:v5` | `9dee0659686c3ab807895c929e3284c11222affd710b09be690f924d` | 782 | `99ad119fe76fefe5f25b8cdc4e5377509e2dcb8c07b0405bf87cacfa40c0a8f8#0` |
| `cfmm:v6` | `cb684a69e78907a9796b21fc150a758af5f2805e5ed5d5a8ce9f76f1` | 224 | `613567b1a50481e720cf62dbf37b10d19d243b7273267e34d785279d0a7b1ea5#0` |
| `stable:v1` | `5d3df99fcfbbf282bd76a3d76a2e30bdd22e61c56f1462447938933b` | 1 | `ad4852648b04b46b9273590d54ea347b84bc5b34446e3ad12160f127822715a5#0` |
| `weighted:v1` | `cced077b21e5898610d411e174b8a7eca61669f8347ab04624fcfe4f` | 9 | `5266815480202b8d561a437375a558348692168ee2729a64a4fb1e983e0af467#0` |
| `weighted:v1` | `f60fd1e70f4b9dfc09cdde8d7f7f1277de2694c82a516d7d3cc9e03e` | 26 | `6b6e4197c3dfe2c1f4af318671c2d647d9241ba8e54a5bea3552d395e44f2584#1` |
| `weighted:v2` | `c5283689ea30e0920c50adf77345b5809c05c962cc111e0f1d2dbedb` | 25 | `2435d87d98a9d59290ea10223be7ad6f0448471ca37881b3d8fb5751f072bf8e#1` |

Source-artifact mapping status:

- Resolved: `cfmm:v1` `e628...ffbf` from Spectrum `PConstants.hs`, `cfmm:v5` `9dee...924d`
  from SDK `createCfmmPool.ts`, `cfmm:v6` `cb684...76f1` from Splash `PConstants.hs`, and
  `weighted:v2` `c528...bedb` from SDK `createWeightedPool.ts`.
- Still live but source/generated-artifact unresolved: `cfmm:v2` `6b9c...5b69`,
  `cfmm:v4` `f002...3ccc`, `stable:v1` `5d3d...933b`, and both `weighted:v1`
  credentials `cced...fe4f` and `f60f...e03e`.
- The Splash API version-to-credential mapping is one-to-one for observed CFMM versions, but the
  pinned SDK maps versions to fee/accounting model and does not publish every validator hash.

Material operation credentials from settings and Koios include `spotOrder`, `spotOrderV2`,
`spotOrderV3`, `snekfunOrder`, `swapDefault`, `depositDefault`, `redeemDefault`,
`redeemFeeSwitch`, `depositWeighted`, and `redeemWeightedV2`. The report records current UTxO counts
and reference-script status.

## Scope decision

Treat **Spectrum legacy CFMM** and **current Splash** as separate version families. The first local
implementation slice is an unregistered Spectrum legacy `cfmm:v1` pool-state decoder for the pinned
ADA/native fixture `e022c85728cad2c448c8f4d20b7bc31149ebeee951fa28f5ffa8598ec2584e24#0`. It proves
the two-reserve `PoolState` shape can represent that legacy pool, but it does not register
Splash/Spectrum in `DexRegistry.mainnet()`, does not emit public coverage, and does not prove swaps,
non-swap spends, pending orders, or current Splash pool families.

Current Splash support remains out of initial decoder scope until live contract-family boundaries are
confirmed. Stable, weighted/balance, multi-asset, royalty/fee-switch, grid/auction, and other
non-CFMM families require either a new pool/trade model or an explicit per-family exclusion before any
public `/v1/dex/coverage` claim.

## Identifiers still to capture

- Source/generated-artifact mapping for each live pool credential listed in the live-family audit, or
  an explicit "live but source artifact unresolved" policy decision for the remaining unresolved
  credentials.
- Upstream Splash API filter/explanation for the one spent `cfmm:v5` row returned by the API; the
  local gate currently excludes it from golden-source use.
- Corrected mainnet `depositStable`/`redeemStable` reference-script refs; the local gate currently
  excludes stable operations from mainnet coverage until corrected refs are published.
- Deployed Spectrum pool, proxy/order, and LP/pool NFT policies beyond the legacy pool credential.
- Deployed Splash order validators, beacon policy, and version boundaries.
- Which Splash generated artifact is authoritative for instant-order hashes.
- Whether SDK/API CFMM versions map one-to-one to on-chain validators in `splash-core`.

## Golden vectors needed

- Spectrum CFMM pool state, old/new swap pool pair, deposit, redeem, destroy/stake-change/fee-switch
  negatives, and proxy pending-order datum.
- Splash fixture family for each live supported pool type: CFMM, weighted/balance, stable,
  royalty/fee-switch if live.
- Splash instant/limit/grid/auction order fixtures and beacon-token cases.
- SDK/API oracle rows for reserves, trades, and coverage.

## Code seams

- A scoped Spectrum legacy CFMM `DexDef` may fit current `PoolState`.
- Splash stable/weighted/multi-asset pools likely need `PoolState`, `DexTrade`, ClickHouse, API, and
  Worker schema changes or explicit exclusion from initial coverage.
- Public `/v1/dex/coverage` must distinguish Spectrum legacy from Splash current coverage.
