---
type: Research
title: "VyFinance - decoder research checklist"
---

# VyFinance - decoder research checklist

Reference for the open VyFinance decoder cycle in
[bean-cnt-dex-analytics.md](../../plan/bean-cnt-dex-analytics.md). This protocol is blocked on
primary deployed contract identifiers.

## Primary sources checked

- VyFinance docs: <https://docs.vyfi.io/>
- VyFinance DEX docs: <https://docs.vyfi.io/vy-finance-products/dex>
- Official GitHub org searched by the explorer: <https://github.com/vyfi>
- Official app: <https://app.vyfi.io/>
- Official static version: <https://app-vyfi-static.s3.amazonaws.com/version.json>
- Official API base observed from the app: <https://api-v3.vyfi.io>
- Official-source pass:
  [VyFinance official-source pass](../../reports/2026-06-28-vyfinance-official-source-pass.md)
- Official-source recheck:
  [VyFinance official-source recheck](../../reports/2026-06-29-vyfinance-official-source-recheck.md)
- Parallel authority recheck:
  [VyFinance authority recheck](../../reports/2026-06-29-vyfinance-authority-recheck.md)

The docs confirm DEX/AMM/LP behavior, but the completed read-only research pass did not find a
public primary contract repository or deployed hash list under the official GitHub org. Do not
register VyFinance from secondary/app-observed identifiers alone.

2026-06-28 official-source pass:

- The official audit report references audited source commit
  `fa5e24e095c6559a179b27c1e55a2118560ad189`, but no deployed hash appendix was found.
- The visible official GitHub org did not expose a VyFinance on-chain source repo suitable for
  registration. `VYFI/cardano-contracts-registry` was checked as a fork and only exposed a Minswap
  registry file.
- App static version `1.0.159` was observed.
- Official `/lp` returned 307 pools with 307 unique pool addresses and 307 unique order addresses,
  implying a parameterized per-pool script surface.
- ADA/VYFI sample from the official API:
  - pool address
    `addr1z9es6px68rlmwatqwg6qxwqf3szyz0n4lm0m2e5j38nu0062a6yhtrq8a4cxg2trrtzddev7v974nafzmx4xaegv2ngqky7khv`
  - pool credential `730d04da38ffb7756072340338098c04413e75fedfb5669289e7c7bf`
  - order address `addr1wy6z9sfat2t7drl8yhfaws9hl9ktx90rk3xs8g479zrrh6cqv5m2x`
  - order credential `3422c13d5a97e68fe725d3d740b7f96cb315e3b44d03a2be28863beb`
  - both script hashes were reported as live `plutusV1` by the official Blockfrost proxy.
- Use official API rows only for provisional golden-vector discovery until a static/signed deployed
  hash list or source/build artifact exists.

2026-06-29 official-source recheck:

- The official GitBook docs answer for validator hashes/source/manifests explicitly reported that the
  docs do not publish Cardano DEX validator hashes or deployed script manifests, and only link to the
  GitHub organization rather than a DEX validator/script repository.
- The official GitHub org API still exposed only seven public fork repositories and no VyFinance
  Cardano DEX contract source repository.
- `VYFI/cardano-contracts-registry` still contained only `LICENSE`, `README.md`, `projects/`, and
  `projects/minswap.json`.
- App static version remained `1.0.159`.
- Official `/lp` still returned 307 live rows with 307 unique pool validator UTxO addresses and 307
  unique order validator UTxO addresses. The current first API row was ADA/USDA rather than the
  previous ADA/VYFI sample, reinforcing that the API is mutable fixture-discovery evidence only.

2026-06-29 provisional fixture seed:

- [VyFinance provisional fixture seed](../../reports/2026-06-29-vyfinance-provisional-fixture-seed.md)
  pins one local-only ADA/VYFI pool/order seed under
  `bean-index/src/test/resources/dex/vyfinance/provisional/`.
- `VyFinanceFixtureSeedTest` verifies bech32-derived payment credentials, datum hashes, top-level
  datum shapes, API/ledger provenance fields, value assets, explicit non-authoritative flags, and
  `DexRegistry.mainnet()` absence.
- This closes only the local provisional seed task. It does not close primary deployed-source/hash
  authority, broader golden vectors, decoder implementation, registration, backfill, or public
  coverage.

2026-06-29 parallel authority recheck:

- [VyFinance authority recheck](../../reports/2026-06-29-vyfinance-authority-recheck.md) searched the
  public docs, docs Q&A answer, GitHub org API, `VYFI/cardano-contracts-registry`, app version,
  `/lp`, audit PDF, and audit announcement again.
- The audit still names commit `fa5e24e095c6559a179b27c1e55a2118560ad189` without a deployed hash
  appendix; no contract source repo, reproducible hash manifest, official static hash list, or signed
  operator manifest was found.
- Existing ADA/VYFI provisional locators and the newer ADA/USDA provisional locator still matched
  live API/ledger observations, but remain mutable discovery evidence only.
- Keep `Dex.VYFINANCE`, decoder registration, ClickHouse rows, and public coverage blocked.

2026-06-30 source-authority refresh:

- [DEX source-authority refresh - 2026-06-30](../../reports/2026-06-30-source-authority-refresh.md)
  refreshed the public docs, GitHub org API, `VYFI/cardano-contracts-registry`, app version, and
  `/lp` artifacts.
- The GitHub org still lists only fork repositories, `cardano-contracts-registry` still contains only
  a Minswap registry file, the app version and `/lp` row counts are unchanged, and the docs keyword
  scan still exposes no deployed validator/source/hash manifest authority.
- Keep `Dex.VYFINANCE`, decoder registration, ClickHouse rows, and public coverage blocked.

## Identifiers still required

Before implementation, obtain one of:

- primary contract source
- audit appendix with deployed hashes
- official deployed validator/policy hash list
- signed/operator-provided source record that can be recorded in lode

Then identify:

- pool script credentials
- pool identity NFT policy
- LP token policy/name convention
- swap/order/batcher scripts
- add/remove liquidity scripts
- Layer 2 Liquidity Pool scripts, if they are live DEX surfaces
- fee/BAR/treasury/vault policies
- version boundaries

## Golden vectors needed

- ADA/token pool and token/token pool if supported.
- Layer 2 liquidity pool fixture if live.
- Swap old/new pool pair.
- Add/remove liquidity transactions.
- Pending order and cancel order outputs.
- Fee split to BAR/treasury/vault.
- Official app/API comparison row.
- Forged pool token and malformed datum negatives.

## Model gaps

If fee routing to BAR/treasury/vault or Layer 2 liquidity pools are part of the live design, the
current `fee_numerator`/`fee_denominator` and two-reserve pool schema are not enough. Decide scope
and schema before registration or backfill.
