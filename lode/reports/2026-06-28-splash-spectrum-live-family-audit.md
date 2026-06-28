---
type: Report
title: "Splash/Spectrum live-family audit"
---

# Splash/Spectrum live-family audit

Date: 2026-06-28

## Result

Do not close the Splash/Spectrum research todo yet. The live surface is now much clearer, but the
decoder gate still lacks a complete authoritative mapping from every live pool/order credential to a
source/generated artifact plus representative decoded datum and transaction fixtures.

The useful new evidence is:

- official source refs still match the pinned research note;
- the official Splash analytics API exposes 1,217 verified non-duplicated pool rows;
- Koios resolves every API pool output ref and shows current pool credentials plus inline datum
  availability;
- `spectrum.fi/settings.json` exposes 20 operation scripts, most of whose reference-script refs resolve
  to matching mainnet reference scripts;
- the stable deposit/redeem operation refs from settings do not resolve on Koios mainnet and must be
  explained before public coverage.

## Source and API checks

Commands run:

```sh
git ls-remote https://github.com/splashprotocol/protocol-sdk.git HEAD refs/heads/main
git ls-remote https://github.com/splashprotocol/splash-core.git HEAD refs/heads/main
git ls-remote https://github.com/spectrum-finance/cardano-dex-contracts.git HEAD refs/heads/master
curl -fsSL 'https://analytics.splash.trade/platform-api/v1/pools/overview?verified=true&duplicated=false'
curl -fsSL 'https://spectrum.fi/settings.json'
```

Observed source refs:

| Source | Branch | Revision |
|---|---|---|
| `splashprotocol/protocol-sdk` | `main` | `ebc01e8871284c6ac450c35e8d5e3bcab7d5fb56` |
| `splashprotocol/splash-core` | `main` | `f10d67840c62ef302cba1984c99ccc726a6456ae` |
| `spectrum-finance/cardano-dex-contracts` | `master` | `c25c8ab7daf52871d29efd00d3dac236cc9d6a36` |

The Splash API pool-family distribution was:

| Family | Rows |
|---|---:|
| `cfmm:v1` | 18 |
| `cfmm:v2` | 76 |
| `cfmm:v4` | 56 |
| `cfmm:v5` | 782 |
| `cfmm:v6` | 224 |
| `stable:v1` | 1 |
| `weighted:v1` | 35 |
| `weighted:v2` | 25 |

## Pool credential evidence

Koios `utxo_info` was queried in small batches for all 1,217 API output refs with `_extended=true`.
Every output ref resolved. All rows had inline datum bytes and a datum hash. One `cfmm:v5` API row
resolved as already spent even though the Splash API query used `duplicated=false`; this stale-row
anomaly needs either an API exclusion or a documented filter before using that API as a golden source.

| Family | Payment credential | Rows | Spent rows | Inline datum rows | Sample ref |
|---|---|---:|---:|---:|---|
| `cfmm:v1` | `e628bfd68c07a7a38fcd7d8df650812a9dfdbee54b1ed4c25c87ffbf` | 18 | 0 | 18 | `e022c85728cad2c448c8f4d20b7bc31149ebeee951fa28f5ffa8598ec2584e24#0` |
| `cfmm:v2` | `6b9c456aa650cb808a9ab54326e039d5235ed69f069c9664a8fe5b69` | 76 | 0 | 76 | `2ae608671beb7e1e3a81b85ac5cad19d283285029fe58900d7d65b0ca2e25999#2` |
| `cfmm:v4` | `f002facfd69d51b63e7046c6d40349b0b17c8dd775ee415c66af3ccc` | 56 | 0 | 56 | `d67a76d8161911c674b7619298d9461ddde0071aa480e19d78f71e92f5ee0352#1` |
| `cfmm:v5` | `9dee0659686c3ab807895c929e3284c11222affd710b09be690f924d` | 782 | 1 | 782 | `99ad119fe76fefe5f25b8cdc4e5377509e2dcb8c07b0405bf87cacfa40c0a8f8#0` |
| `cfmm:v6` | `cb684a69e78907a9796b21fc150a758af5f2805e5ed5d5a8ce9f76f1` | 224 | 0 | 224 | `613567b1a50481e720cf62dbf37b10d19d243b7273267e34d785279d0a7b1ea5#0` |
| `stable:v1` | `5d3df99fcfbbf282bd76a3d76a2e30bdd22e61c56f1462447938933b` | 1 | 0 | 1 | `ad4852648b04b46b9273590d54ea347b84bc5b34446e3ad12160f127822715a5#0` |
| `weighted:v1` | `cced077b21e5898610d411e174b8a7eca61669f8347ab04624fcfe4f` | 9 | 0 | 9 | `5266815480202b8d561a437375a558348692168ee2729a64a4fb1e983e0af467#0` |
| `weighted:v1` | `f60fd1e70f4b9dfc09cdde8d7f7f1277de2694c82a516d7d3cc9e03e` | 26 | 0 | 26 | `6b6e4197c3dfe2c1f4af318671c2d647d9241ba8e54a5bea3552d395e44f2584#1` |
| `weighted:v2` | `c5283689ea30e0920c50adf77345b5809c05c962cc111e0f1d2dbedb` | 25 | 0 | 25 | `2435d87d98a9d59290ea10223be7ad6f0448471ca37881b3d8fb5751f072bf8e#1` |

