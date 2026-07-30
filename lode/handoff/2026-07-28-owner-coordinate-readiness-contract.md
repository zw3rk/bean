---
type: Report
title: "Owner coordinate cold-readiness contract handoff"
date: 2026-07-28
status: implementation-ready; real candidate and terminal proof evidence absent
---

# Owner coordinate cold-readiness contract handoff

## Landing state

- Accepted metadata base: `97d63d36762447b442a77df20f2c6d4f689925bf`.
- Branch/worktree:
  `split/coordinate-readiness-97d63d367` /
  `/Users/angerman/Projects/iohk/cardano-bean-coordinate-readiness-97d63d367`.
- RED/GREEN: `422a2f8` / `dbc683fc6`.
- Real artifact generation, owner review, cold proof, materialization, publication, remote changes,
  and deployment were not performed.
- Authority remains `NOT_D01B_NOT_CUT_AUTHORITY`.

## Read first

- [Owner proof generation/package handoff](2026-07-27-owner-proof-generation-package.md)
- [Owner reviewed-bundle handoff](2026-07-27-owner-root-cold-check-red.md)
- [Idempotent materializer handoff](2026-07-30-idempotent-local-split-materializer.md)
- [Metadata reconciliation handoff](2026-07-28-split-metadata-reconciliation.md)
- `scripts/check-owner-coordinate-conversion.sh`
- `scripts/test/owner-coordinate-readiness-test.sh`

## Historical implementation state

This package introduced a checker for the exact 51-row cross-owner coordinate contract: 30
Bitgongjakso and 21 Kalxas edges, exact zw3rk artifact-family coordinates, strict byte order, exact
discovered owner frontier, committed helper calls, and one atomic source status:
`CONVERTED_DUAL_CONTEXT_PENDING_COLD_PROOF`. Source rows may not claim terminal proof.

It also introduced transition and terminal-closure schemas that depended on the now-removed local
acceptance-bundle and durable transaction design. Those schemas and their fixture results are
retained only as historical implementation facts. They are not an acceptance predicate for the
current split, and the fresh-output materializer does not consume them.

The still-useful part is the exact coordinate inventory and validation of owner, CUT, version, and
bundle-manifest identity. Evidence generation remains serialized after source closure; it cannot
convert pending source rows or waive strict R12.

## Current pickup point

`config/architecture/owner-root-coordinate-conversion.tsv` still has 51 pending rows and the
shared-placement catalog still carries its legacy blocked gate. CUT-03B must resolve those source
rows and revise or retire the obsolete transition/closure gate as source work. Do not attempt to
satisfy it by manufacturing transition, acceptance, archive, or terminal-status files.

## Verification

- `bash scripts/test/owner-coordinate-readiness-test.sh` — historical PASS for pending rows and the
  superseded transition/terminal schemas; this is not current split acceptance.
- `bash scripts/test/owner-root-templates-test.sh` — PASS.
- `bash scripts/test/shared-path-placement-test.sh` — PASS.
- `bash scripts/check-owner-coordinate-conversion.sh` — PASS, pending status only.
- `bash scripts/check-owner-root-templates.sh` — PASS, pending status only.
- `bash scripts/check-shared-path-placement.sh` — historical PASS with the coordinate row blocked.
- Bash syntax and `git diff --check` — PASS.
- No Nix, Gradle, Java, formatter, network, publication, materialization, or deployment command ran.

## Next safe move

Resume CUT-03B at the 51-row coordinate source inventory alongside the strict R12 closure. Replace
the obsolete evidence-gated transition with a source-closed predicate before freezing the CUT.
Only after that exact source is green should the artifact and owner proof bundles be generated.
