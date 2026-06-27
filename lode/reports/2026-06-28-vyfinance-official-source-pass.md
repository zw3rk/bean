---
type: Report
title: "VyFinance official-source pass"
---

# VyFinance official-source pass

Date: 2026-06-28

## Result

Keep VyFinance implementation and public registration blocked.

The official docs, audit, app, and API expose useful live data for future golden-vector collection,
but they do not provide a public contract source repository, reproducible build artifact, deployed
hash appendix, signed hash list, or static versioned script manifest tying deployed scripts to the
audited source commit.

## Sources checked

- VyFinance docs: <https://docs.vyfi.io/>
- VyFinance DEX docs: <https://docs.vyfi.io/vy-finance-products/dex>
- Audit PDF: <https://vyfi-docs.s3.amazonaws.com/initial-audit-report.pdf>
- Official audit announcement:
  <https://vyfinance.medium.com/initial-audit-report-b58e4bc09756>
- Official GitHub org: <https://github.com/vyfi>
- Official app: <https://app.vyfi.io/>
- Official app static version: <https://app-vyfi-static.s3.amazonaws.com/version.json>
- Official API base observed from the app bundle: <https://api-v3.vyfi.io>

Observed app static version:

```json
{"version":"1.0.159","dateUpdated":"2025-11-07T50:40:24.220Z"}
```

The audit names Obsidian Systems as auditor and references audited source commit
`fa5e24e095c6559a179b27c1e55a2118560ad189`. No deployed validator hash appendix was found in the
audit pass.

The visible official GitHub org did not expose a VyFinance on-chain source repo suitable for
registration. `VYFI/cardano-contracts-registry` was checked as a fork; its `master` head was
`5daae2ebd878ec90e48f4ddb51bf519a958acf60`, and its tree contained only `LICENSE`, `README.md`, and
`projects/minswap.json`.

## Live API evidence

`https://api-v3.vyfi.io/lp` returned 307 pool rows in this pass. Every row had a unique pool address
and a unique order address, so VyFinance appears to use a parameterized per-pool script surface rather
than one global pool/order validator pair.

For ADA/VYFI:

| Field | Value |
|---|---|
| Pair | `lovelace/804f5544c1962a40546827cab750a88404dc7108c0f588b72964754f56594649` |
| Pool address | `addr1z9es6px68rlmwatqwg6qxwqf3szyz0n4lm0m2e5j38nu0062a6yhtrq8a4cxg2trrtzddev7v974nafzmx4xaegv2ngqky7khv` |
| Pool credential | `730d04da38ffb7756072340338098c04413e75fedfb5669289e7c7bf` |
| Order address | `addr1wy6z9sfat2t7drl8yhfaws9hl9ktx90rk3xs8g479zrrh6cqv5m2x` |
| Order credential | `3422c13d5a97e68fe725d3d740b7f96cb315e3b44d03a2be28863beb` |
| LP token | `36babde255ba721444a5c2bf7ea85b0ccbe5452088573d355681e1d9-567946695f4144412f565946495f4c50` |

The official Blockfrost proxy reported both sample scripts as live `plutusV1` scripts:

```json
{"script_hash":"730d04da38ffb7756072340338098c04413e75fedfb5669289e7c7bf","type":"plutusV1","serialised_size":2588}
{"script_hash":"3422c13d5a97e68fe725d3d740b7f96cb315e3b44d03a2be28863beb","type":"plutusV1","serialised_size":2703}
```

Good seed vector from the official API:

- request tx `7a2f9e04448499fd96253ed6eb0c828e0006fe64a6da8805a197a6c77aae19fa`;
- request output index from the API was not populated in this response;
- type `SWAP_B_FOR_A`;
- processed tx field was not populated in this response.

## Decision

Use the official API only for provisional fixture discovery. Do not register VyFinance public
coverage until one of these is available:

- public contract source plus reproducible build tying script bytes to hashes;
- audit appendix with deployed hashes;
- signed/static official deployed hash list;
- explicit project policy accepting the mutable official API as the authority.