Follow-up fixture work persists the source-mapped Spectrum legacy `cfmm:v1` sample
`e022c85728cad2c448c8f4d20b7bc31149ebeee951fa28f5ffa8598ec2584e24#0`, Splash/Spectrum
`cfmm:v5` sample `a8662f38a372eb34462335903022d828cb4c8f07f73a9536f6f851909b9b0162#0`,
Splash/Spectrum `cfmm:v6` sample
`89bbd06b030e72b4f0f3453e929c845a60c3b7217893dda7453bea7bd4cd9e27#1`, and Splash/Spectrum
`weighted:v2` sample `2435d87d98a9d59290ea10223be7ad6f0448471ca37881b3d8fb5751f072bf8e#1`
under `bean-index/src/test/resources/dex/splash-spectrum/`. The fixtures record Koios output fields,
inline datum bytes, Splash API pool fields, and `decoder_registered=false` /
`public_coverage_verified=false`.

## Source-artifact mapping

Follow-up primary-source checks resolved four live credentials and left five as explicit unresolved
deployment-artifact gaps:

| Family | Payment credential | Mapping status |
|---|---|---|
| `cfmm:v1` | `e628bfd68c07a7a38fcd7d8df650812a9dfdbee54b1ed4c25c87ffbf` | Resolved by Spectrum `PConstants.hs` `poolValidatorHashValue` at `spectrum-finance/cardano-dex-contracts` `c25c8ab7daf52871d29efd00d3dac236cc9d6a36`. |
| `cfmm:v2` | `6b9c456aa650cb808a9ab54326e039d5235ed69f069c9664a8fe5b69` | Live but source/generated artifact unresolved in pinned repos. |
| `cfmm:v4` | `f002facfd69d51b63e7046c6d40349b0b17c8dd775ee415c66af3ccc` | Live but source/generated artifact unresolved. The only pinned-repo hit found was a test `fakePoolHashValue`, not an authority. |
| `cfmm:v5` | `9dee0659686c3ab807895c929e3284c11222affd710b09be690f924d` | Resolved by SDK `createCfmmPool.ts` `scriptHash` at `splashprotocol/protocol-sdk` `ebc01e8871284c6ac450c35e8d5e3bcab7d5fb56`; it uses stake script `b2f6abf60ccde92eae1a2f4fdf65f2eaf6208d872c6f0e597cc10b07`. |
| `cfmm:v6` | `cb684a69e78907a9796b21fc150a758af5f2805e5ed5d5a8ce9f76f1` | Resolved by Splash `WhalePoolsDex/PConstants.hs` `poolValidatorHashValue` at `splashprotocol/splash-core` `f10d67840c62ef302cba1984c99ccc726a6456ae`. |
| `stable:v1` | `5d3df99fcfbbf282bd76a3d76a2e30bdd22e61c56f1462447938933b` | Live but source/generated artifact unresolved; pinned `validators_v2/plutus.json` stable pool hash differs. |
| `weighted:v1` | `cced077b21e5898610d411e174b8a7eca61669f8347ab04624fcfe4f` | Live but source/generated artifact unresolved in pinned repos. |
| `weighted:v1` | `f60fd1e70f4b9dfc09cdde8d7f7f1277de2694c82a516d7d3cc9e03e` | Live but source/generated artifact unresolved; exact pinned-repo hits were parser/spec fixtures, not deployment artifacts. |
| `weighted:v2` | `c5283689ea30e0920c50adf77345b5809c05c962cc111e0f1d2dbedb` | Resolved by SDK `createWeightedPool.ts` `scriptHash` at `splashprotocol/protocol-sdk` `ebc01e8871284c6ac450c35e8d5e3bcab7d5fb56`; it uses stake script `b2f6abf60ccde92eae1a2f4fdf65f2eaf6208d872c6f0e597cc10b07`. |

