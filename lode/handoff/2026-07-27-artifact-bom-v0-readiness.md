---
type: Report
title: "ARTIFACT-BOM-V0 accepted family readiness — handoff"
date: 2026-07-27
status: accepted
---

# ARTIFACT-BOM-V0 accepted family readiness — handoff

## Landing state

- Branch: `split/artifact-bom-v0-2407350c0`
- Worktree: `/Users/angerman/Projects/iohk/cardano-bean-artifact-bom-v0`
- Base: clean `master` `2407350c0d287f28d754273867aa7609a61a080f`
- Red: `8040bbc30` (`test(architecture): require accepted artifact family`)
- Green: the commit containing this handoff; record its exact SHA in the coordinator before
  integration
- Merge/push: not performed by this package
- Authority: local source/configuration work only; no runtime staging, publication, remote, or
  deployment

## Read first

- [Accepted readiness report](../reports/2026-07-27-artifact-bom-v0-readiness.md)
- [ADR-0041](../decisions/0041-local-three-repository-cut-contracts.md)
- [Original provisional CUT-04 report](../reports/2026-07-26-cut04-local-artifact-production.md)
- [Original CUT-04 handoff](2026-07-26-cut04-local-artifact-production.md)
- `config/architecture/zw3rk-artifact-family.tsv`

## Accepted state

- The table contains exactly 15 accepted coordinates: one platform and 14 libraries.
- The only final-table status is `accepted`; provisional, mixed, and unknown states fail closed.
- `acceptance_basis` replaces the obsolete refresh trigger and is limited to the ADR-0041/R12 basis,
  with LEAN-05 included where it affected the accepted boundary.
- Group, source-derived version, artifact ids, plugins, and platform constraints are statically
  bound to the table.
- Maven Local, composite, dependency substitution, flat-directory, source-control, file, sibling,
  project-platform, snapshot, latest, range, and dynamic fallbacks fail closed.
- Generated provenance and verification require `artifact_family_status=accepted`.
- `node-app` remains forbidden from Maven publication.

## Blockers and pickup points

- `ARTIFACT-BOM-V0` intentionally remains `SOURCE-BLOCKED`; do not edit the boundary-contract row
  until the final producer and cold-consumer proof is reviewed.
- No repository was staged and no runtime tuple or final `CUT_SHA` was produced here.
- The accepted family must be replayed on the final combined source tip if this branch is rebased;
  rerun all static fixtures after conflict resolution.
- Runtime pickup is the existing clean-tree producer path plus both standalone owner consumers.
  Record the actual source SHA/version/ledger tuple outside the source commit so recording it does
  not change the version.

## Verification

- publication checker: PASS, 15 accepted coordinates
- publication fixtures: PASS
- fake-repository staging/evidence fixtures: PASS
- changed-shell Bash syntax: PASS
- `git diff --check`: PASS
- Nix/Gradle/Java/real staging/materialization: intentionally not run

## Next safe move

Review and integrate this source/configuration package. On the final combined clean tip, run the
real producer twice, compare the complete repository ledgers, run both cold standalone consumers,
record the tuple and platform evidence, and only then prepare the separate
`ARTIFACT-BOM-V0` `SOURCE-READY` transition.
