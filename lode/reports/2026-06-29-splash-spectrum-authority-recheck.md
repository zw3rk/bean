---
type: Report
title: "Splash/Spectrum authority recheck"
---

# Splash/Spectrum authority recheck

Date: 2026-06-29

## Result

Keep Splash/Spectrum public coverage blocked.

Public primary sources advanced the live-state notes but did not close the source-to-deployed
blocker. The same unresolved pool credentials remain live, stable operation refs still look like a
mainnet/preprod settings bug, order refs are clearer, beacon evidence remains inconclusive, and no
consumed-order transaction/context vector is archived yet.

## Sources checked

- Splash/Spectrum live settings: <https://spectrum.fi/settings.json>
- Splash analytics API:
  <https://analytics.splash.trade/platform-api/v1/pools/overview?verified=true&duplicated=false>
- Koios mainnet and preprod
- Splash core: <https://github.com/splashprotocol/splash-core>
- Splash/Spectrum SDK: <https://github.com/splashprotocol/protocol-sdk>
- Spectrum legacy contracts: <https://github.com/spectrum-finance/cardano-dex-contracts>

Source heads still matched the pinned research docs:

| Source | Revision |
|---|---|
| `splashprotocol/splash-core` | `f10d67840c62ef302cba1984c99ccc726a6456ae` |
| `splashprotocol/protocol-sdk` | `ebc01e8871284c6ac450c35e8d5e3bcab7d5fb56` |
| `spectrum-finance/cardano-dex-contracts` | `c25c8ab7daf52871d29efd00d3dac236cc9d6a36` |

`settings.json` was unchanged: ETag `W/"6a0df729-14b31"`, SHA-256
`c1368ac76db49a769626ec6f9d9029f6d1f651c3f344266da5950c12d400b64c`.

## Live unresolved families

Splash API still reported 1,217 rows with the same family counts. Koios confirmed the current
unresolved-family rows are unspent with inline datums.

| Family | Live credential | Current status |
|---|---|---|
| `cfmm:v2` | `6b9c456aa650cb808a9ab54326e039d5235ed69f069c9664a8fe5b69` | 76 rows; local sample `2ae608...5999#2` still current; no source-archive authority hit. |
| `cfmm:v4` | `f002facfd69d51b63e7046c6d40349b0b17c8dd775ee415c66af3ccc` | 56 rows; local sample `d67a...0352#1` still current; only source hit is test `fakePoolHashValue`, not authority. |
| `stable:v1` | `5d3df99fcfbbf282bd76a3d76a2e30bdd22e61c56f1462447938933b` | 1 row; previous local sample `ad485...15a5#0` is now spent; current ref `700a02d18880b5f24d340740c812fa2d99d934f8067d67f33ce1c30732ea9430#0`. |
| `weighted:v1` | `cced077b21e5898610d411e174b8a7eca61669f8347ab04624fcfe4f` | 9 rows; local sample `526681...f467#0` still current; no source authority hit. |
| `weighted:v1` | `f60fd1e70f4b9dfc09cdde8d7f7f1277de2694c82a516d7d3cc9e03e` | 26 rows; previous local sample `6b6e...2584#1` is now spent; current seen ref `e62694fbb2b80a373caa6f9526b35a115a7cfb3059bec73b9253aa85a8f974da#0`; source hits are parser/spec fixtures only. |

The generated stable hash `eb216...54ce` still does not match the live `stable:v1` credential.

## Stable operations

Stable operation refs remain blocked:

- mainnet `depositStable` `763ae98e8832e614173da19e360b8763a45a6b554edd5ac9690a95631fdd4250#0`
  remains unresolved, with `tx_status.num_confirmations=null`;
- mainnet `redeemStable` `763ae98e8832e614173da19e360b8763a45a6b554edd5ac9690a95631fdd4250#1`
  remains unresolved;
- preprod resolves the same refs and matches `3771abe5...d275` and `4e7acc95...825f`.

Treat this as a mainnet/preprod settings bug until corrected mainnet refs or another primary source
exists.

## Orders and beacon

Settings plus Koios confirmed live reference-script hashes for:

- `spotOrder=dbe7...809b`
- `spotOrderV2=2025...0106`
- `spotOrderV3=464e...ff02`
- `snekfunOrder=9e94...ca09`
- `snekfunOrderV2=d914...2c96`

`splash-core/config.json` also maps `snekfunOrder=9e94...ca09` to
`75f04884...352d#0`; `protocol-sdk/SPOT_ORDER_DOCUMENTATION.md` names
`spotOrderV3=464e...ff02`.

Generated artifacts still list `beacon.beacon=95c393d81a8c0bf94ea6226b2da4193a08bf71c1c6afb3c14e01ae58`
and `limit_order.limit_order=ba7d2c5a39720d3e42e45cef60f0aea321bea0ead46f72d38552b67d`, but
settings has no beacon policy. Koios policy queries for `95c393...ae58` returned zero assets/mints,
and `95c393...ae58.01` returned no asset info.

## Remaining gates

- No public source/generated artifact maps `cfmm:v2`, `cfmm:v4`, `stable:v1`, or either
  `weighted:v1` credential to deployed source.
- No corrected mainnet stable operation refs.
- No authoritative beacon deployment evidence.
- No archived consumed-order transaction/context vector.

Next operator action:

```sh
nix develop --accept-flake-config -c gradle --no-daemon :bean-index:splashSpectrumConsumedOrderAudit \
  -PsplashSpectrumConsumedOrderAuditArgs="--off-heap-index=<MAINNET_OFF_HEAP_INDEX> --out=lode/reports/<DATE>-splash-spectrum-consumed-orders.json --require-spent-order --require-consumed-tx --require-before-pool-context --require-after-pool-context"
```

In parallel, request an official Splash/Spectrum deployed-contract manifest mapping the exact live
credentials, corrected mainnet stable refs, order validators, and beacon policy to repo commit,
artifact path, validator name, script hash, and mainnet reference UTxO.