The observed Splash API CFMM version-to-credential mapping is one-to-one for `v1`, `v2`, `v4`,
`v5`, and `v6`, but the pinned SDK maps those versions to accounting/fee models rather than
publishing all validator hashes. Treat unresolved credentials as blockers for public coverage.

## Operation-script evidence

`https://spectrum.fi/settings.json` listed 20 operation scripts. Koios `credential_utxos` and
`utxo_info` were used to count current script-credential UTxOs and to verify the configured reference
scripts. Current material counts:

| Operation | Script credential | Current UTxOs | Ref status |
|---|---|---:|---|
| `spotOrder` | `dbe7a3d8a1d82990992a38eea1a2efaa68e931e252fc92ca1383809b` | 93 | resolves, hash matches |
| `spotOrderV2` | `2025463437ee5d64e89814a66ce7f98cb184a66ae85a2fbbfd750106` | 24 | resolves, hash matches |
| `spotOrderV3` | `464eeee89f05aff787d40045af2a40a83fd96c513197d32fbc54ff02` | 166 | resolves, hash matches |
| `snekfunOrder` | `9e94e848482ffb2befe7fe6c2f5171c99086b53b3f73f535ff61ca09` | 40 | resolves, hash matches |
| `swapDefault` | `2618e94cdb06792f05ae9b1ec78b0231f4b7f4215b1b4cf52e6342de` | 606 | resolves, hash matches |
| `depositDefault` | `075e09eb0fa89e1dc34691b3c56a7f437e60ac5ea67b338f2e176e20` | 35 | resolves, hash matches |
| `redeemDefault` | `83da79f531c19f9ce4d85359f56968a742cf05cc25ed3ca48c302dee` | 22 | resolves, hash matches |
| `redeemFeeSwitch` | `87f504b07add9e1d74ae102f53ab7f9ff2456dee897a43d8e27b348b` | 9 | resolves, hash matches |
| `depositWeighted` | `99b82cb994dc2af44c12cb5daf5ad274211622800467af5bd8c32352` | 1 | resolves, hash matches |
| `redeemWeightedV2` | `b8a2bba77a5b50ac297032a7b0261f375a269ee3623d65172b384ba7` | 4 | resolves, hash matches |

The configured stable reference transaction
`763ae98e8832e614173da19e360b8763a45a6b554edd5ac9690a95631fdd4250` did not resolve through
Koios `utxo_info`; `tx_status` returned `num_confirmations:null`. This affects:

- `depositStable` ref
  `763ae98e8832e614173da19e360b8763a45a6b554edd5ac9690a95631fdd4250#0`;
- `redeemStable` ref
  `763ae98e8832e614173da19e360b8763a45a6b554edd5ac9690a95631fdd4250#1`.

Follow-up verification showed `settings.json` publishes those same refs under both `mainnet` and
`preprod`. Koios mainnet does not know the transaction, while Koios preprod resolves both refs and
shows matching reference-script hashes:

- `depositStable`: `3771abe5d236a51ace13c738885e29845fd5ef9ee90ed0efb420d275`;
- `redeemStable`: `4e7acc95834f1b86c54e9b9e38f3c1f72f848a52eb994da50d5f825f`.

Treat this as an official settings mainnet/preprod config bug until Splash publishes corrected
mainnet stable refs or another primary source.

## Close criteria

The open Splash/Spectrum research todo can close only after the follow-up audit records:

- source/generated-artifact mappings for `cfmm:v2`, `cfmm:v4`, `stable:v1`, both `weighted:v1`
  credentials, or an explicit policy decision accepting them as live but source-artifact unresolved;
- the explanation or exclusion policy for the one spent `cfmm:v5` API row;
- corrected mainnet stable operation refs or an explicit stable-operation exclusion;
- decoded datum bytes for at least one representative pool in every live family;
- live order datum bytes and consumed transaction examples for the material order scripts;
- whether Splash API CFMM versions map one-to-one to validator credentials;
- beacon/order hashes and whether instant/limit/grid/auction artifacts are live or generated-only.

Until then, public `/v1/dex/coverage` must not name Splash/Spectrum.
