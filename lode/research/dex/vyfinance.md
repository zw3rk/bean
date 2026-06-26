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

The docs confirm DEX/AMM/LP behavior, but the completed read-only research pass did not find a
public primary contract repository or deployed hash list under the official GitHub org. Do not
register VyFinance from secondary/app-observed identifiers alone.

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
