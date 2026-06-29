---
type: Report
title: "VyFinance authority recheck"
---

# VyFinance authority recheck

Date: 2026-06-29

## Result

Keep VyFinance decoder registration and public coverage blocked.

The parallel authority recheck found no public deployed-contract source, reproducible
source-to-script hash manifest, audit appendix with deployed hashes, official static deployed-hash
list, or signed operator manifest. The live app/API still provides useful provisional locator data,
but it remains mutable fixture-discovery evidence rather than source/build authority.

## Sources checked

- VyFinance docs: <https://docs.vyfi.io/>
- VyFinance DEX docs: <https://docs.vyfi.io/vy-finance-products/dex.md>
- VyFinance GitBook docs answer for validator hashes/source/manifests:
  <https://docs.vyfi.io/vy-finance-products/dex.md?ask=Does%20this%20documentation%20publish%20VyFinance%20Cardano%20DEX%20validator%20hashes%2C%20contract%20source%20repositories%2C%20or%20deployed%20script%20manifests%3F&goal=Verify%20whether%20a%20backend%20DEX%20decoder%20can%20safely%20register%20VyFinance%20from%20primary%20sources>
- Official GitHub org API: <https://api.github.com/orgs/vyfi/repos?per_page=100>
- `VYFI/cardano-contracts-registry` tree:
  <https://api.github.com/repos/VYFI/cardano-contracts-registry/git/trees/master?recursive=1>
- Official app static version: <https://app-vyfi-static.s3.amazonaws.com/version.json>
- Official API live pools: <https://api-v3.vyfi.io/lp>
- Audit PDF: <https://vyfi-docs.s3.amazonaws.com/initial-audit-report.pdf>
- Audit announcement: <https://vyfinance.medium.com/initial-audit-report-b58e4bc09756>

## Observations

- The audit PDF names source commit `fa5e24e095c6559a179b27c1e55a2118560ad189`, but does not
  include a deployed hash appendix.
- The official GitHub org still exposes seven public fork repositories and no VyFinance DEX contract
  repository.
- `VYFI/cardano-contracts-registry` tree SHA remained
  `5daae2ebd878ec90e48f4ddb51bf519a958acf60`; the tree still contains only `LICENSE`, `README.md`,
  `projects/`, and `projects/minswap.json`.
- App static version remained `1.0.159`, with `dateUpdated=2025-11-07T50:40:24.220Z`.
- `/lp` still returned 307 rows, 307 unique pool addresses, and 307 unique order addresses.
- The app Blockfrost proxy confirmed the checked pool/order credentials are live `plutusV1` scripts,
  but that ledger metadata does not prove source/build authority.

## Locator checks

ADA/VYFI still matched the existing provisional local seed:

- pool credential `730d04da38ffb7756072340338098c04413e75fedfb5669289e7c7bf`
- order credential `3422c13d5a97e68fe725d3d740b7f96cb315e3b44d03a2be28863beb`
- pool ref `2c823c53163dfe939932943790afcef59c10231b526e7e7c410dccbd50b0a368#0`
- order ref `edbb40be7c60bf2049dc35fae0b7dceb21cc72312ca61466b3909500f8844239#0`

ADA/USDA still matched the newer provisional local locator:

- pool credential `694490530fd3abcf89aad027583203b2735080f4e841e6e189ac40ec`
- order credential `5c8b908655af5e66d66364a935225a109ccd8bacee574f73a41486f9`
- order ref `4e2a14fd28c69e2d162a9f8e32c468fd85d720965f26b4e421f5895ed4b531c1#0`
- order datum hash `21d0f1a3865e28928f96c2a25d4b2eb60a4a6bf154962d048e9f6f82066bc359`

## Decision

Do not add `Dex.VYFINANCE`, decoder registration, public rows, or `/v1/dex/coverage` claims from the
mutable app/API locators. Continue only with local provisional fixture inventory until one
authoritative artifact exists:

- public contract source plus reproducible deployed hashes;
- audit appendix or official list containing deployed validator/policy hashes;
- official static deployed-hash manifest;
- signed operator manifest.
