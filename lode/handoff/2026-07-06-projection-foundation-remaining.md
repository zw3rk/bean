---
type: Report
title: "Projection foundation remaining work handoff"
date: 2026-07-06
---

# Projection foundation remaining work handoff

This handoff records the accepted local state for the remaining projection-foundation goal. It is not
staging or production evidence.

## Landing State

- Branch: `feat/projection-foundation-remaining`.
- Baseline: local `master` already contained `9516535a0`.
- Final local gate: rebase on the most recent local `master`, then fast-forward merge into local
  `master`; do not push unless explicitly instructed.
- Operator access: unavailable in this session, so PF-62/PF-63 remain blocked on external evidence.

## Read First

1. [Projection foundation ARD](../ards/2026-07-06-projection-foundation-ard.md)
2. [Projection foundation plan](../plan/projection-foundation-and-token-metadata.md)
3. [Projection foundation reload guard](../runbooks/projection-foundation-reload-guard.md)
4. [Projection foundation operator guard handoff](2026-07-06-projection-foundation-operator-guard.md)
5. `scripts/projection-foundation-guard.sh`

## Accepted Local State

- Projection runners exist as small wrappers around the existing
  `BlockProjector`/`QueryIndex` fold: `BlockFoldProjection`, `SnapshotProjection`,
  `RollbackSupport`, `RollbackPolicy`, and `ProjectionRunners`.
- DEX live/export logic shares `DexBlockStep`; export is wrapped as `DexBlockFoldProjection`.
  Context-only DEX behavior remains context-only, context decoders remain fail-closed, and this work
  does not claim new DEX protocol coverage.
- CNT asset export is represented as `CntAssetSnapshotProjection` while preserving QueryIndex and
  off-heap snapshot sources, holder-count work-dir cleanup, raw degraded export behavior, and the
  existing public `cnt_asset` row shape.
- Token metadata uses a flat merged `sentry.cnt_asset_metadata` row keyed by
  `(network, policy_id, asset_name)`, with compact source tags and per-field provenance columns.
  `CntDexExportMain --token-metadata` writes local metadata JSONEachRow output.
- CIP-25 export uses the from-genesis `AssetMetadataProjection` fold and includes mint slot, block,
  and tx provenance when that fold is available.
- CIP-68 export resolves current reference NFT UTxOs and includes reference tx/index provenance for
  parsed common fields. CIP-68 decimals are intentionally not claimed.
- Worker presentation adds compact provenance/missing-data affordances when rows already carry
  source fields, and tests guard against broad metadata scans. Public routes do not yet join
  `sentry.cnt_asset_metadata`.
- Public `cnt_asset` metadata claims remain CIP-26-only until staged metadata rows, a bounded Worker
  route/view, and public smoke evidence exist.

## Blockers And Pickup Points

- PF-50 table-backed `/v1/cnt/tokens` and `/v1/cnt/token` enrichment is still open. The current
  Worker slice adds affordances and guard tests, not the metadata-table join.
- PF-60 deterministic JSONEachRow golden fixtures are still open. Unit tests cover behavior, but
  there is not yet a reusable projection fixture corpus.
- PF-62 staging proof is blocked until an operator runs the guard against staging ClickHouse or
  staged production tables and archives the output.
- PF-63 production release is blocked until production public routes pass after deployment.

## Verification

Local verification run in this session:

- `nix develop -c gradle :bean-index:test` passed in an isolated rerun.
- Focused projection/CNT/DEX/metadata Java tests passed after the first full-suite run exposed a
  load-sensitive `ConcurrentReadBenchmark` failure while other suites were running concurrently.
- `make sentry-api-cf-test` passed: 358 tests, 334 passed, 24 skipped.
- `bash scripts/test/projection-foundation-guard-test.sh` passed.
- `nix develop -c bash scripts/test/projection-foundation-guard-test.sh` passed.
- `make shellcheck-check` passed.
- `bash scripts/lode-index.sh` passed.
- `bash scripts/lode-index.sh --check` passed.
- `make docs-check` passed.
- `git diff --check` passed.

## Next Safe Move

With operator access, stage `cnt_asset_metadata.jsonl` into `sentry.cnt_asset_metadata`, run
`scripts/projection-foundation-guard.sh --metadata-table=sentry.cnt_asset_metadata` with the source
requirements being claimed, and only then update PF-62/PF-63 accepted-state docs.
