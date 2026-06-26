---
type: Plan
title: "bean-sentry observatory UI polish"
---

# bean-sentry observatory UI polish

**Status:** UI implemented and tested (2026-06-26); DEX/CNT production data load remains operator-run.  
**Scope:** clarify the public observatory panels without changing the underlying capture or ClickHouse
schemas.

## Todos

- [x] Make the click-to-expand block detail panel wider so the selected block summary and tx details fit.
- [x] Render transaction output values on separate lines: ADA first, then one native asset per `+ amount asset`
  line.
- [x] Shorten long hex-like asset labels with a stable middle elision, e.g. `000de14...7f05752b1`.
- [x] Keep token quantities amount-first (`7,219,555,968,259 NIGHT`) to match ledger value reading order.
- [x] Show mempool `last_seen` as a relative age (`18s ago`, `8m ago`, etc.).
- [x] Make the mempool body column explicit that the panel shows body availability, not raw body contents.
- [x] Add a clearer description for the quarantined UTxO-rule validator panel.
- [x] Align quarantined validator labels and values consistently.
- [x] Rewrite the deep-validator summary to distinguish expected lag/window rejects from genuine rejects.
- [x] Add explicit DEX/CNT empty-state copy that names the operator-run ClickHouse export/load gate.
- [ ] Run the operator production path for DEX/CNT visibility: export/load `dex_pool_state`, `dex_swap`,
  and `cnt_asset` into Box A ClickHouse, then deploy the Cloudflare Worker/static assets.

## Verification

- [x] `nix develop -c make sentry-api-cf-test`
- [x] Branch integration check against `origin/master` and local `master`.
