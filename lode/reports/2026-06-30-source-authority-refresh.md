---
type: Report
title: "DEX source-authority refresh - 2026-06-30"
---

# DEX source-authority refresh - 2026-06-30

Date: 2026-06-30 KST / 2026-06-29 UTC

## Result

No new public DEX coverage is authorized by this pass.

The refreshed no-secret source snapshots are archived under:

- [`source-authority-recheck-20260629T175549Z/`](source-authority-recheck-20260629T175549Z/)
- [`source-authority-recheck-20260629T210000Z/`](source-authority-recheck-20260629T210000Z/)

They keep Splash/Spectrum and VyFinance blocked on primary deployed-source/hash authority or signed
operator evidence.

This is a source-evidence refresh only. It does not register protocols, backfill ClickHouse, update
`/v1/dex/coverage`, or close any production route/UI evidence gate.

## Evidence command

The latest bundle was produced with the reusable no-secret wrapper:

```sh
bash scripts/source-authority-recheck.sh --run-id=20260629T210000Z
```

## Splash/Spectrum

The repo heads and live settings remain unchanged from the previous authority report:

- `splashprotocol/splash-core` `main`:
  `f10d67840c62ef302cba1984c99ccc726a6456ae`
- `splashprotocol/protocol-sdk` `main`:
  `ebc01e8871284c6ac450c35e8d5e3bcab7d5fb56`
- `spectrum-finance/cardano-dex-contracts` `master`:
  `c25c8ab7daf52871d29efd00d3dac236cc9d6a36`
- `spectrum.fi/settings.json` ETag: `W/"6a0df729-14b31"`
- `spectrum.fi/settings.json` SHA-256:
  `c1368ac76db49a769626ec6f9d9029f6d1f651c3f344266da5950c12d400b64c`

The Splash pools overview response hash changed, but the decoded family counts stayed the same:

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

Because the primary source heads and settings are unchanged, the unresolved deployed-credential
blockers from the previous report remain in force for `cfmm:v2`, `cfmm:v4`, `stable:v1`, both
`weighted:v1` credentials, stable refs, beacon evidence, and consumed-order context.

## VyFinance

The public-source blockers also remain unchanged:

- Official GitHub org response still lists seven public repositories, all forks:
  `cardano-token-registry`, `policyIDs`, `DefiLlama-Adapters`, `metadata-registry-testnet`,
  `cardano-contracts-registry`, `market-cap`, and `minswap-tokens`.
- `VYFI/cardano-contracts-registry` tree SHA remains
  `5daae2ebd878ec90e48f4ddb51bf519a958acf60`, with `LICENSE`, `README.md`, `projects`, and
  `projects/minswap.json`.
- App static version remains `1.0.159`, with `dateUpdated=2025-11-07T50:40:24.220Z`.
- `/lp` remains 307 rows with 307 unique pool validator UTxO addresses and 307 unique order validator
  UTxO addresses.
- `/lp` SHA-256 remains
  `9ee90a30d530925bd5cc09e037f884aac43673cb844a27f27cbbde4e2c5f2a30`.

The VyFinance DEX docs response SHA changed, but the archived keyword scan for authority terms found
only generic `contract` and `source` mentions. It did not expose validator hashes, deployed script
manifests, contract source repositories, audit hash appendices, or policy lists.

## Latest script-generated recheck

The later `20260629T210000Z` run used `scripts/source-authority-recheck.sh` and found no authority
change that would unblock public coverage.

- Splash/Spectrum repo heads remain:
  `f10d67840c62ef302cba1984c99ccc726a6456ae`,
  `ebc01e8871284c6ac450c35e8d5e3bcab7d5fb56`, and
  `c25c8ab7daf52871d29efd00d3dac236cc9d6a36`.
- `spectrum.fi/settings.json` SHA-256 remains
  `c1368ac76db49a769626ec6f9d9029f6d1f651c3f344266da5950c12d400b64c`, with 20 operation-like
  entries.
- The Splash pools overview response SHA changed to
  `5382be70f2e45c26937d721534e26501e0d8e3c178d78bc9442be7864601b356`, but decoded family counts
  stayed unchanged: 1,217 rows across `cfmm:v1`, `cfmm:v2`, `cfmm:v4`, `cfmm:v5`, `cfmm:v6`,
  `stable:v1`, `weighted:v1`, and `weighted:v2`.
- The VyFinance public GitHub org still has no non-fork deployed-contract source repo, the
  `VYFI/cardano-contracts-registry` tree SHA remains
  `5daae2ebd878ec90e48f4ddb51bf519a958acf60`, `/lp` remains 307 rows, and the docs keyword scan still
  finds only generic `contract`/`source` mentions.

## Decision

Keep Splash/Spectrum and VyFinance out of public coverage.

Splash/Spectrum still needs primary source-to-deployed-script closure for unresolved live families,
corrected mainnet stable refs or explicit exclusion, beacon/order boundaries, and consumed-order
context vectors. VyFinance still needs one durable authority artifact: public contract source with
reproducible deployed hashes, an audit appendix/hash list, an official static deployed-hash manifest,
or a signed operator manifest.

Existing local fixtures remain provisional/local-only until those gates close and production public
route evidence is archived.
