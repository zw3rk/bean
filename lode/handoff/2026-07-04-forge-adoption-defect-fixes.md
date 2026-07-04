---
type: Handoff
title: "Forge adoption defect fixes handoff"
date: 2026-07-04
status: Implementation partial; producer correctness pending
---

# Forge adoption defect fixes handoff

## Landing state

Implementation was completed in a separate worktree/branch:

- worktree: `/Users/angerman/Projects/iohk/bean-fad-fixes`
- branch: `fix/forge-adoption-defects`
- base in this worktree: `2c1d913cc docs(forge): catalogue relay adoption defects`
- amended catalogue source reconciled from: `5306f3e30 docs(forge): deepen adoption defect catalogue`

Commits on top of the catalogue:

1. `ca930c7de relay: verify fetched blocks before serving`
2. `0c5502ce1 network: harden mux liveness and tx submission`
3. `1af9cbffd relay: enforce relay-auth certificate policy`
4. `a4e37c5cb producer: track led-slot outcomes and diffusion pulls`
5. `188ea6098 ops: add forge adoption evidence gates`
6. `455a707f8 docs: record forge adoption defect fixes`

## Read-first links

1. [Original catalogue](../reports/2026-07-04-forge-adoption-defect-catalogue.md)
2. [Fix status report](../reports/2026-07-04-forge-adoption-defect-fixes.md)
3. [Forge adoption operational gates](../runbooks/forge-adoption-ops-gates.md)
4. [Relay auth keygen runbook](../runbooks/relay-auth-keygen.md)
5. [Adoption latency plan](../plan/adoption-latency.md)

## Accepted state

- FAD-01/02/03/04 correctness foundation is fixed with regression tests.
- FAD-05/06/07/12/13 security/liveness package is fixed with regression tests.
- FAD-08 preview rolls to tip-delivery ranking by default with an env rollback; preprod remains gated.
- FAD-09 writes `led-slot-outcomes-<network>.csv` rows and JFR leadership reasons for observable led
  outcomes; the final per-led-slot adoption ledger is not implemented yet.
- FAD-16 backfills early pulls, records total pull counts beyond the first ten timing samples, and
  observes optimized `blockRange` serves per decoded block.
- FAD-10/11/14/15 are reclassified as operational gates with concrete scripts/runbook evidence, but
  still require live reach/topology/memory/resource evidence before production claims.
- FAD-17/18/19/20 remain open producer correctness/security work.

## Blockers / pickup points

Production evidence is still required for operational FADs:

- Run `scripts/relay-reach-sample.sh` on schedule and require `scripts/forge-adoption-ops-gate.sh`
  to pass before claiming relay reach is adequate.
- Run `scripts/darwin2-resource-sample.sh` on schedule and require the same gate before changing
  spin windows, co-hosting, or forge-veto enforcement.
- For Leios Fly producer fan-out, set `LEIOS_MODE=producer-fanout` and override
  `LEIOS_UPSTREAM_HOST/PORT`; capture startup logs and a health sample proving the relay follows the
  bean producer tip.
- Keep `--forge-veto monitor` until tip-delivery rollout evidence exists; do not enforce from the
  old wall-clock gap alone.

Producer correctness implementation remains:

1. FAD-17: retain `maxBlockBodySize` / `maxBlockExUnits`, pack the mempool before forge, and drain only
   packed transactions.
2. FAD-18: resolve enacted protocol major from live pparams at forge time, not once at producer start.
3. FAD-20: upgrade snapshot-less producer mempools to full validation, or force empty/local-trusted
   forge input until UTxO and pparams are available.
4. FAD-19: fail closed for public-network snapshot trust unless an explicit dev/test override is active
   and recorded.

## Verification

The existing branch recorded focused Gradle suites in the fix status report. Re-run the relevant suites
after each new producer slice; do not rely on the old branch record after changing shared pparams,
forge, or mempool code.

Additional shell checks passed:

```bash
sh -n scripts/forge-adoption-ops-gate.sh
sh -n cloud/relay-fly/entrypoint-leios.sh
```

`scripts/forge-adoption-ops-gate.sh` was exercised against synthetic passing and failing CSV inputs.

## Next safe move

Implement FAD-17 first with red/green tests: block-limit decoding, deterministic block packing,
packed-only mempool drain, and bounded body-size/ex-unit telemetry. Then run `bash scripts/lode-index.sh`
and `bash scripts/lode-index.sh --check` after updating the report/handoff.
