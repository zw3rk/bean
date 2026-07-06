---
type: Report
title: "Projection foundation operator guard handoff"
date: 2026-07-06
---

# Projection foundation operator guard handoff

This handoff covers the PF-31/PF-61 docs and script-guard slice, plus the current local metadata
export acceptance boundary. It is not evidence that PF-62 staging proof or PF-63 production release
happened.

## Landing state

- Branch: `feat/projection-foundation-remaining`.
- Starting head for this operator-guard slice: `bae544c14dce`.
- Merge/push status: the final goal gate is local fast-forward merge to `master`; no remote push is
  part of this handoff.
- Worktree note: concurrent uncommitted Java, Worker, and schema edits existed before this slice and
  were not reverted or edited by this slice. The owned changes here are runbook, plan, handoff, and
  additive shell guard/test files.
- Operator/staging access: unavailable in this session, so PF-62 and PF-63 remain blocked.

## Read first

1. [Projection foundation reload guard](../runbooks/projection-foundation-reload-guard.md)
2. [Projection foundation plan](../plan/projection-foundation-and-token-metadata.md)
3. [Projection foundation ARD](../ards/2026-07-06-projection-foundation-ard.md)
4. [SundaeSwap V3 DEX backfill](../runbooks/sundae-v3-backfill.md)
5. `scripts/projection-foundation-guard.sh`
6. `scripts/test/projection-foundation-guard-test.sh`

## Accepted state

- Current public `cnt_asset` table metadata claims remain CIP-26-only. Local code can export opt-in
  merged metadata rows to `sentry.cnt_asset_metadata`, and the follow-up Worker slice has bounded
  CNT routes for those rows. CIP-25/CIP-68 public sentry metadata remains blocked until metadata rows
  are staged in operator ClickHouse, the Worker change is deployed, and staging/public smoke proof
  exists.
- Raw CNT exporter degraded output remains distinct from production reload behavior. Degraded output
  may be used for local diagnosis; public reloads go through `scripts/cip26-cnt-reload.sh` and the
  new projection guard.
- `scripts/projection-foundation-guard.sh` is read-only: it queries ClickHouse and public routes,
  writes an evidence directory, and fails on zero current CNT/DEX counts, CNT/DEX key-coverage
  mismatch, duplicate append-only DEX rows, missing required expanded metadata sources, missing
  `decimals_source` for sources explicitly requiring decimals, route timeout breaches, or empty
  public smoke probes.
- The runbook contains the exact ClickHouse row-count, key-coverage, duplicate-row,
  expanded metadata-source-count, missing-decimals, public-smoke, and route-timing checks operators
  must archive before changing public claims.

## Blockers and pickup points

- PF-60 projection fixtures are complete in the follow-up branch. The shell fake-endpoint test
  remains separate guard-script coverage, not a replacement for the JSONEachRow/block fixtures.
- PF-62 is blocked until an operator runs the guard against staging ClickHouse or staged production
  tables and archives the output directory under `lode/reports/` or an operator bundle.
- PF-63 is blocked until production routes pass after deployment. Do not mark production release done
  from local script tests.
- CIP-25/CIP-68 metadata publication is blocked until `sentry.cnt_asset_metadata` is staged, the
  Worker change is deployed, and public route evidence exists. Do not pass
  `--require-decimals-source=cip68` until CIP-68 decimals are parsed/exported and tested.

## Verification already run

- `bash scripts/test/projection-foundation-guard-test.sh` passed locally with fake ClickHouse and fake
  public route fixtures.
- `nix develop -c bash scripts/test/projection-foundation-guard-test.sh`
- `shellcheck scripts/projection-foundation-guard.sh scripts/test/projection-foundation-guard-test.sh`
- `bash scripts/lode-index.sh`
- `bash scripts/lode-index.sh --check`
- `bash scripts/lode-check.sh`
- `nix develop -c make docs-check NIX=`
- `nix develop -c make shellcheck-check NIX=`

## Next safe move

When operator access is available, run `scripts/projection-foundation-guard.sh` against staging with
`--metadata-table=sentry.cnt_asset_metadata` and the exact source options for the claim being made,
archive the evidence directory, and only then update PF-62/PF-63 accepted state.
