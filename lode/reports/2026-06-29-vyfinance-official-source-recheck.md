---
type: Report
title: "VyFinance official-source recheck"
---

# VyFinance official-source recheck

Date: 2026-06-29

## Result

Keep VyFinance implementation and public registration blocked.

This recheck found no new primary source that ties VyFinance deployed Cardano DEX scripts to a public
contract source repository, reproducible build artifact, deployed validator hash appendix, signed hash
list, or static script manifest.

## Sources checked

- VyFinance docs: <https://docs.vyfi.io/>
- VyFinance DEX docs markdown: <https://docs.vyfi.io/vy-finance-products/dex.md>
- VyFinance GitBook docs answer for validator hashes/source/manifests:
  <https://docs.vyfi.io/vy-finance-products/dex.md?ask=Does%20this%20documentation%20publish%20VyFinance%20Cardano%20DEX%20validator%20hashes%2C%20contract%20source%20repositories%2C%20or%20deployed%20script%20manifests%3F&goal=Verify%20whether%20a%20backend%20DEX%20decoder%20can%20safely%20register%20VyFinance%20from%20primary%20sources>
- Official GitHub org API: <https://api.github.com/orgs/vyfi/repos?per_page=100>
- `VYFI/cardano-contracts-registry` tree:
  <https://api.github.com/repos/VYFI/cardano-contracts-registry/git/trees/master?recursive=1>
- Official app static version: <https://app-vyfi-static.s3.amazonaws.com/version.json>
- Official API live pools: <https://api-v3.vyfi.io/lp>
- Audit PDF URL remained reachable:
  <https://vyfi-docs.s3.amazonaws.com/initial-audit-report.pdf>

## Observations

- The GitBook DEX page describes AMM/liquidity-pool user flows and links to user guides. It does not
  include on-chain validator hashes, script manifests, or a DEX contract source repository.
- The GitBook docs answer explicitly says the docs do not publish Cardano DEX validator hashes or
  deployed script manifests, and that the docs only link a GitHub organization rather than specific DEX
  validator/script repositories.
- The official GitHub organization still exposed seven public repositories through the GitHub API:
  `cardano-token-registry`, `policyIDs`, `DefiLlama-Adapters`, `metadata-registry-testnet`,
  `cardano-contracts-registry`, `market-cap`, and `minswap-tokens`. All seven were forks; none was a
  VyFinance Cardano DEX contract source repo.
- `VYFI/cardano-contracts-registry` `master` remained at
  `5daae2ebd878ec90e48f4ddb51bf519a958acf60`; its tree contained `LICENSE`, `README.md`, `projects/`,
  and `projects/minswap.json` only.
- The app static version was still:

```json
{"version":"1.0.159","dateUpdated":"2025-11-07T50:40:24.220Z"}
```

- `https://api-v3.vyfi.io/lp` returned 307 live pool rows, 307 unique `poolValidatorUtxoAddress`
  values, and 307 unique `orderValidatorUtxoAddress` values. This remains useful only for provisional
  fixture discovery because it is a mutable API surface, not a source/build/deployed-hash authority.
- The first current API row was ADA/USDA:

| Field | Value |
|---|---|
| Pair | `ADA/USDA` |
| Units pair | `lovelace/fe7c786ab321f41c654ef6c1af7b3250a613c24e4213e0425a7ae45655534441` |
| Pool address | `addr1z955fyznplf6hnuf4tgzwkpjqwe8x5yq7n5yrehp3xkypm9ksyd8pn7amnr48geat0yft0uezfunealzy4ghl0cayp4snfzxkj` |
| Order address | `addr1w9wghyyx2kh4uekkvdj2jdfztggfenvt4nh9wnmn5s2gd7ga6tpvc` |
| LP token | `e4b858e5531da1ce3613750503ab1367fb2982320f107489c98402f6-567946695f4144412f555344415f4c50` |

## Decision

Continue to block VyFinance decoder registration and public coverage until one of these becomes
available:

- public contract source plus a reproducible build tying script bytes to deployed hashes;
- audit appendix with deployed hashes;
- signed/static official deployed hash list;
- explicit project policy accepting the mutable official API as authoritative.

The current official API rows can seed future provisional golden-vector discovery only.
