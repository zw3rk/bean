---
type: Handoff
title: "Forge adoption defect fixes handoff"
date: 2026-07-04
status: Implementation complete; production gates pending
---

# Forge adoption defect fixes handoff

## Landing state

Implementation was completed in a separate worktree/branch:

- worktree: `/Users/angerman/Projects/iohk/bean-fad-fixes`
- branch: `fix/forge-adoption-defects`
- base: `89d729dda docs(forge): catalogue relay adoption defects`

Commits on top of the catalogue:

1. `68163a89f relay: verify fetched blocks before serving`
2. `4aff2ec7f network: harden mux liveness and tx submission`
3. `cee244c9c relay: enforce relay-auth certificate policy`
4. `23d3f2ff1 producer: track led-slot outcomes and diffusion pulls`
5. `a1cb126ff ops: add forge adoption evidence gates`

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
- FAD-09 writes `led-slot-outcomes-<network>.csv` rows and JFR leadership reasons for eligible led
  outcomes.
- FAD-16 backfills early pulls, records total pull counts beyond the first ten timing samples, and
  observes optimized `blockRange` serves per decoded block.
- FAD-10/11/14/15 are reclassified as operational gates with concrete scripts/runbook evidence.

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

## Verification

All focused Gradle suites listed in the fix status report passed under `nix develop`.

Additional shell checks passed:

```bash
sh -n scripts/forge-adoption-ops-gate.sh
sh -n cloud/relay-fly/entrypoint-leios.sh
```

`scripts/forge-adoption-ops-gate.sh` was exercised against synthetic passing and failing CSV inputs.

## Next safe move

Run:

```bash
bash scripts/lode-index.sh
bash scripts/lode-index.sh --check
```

Then deploy preview only, collect one epoch of reach/resource/led-slot evidence, and use
`scripts/forge-adoption-ops-gate.sh` plus `led-slot-outcomes-<network>.csv` before rolling preprod or
claiming progress toward 90%+ adoption.
