---
type: Report
title: "DEX source-authority recheck"
---

# DEX source-authority recheck

Date: 2026-06-29

## Result

No new public DEX coverage is authorized by this pass.

The recheck archives current primary-source snapshots for Splash/Spectrum and VyFinance under
[`source-authority-recheck-20260629T144500Z/`](source-authority-recheck-20260629T144500Z/). The
artifacts refresh evidence for the existing blockers, update two stale local Splash/Spectrum locator
refs, and keep both Splash/Spectrum and VyFinance public registration blocked.

## Archived sources

Source URL inventory:
[`source-urls.txt`](source-authority-recheck-20260629T144500Z/source-urls.txt)

Splash/Spectrum artifacts:

- `splashprotocol/splash-core` head:
  `f10d67840c62ef302cba1984c99ccc726a6456ae`
- `splashprotocol/protocol-sdk` head:
  `ebc01e8871284c6ac450c35e8d5e3bcab7d5fb56`
- `spectrum-finance/cardano-dex-contracts` head:
  `c25c8ab7daf52871d29efd00d3dac236cc9d6a36`
- `spectrum.fi/settings.json` ETag: `W/"6a0df729-14b31"`
- `spectrum.fi/settings.json` SHA-256:
  `c1368ac76db49a769626ec6f9d9029f6d1f651c3f344266da5950c12d400b64c`
- Splash pools overview SHA-256:
  `4d7814eb48b4023b8005e0b0915850d67587475c2cbd290c3eb736f67584accc`

Splash API family counts from
[`splash-pools-overview-summary.json`](source-authority-recheck-20260629T144500Z/splash-pools-overview-summary.json):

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

VyFinance artifacts:

- Official GitHub org response listed seven public repositories:
  `cardano-token-registry`, `policyIDs`, `DefiLlama-Adapters`, `metadata-registry-testnet`,
  `cardano-contracts-registry`, `market-cap`, and `minswap-tokens`.
- None of the listed VyFinance repositories were non-forks in the archived GitHub response.
- `VYFI/cardano-contracts-registry` tree SHA:
  `5daae2ebd878ec90e48f4ddb51bf519a958acf60`; the archived tree contains `LICENSE`,
  `README.md`, `projects`, and `projects/minswap.json`.
- App static version: `1.0.159`, `dateUpdated=2025-11-07T50:40:24.220Z`.
- `/lp` summary: 307 rows, 307 unique pool validator UTxO addresses, and 307 unique order validator
  UTxO addresses.
- `/lp` response SHA-256:
  `9ee90a30d530925bd5cc09e037f884aac43673cb844a27f27cbbde4e2c5f2a30`
- VyFinance DEX doc SHA-256:
  `7b988a00f922aedc765b2d8e5f8121504c9ba0bd6cc53a4b9036ae6486ff09df`

## Splash/Spectrum decision

Splash/Spectrum remains source-authority blocked.

The source heads and settings hash still match the earlier pinned research state, but the unresolved
live credentials still lack a primary deployed-contract mapping:

| Family | Credential | Current blocker |
|---|---|---|
| `cfmm:v2` | `6b9c456aa650cb808a9ab54326e039d5235ed69f069c9664a8fe5b69` | No source/generated artifact maps this deployed hash to commit, artifact path, validator name, script hash, and mainnet ref UTxO. |
| `cfmm:v4` | `f002facfd69d51b63e7046c6d40349b0b17c8dd775ee415c66af3ccc` | The only local source hit remains test data, not deployment authority. |
| `stable:v1` | `5d3df99fcfbbf282bd76a3d76a2e30bdd22e61c56f1462447938933b` | Generated stable hash still does not match the live credential; stable operation refs still look like mainnet/preprod settings leakage. |
| `weighted:v1` | `cced077b21e5898610d411e174b8a7eca61669f8347ab04624fcfe4f` | No source-authority hit. |
| `weighted:v1` | `f60fd1e70f4b9dfc09cdde8d7f7f1277de2694c82a516d7d3cc9e03e` | Parser/spec fixture hits are not deployment authority. |

Local locator refresh:

- `stable:v1` sample ref refreshed from spent
  `ad4852648b04b46b9273590d54ea347b84bc5b34446e3ad12160f127822715a5#0` to current
  `700a02d18880b5f24d340740c812fa2d99d934f8067d67f33ce1c30732ea9430#0`.
- Second `weighted:v1` sample ref refreshed from spent
  `6b6e4197c3dfe2c1f4af318671c2d647d9241ba8e54a5bea3552d395e44f2584#1` to current
  `e62694fbb2b80a373caa6f9526b35a115a7cfb3059bec73b9253aa85a8f974da#0`.

The refreshed refs are locator seeds only. They do not resolve the source-authority blocker, register
Splash/Spectrum in `DexRegistry.mainnet()`, or claim `/v1/dex/coverage`.

## VyFinance decision

VyFinance remains source-authority blocked.

The archived docs, GitHub, app-version, contracts-registry, and `/lp` artifacts still do not provide
any of the required authority inputs:

- public contract source plus reproducible deployed hashes;
- audit appendix or official list containing deployed validator/policy hashes;
- official static deployed-hash manifest;
- signed operator manifest.

The `/lp` rows remain useful provisional locator evidence, but mutable app/API-observed identifiers
are not enough to add `Dex.VYFINANCE`, register decoders, or claim public coverage.

## Next actions

- Request an official Splash/Spectrum deployed-contract manifest mapping the exact live credentials,
  corrected mainnet stable refs, order validators, and beacon policy to repo commit, artifact path,
  validator name, script hash, and mainnet reference UTxO.
- Request a VyFinance primary deployed-contract/source/hash artifact or signed operator manifest.
- When a complete mainnet index is available, run the Splash/Spectrum consumed-order audit with the
  fail-closed `--require-*` gates already documented in the parallel backlog plan.
- Keep all provisional Splash/Spectrum and VyFinance fixture seeds local-only until the above evidence
  exists and production route evidence is archived.
