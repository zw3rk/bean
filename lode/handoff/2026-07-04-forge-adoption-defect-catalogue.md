---
type: Handoff
title: "Forge adoption defect catalogue handoff"
date: 2026-07-04
status: Remediated; operational evidence gates pending
---

# Forge adoption defect catalogue handoff

## Landing state

2026-07-05 update: the catalogue has moved from review-only to a remediated branch with operational
evidence gates still pending.

- current worktree: `/Users/angerman/Projects/iohk/bean-forge-adoption-fixes`
- current branch: `goal/forge-adoption-defects`
- latest verified continuation commits:
  - `38609b85f` / `3d2d85e26` - FAD-21 BlockFetch invalid-range regression and range cap/preflight fix
  - `be58650f1` - FAD-18 public producer protocol-major override guard
  - `8f70faeb2` - FAD-09 led-slot denominator edge-case coverage
  - `cf4819145` - FAD-20 tx diffusion gated on full mempool validation
  - `31503e206` - FAD-11 Leios producer relay-health gate and topology tests
  - `4b9ed74cf` - FAD-14 relay egress/resource byte budgets and resource gate

Primary status is now recorded in:

- `lode/reports/2026-07-04-forge-adoption-defect-catalogue.md`
- `lode/reports/2026-07-04-forge-adoption-defect-fixes.md`

Original review landing state follows for provenance.

Created the review-only catalogue:

- `lode/reports/2026-07-04-forge-adoption-defect-catalogue.md`

No runtime code was changed. The review was done in worktree:

- `/Users/angerman/Projects/iohk/bean-relay-review`
- branch `review/relay-forge-adoption`
- first-pass base `5d5b1f56d docs(forge): WP0 provenance snapshot of the 3 darwin-2 producers`
- follow-up source pass through `89d729dda docs(forge): catalogue relay adoption defects`

## Read-first links

1. `lode/reports/2026-07-04-forge-adoption-defect-catalogue.md`
2. `lode/reports/2026-07-03-relay-sentry-code-security-audit.md`
3. `lode/reports/2026-07-03-relay-4002-backhaul-stall-rca.md`
4. `lode/plan/adoption-latency.md`
5. `lode/plan/relay-outbound-peering.md`
6. `lode/reports/2026-07-03-leios-adoption-session.md`

## Accepted state

- Darwin preview/preprod launch wrapper already uses `--ledger-peers 20 --follow-pipeline-depth 16`,
  relay dial-out, and 25 ms spin.
- Tip-delivery measurement/ranking code exists, but live Darwin config remains `--peer-rank adoption`.
- Producer-relay backhaul keepalive/read-timeout fixes are present in `RelayUpstreamClient` and
  `RelayUpstreamListener`.
- Fly relays have public advertisement, bootstrap outbound peering, PROXY protocol on preview/preprod
  fan-out, disk body store, and a fixed scale script.
- The amended catalogue includes four additional producer-side defects: unbounded block packing
  (FAD-17), fixed protocol-major stamping (FAD-18), fail-open/insecure snapshot trust (FAD-19), and
  snapshot-less relaxed mempool validation (FAD-20).

## Blockers / pickup points

Known implementation blockers from the original review are fixed or converted into explicit operational
gates. Remaining pickup is evidence and rollout discipline:

1. Run `scripts/relay-reach-sample.sh` on schedule and keep `scripts/forge-adoption-ops-gate.sh` green.
2. Run `scripts/relay-resource-sample.sh` on schedule so the gate has fresh Fly relay RSS/HWM evidence.
3. Capture FAD-11 Leios relay-health evidence proving public `:3003` carries the bean producer tip.
4. Keep `--forge-veto monitor` until tip-delivery evidence justifies an enforced threshold.
5. Do not claim 90%+ forge adoption until the per-led-slot ledger and external outcome source agree.

## Verification

Current continuation verification:

- FAD-11 focused/broader tests:
  `RelayProducerHealthGateTest`, `RelayMainTest`, `RelayUpstreamListenerTest`,
  `NodeConfigTest`, `scripts/test/leios-relay-topology-test.sh`,
  `scripts/test/darwin-bean-node-launcher-test.sh`, and `scripts/test/relay-fly-health-test.sh`.
- FAD-14/FAD-21 focused and broader tests:
  `Regression_FAD14_blockfetch_response_byte_budget`,
  `Regression_FAD21_blockfetch_range_preflight_cap`, `BlockFetchServerTest`,
  `RelayTxForwarderTest`, `RelayMainTest`, `scripts/test/forge-adoption-ops-gate-test.sh`,
  and full `:network-protocols:test` plus node-app relay package slice.
- `git diff --check` passed before commits `31503e206` and `4b9ed74cf`.

Original review commands already run before writing the report:

- `make` in the integration tree and this review worktree
- targeted `rg`/`nl` source reads across producer, relay, mux, Leios, Fly config, and LODE reports

After adding this report/handoff, run:

```sh
bash scripts/lode-index.sh
bash scripts/lode-index.sh --check
```

## Next safe move

Run final verification, refresh the LODE index, rebase onto local `master`, and fast-forward merge this
branch into local `master`. After merge, production claims still require fresh gate evidence:
`relay-reach-trend.csv`, `relay-resources.csv`, `darwin2-resources.csv`, forge metrics/loop health, and
per-led-slot adoption ledgers.
