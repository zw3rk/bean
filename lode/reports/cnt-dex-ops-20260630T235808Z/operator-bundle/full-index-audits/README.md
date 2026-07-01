---
type: Report
title: "Full-index audit attempt"
---

# Full-Index Audit Attempt

Run host: `idx.kalxas.com`

Source tree: `/home/angerman/cardano-bean-codex-cnt-dex-20260701T002500Z`

Index: `/srv/bean-index/fg/mainnet-lsm-idx`

## Final Matrix State

| Audit | Status | Artifact | Summary |
| --- | ---: | --- | --- |
| MuesliSwap order-book discovery | `0` | `muesli-orderbook.json` | `486,539` order candidates; `483,027` spent; `3,512` unspent; current redeemer classifier saw `0` `full_match`, `0` `cancel`, and `483,027` malformed redeemers. |
| MuesliSwap AMM one-side deposit discovery | `0` | `muesli-amm-one-side-deposit.json` | `26,456` batch-order candidates; `0` recognized `one_side_deposit`; current parser classified all batch-order datums as malformed. |
| GeniusYield order-book discovery | `0` | `geniusyield-orderbook.json` | `3` configs decoded; `289` reference UTxOs; `0` order candidates for the configured V2 order-spend credential. |
| Splash/Spectrum consumed-order discovery | `124` | `splash-spectrum-consumed-order.json` | Timed out after two hours, leaving partial JSON: `6,000` operation candidates, `5,985` spent, `15` unspent, and `4,764` consumed transactions with before/after pool context. |

The tightened preflight requires each JSON artifact and its companion `*-discovery.status` file to be
present with status `0`. Therefore the full-index lane remains blocked by
`splash-spectrum-consumed-order-discovery.status=124`, even though the partial Splash/Spectrum JSON is
useful RCA input.

Next unblocker: make the Splash/Spectrum consumed-order audit resumable or bounded by slot/family,
rerun until `splash-spectrum-consumed-order-discovery.status=0`, then use the positive before/after
pool-context examples to decide whether to promote an inferred Spectrum/Splash decoder lane.
