---
type: Report
title: "Projection foundation remaining work handoff"
date: 2026-07-06
---

# Projection foundation remaining work handoff

This handoff records the accepted local state for the projection public-metadata follow-up goal. It
is not staging or production evidence.

## Landing State

- Branch: `feat/projection-public-metadata`.
- Baseline: local `master` was `0491f5e03` when this worktree was created. Earlier projection
  foundation work through `850355505` was already in local `master`.
- New local commits:
  - `1d97ff0a8` `sentry-api-cf: bound CNT metadata joins`
  - `9e4b5953b` `bean-index: add projection JSONEachRow goldens`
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
- Worker `/v1/cnt/tokens` ranks the bounded CNT page first, then joins
  `sentry.cnt_asset_metadata` only for those `(network, policy_id, asset_name)` keys. Worker
  `/v1/cnt/token` joins metadata by exact network/policy/name. Tests guard DEX routes and ChainHub
  live bundles against request-time metadata scans or heavy metadata payloads.
- Deterministic projection fixtures and JSONEachRow goldens cover CNT asset rows, CIP-25 metadata
  provenance, CIP-68 reference provenance, Minswap V1 DEX pool/swap rows, and a fresh replay
  append-only swap fixture.
- Public `cnt_asset` table metadata claims remain CIP-26-only. Public API CIP-25/CIP-68 claims remain
  blocked until `sentry.cnt_asset_metadata` is staged in operator ClickHouse, the Worker change is
  deployed, and staging/public smoke evidence exists.

## Blockers And Pickup Points

- PF-50 is locally complete but not production-proven. The bounded SQL/API contract is in
  `cloud/sentry-api-cf/src/panels.ts` and tested in `cloud/sentry-api-cf/test/panels.test.ts` plus
  `cloud/sentry-api-cf/test/worker-cnt-dex-label.test.ts`.
- PF-60 is locally complete. The reusable fixture corpus and goldens live under
  `bean-index/src/test/java/com/zw3rk/bean/index/ProjectionFixtureCorpus.java` and
  `bean-index/src/test/resources/projection-golden/`.
- PF-62 staging proof is blocked until an operator runs the guard against staging ClickHouse or
  staged production tables and archives the output.
- PF-63 production release is blocked until production public routes pass after deployment.

## Verification

Local verification run in this follow-up session:

- `make` from the feature worktree printed the project target menu.
- `nix develop --accept-flake-config .#coordinator-cf -c sh -c 'cd cloud/sentry-api-cf && node --test --experimental-transform-types test/panels.test.ts test/asset-label.test.ts test/worker-cnt-dex-label.test.ts'`
  passed: 96 tests.
- `nix develop -c gradle :bean-index:test --tests '*Projection*Golden*' --tests com.zw3rk.bean.index.CntAssetSnapshotProjectionTest --tests com.zw3rk.bean.index.CntAssetMetadataSnapshotProjectionTest --tests com.zw3rk.bean.index.dex.DexBlockFoldProjectionTest`
  passed.
- Full final gates are recorded in the final response for the merge commit.

## Next Safe Move

With operator access, stage `cnt_asset_metadata.jsonl` into `sentry.cnt_asset_metadata`, run
`scripts/projection-foundation-guard.sh --metadata-table=sentry.cnt_asset_metadata` with the source
requirements being claimed, and only then update PF-62/PF-63 accepted-state docs.
