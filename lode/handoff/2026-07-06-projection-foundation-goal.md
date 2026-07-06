---
type: Report
title: "/goal - Implement projection foundation and token metadata provenance"
date: 2026-07-06
---

# /goal - Implement projection foundation and token metadata provenance

> Paste this as the standing `/goal` prompt for the implementation work. It is a
> directive plus handoff: the ARD defines the target shape, the plan defines the
> task graph, and this prompt defines how to execute it with subagents.

## Landing state

- Repo: `cardano-bean`.
- Implementation branch: `docs/projection-foundation`.
- Post-rebase base before final verification: local `master` at `d4b824443`.
- Implementation head before final verification: `ac4bde7b0`.
- Scope: implementation of the projection foundation and metadata provenance
  plan, not a redesign of the base ledger/index fold.
- Merge/push status: feature branch only at this handoff update; no production
  deployment. Fast-forward to local `master` is intended after final gates pass.

## Required reading

Read these first, in order:

1. [CLAUDE.md](../../CLAUDE.md)
2. [Projection foundation ARD](../ards/2026-07-06-projection-foundation-ard.md)
3. [Projection foundation implementation plan](../plan/projection-foundation-and-token-metadata.md)
4. Source anchors called out in the ARD and plan, especially:
   - [BlockProjector.java](../../bean-index/src/main/java/com/zw3rk/bean/index/BlockProjector.java)
   - [IndexIngestor.java](../../bean-index/src/main/java/com/zw3rk/bean/index/ingest/IndexIngestor.java)
   - [DexCntEnricher.java](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexCntEnricher.java)
   - [DexTradeTracker.java](../../bean-index/src/main/java/com/zw3rk/bean/index/dex/DexTradeTracker.java)
   - [CntDexExportMain.java](../../bean-index/src/main/java/com/zw3rk/bean/index/CntDexExportMain.java)
   - [CntAssetRows.java](../../bean-index/src/main/java/com/zw3rk/bean/index/cnt/CntAssetRows.java)
   - [ScanAssetApi.java](../../bean-index/src/main/java/com/zw3rk/bean/index/http/scan/ScanAssetApi.java)
   - [schema.sql](../../config/sentry-clickhouse/schema.sql)
   - [panels.ts](../../cloud/sentry-api-cf/src/panels.ts)
   - [asset-label.ts](../../cloud/sentry-api-cf/src/asset-label.ts)

## Accepted state

- The base chain/index fold already exists and must be preserved:
  `BlockProjector.project` emits storage-neutral mutations and the live/off-heap
  indexes consume them.
- Projection table contracts now exist for the current public analytics tables:
  `dex_pool_state`, `dex_swap`, `dex_orderbook_fill`, and `cnt_asset`.
  `ProjectionTableSpecsTest` checks replay modes, keys, required schema
  columns, and `ProjectionSink.rowSink` table routing.
- `CntDexExportMain` now routes normal DEX and CNT row writes through
  `ProjectionSink`/`ProjectionTableSpecs` while preserving the existing
  `JsonEachRowSinks.RowSink` API for directory and ClickHouse sinks. The
  specialized `SundaeV3FastBackfill` path remains a direct `RowSink` path and
  should be treated as a documented optimized exception until PF-22 reviews it.
- DEX still has shared recognizer/extraction helpers, but PF-20/PF-21 live/export
  step extraction is not done in this branch.
- CNT public sentry rows are snapshot output from `CntDexExportMain`, not live
  sentry ingest.
- Public sentry `cnt_asset` metadata fields are explicitly CIP-26
  `ticker`/`decimals`/`name` today. Schema comments, Koios manifest text, and
  active lode docs were corrected to stop claiming `logo` or CIP-25/CIP-68
  fields in `cnt_asset`.
- `TokenMetadataResolver` / `TokenMetadata` now hold the reusable Bean metadata
  merge policy with per-field provenance. `ScanAssetApi` delegates to that
  resolver, so the current public Bean API JSON stays unchanged while future
  sentry metadata rows can reuse the same policy.
- CIP-68 decimals are still not claimed. `Cip68Metadata` exposes common strings
  plus raw properties; no first-class decimals export exists.
- Worker responsiveness is pinned by SQL-shape tests: DEX recent-fill queries do
  not join token metadata tables, DEX pair pricing stays pair-asset bounded and
  avoids `cnt_asset FINAL`, and `fetchPanels` live stream bundles do not query
  DEX/CNT/metadata tables.

## Mission prompt

```text
/goal Implement the common projection foundation and token metadata provenance work described in:

- lode/ards/2026-07-06-projection-foundation-ard.md
- lode/plan/projection-foundation-and-token-metadata.md

Mission:

Build the smallest source-grounded projection foundation that lets DEX, CNT,
token metadata, mempool overlays, and Worker presentation declare their inputs,
state/replay semantics, row/table contracts, and provenance. Preserve the base
BlockProjector/QueryIndex/index-backend fold. Correct current metadata
overclaims before adding new public claims. Keep sentry.kalxas.com responsive by
preserving bounded Worker SQL and avoiding broad request-time metadata scans.

Execution rules:

1. Work in a feature worktree/branch, not directly on master.
2. Drive from the plan task IDs. Start at the lowest unblocked ID unless a
   dependency or operator instruction says otherwise.
3. Use tests first for every code behavior change. For documentation-only
   corrections, ground the change in source anchors.
4. Use subagents for independent, source-bounded lanes:
   - high-complexity worker: projection contracts and DEX shared step;
   - high-complexity worker: token metadata resolver, CIP-25/CIP-68 export, and
     provenance semantics;
   - medium-complexity worker: Worker SQL/presentation and responsiveness tests;
   - medium/low explorer: docs/schema/test-manifest claim audit and generated
     lode index verification.
5. Give every subagent a disjoint write scope when it edits files. Tell each
   agent it is not alone in the codebase and must not revert other edits.
6. Require each subagent to return changed paths, verification commands, and
   source file:line anchors for any claim.
7. The main agent must critically review subagent output before integrating it.
8. Do not claim CIP-25/CIP-68 public sentry support until rows/schema/tests and
   Worker presentation prove it.
9. Do not overload cnt_asset.name with mixed metadata sources unless explicit
   source/provenance fields exist and tests cover the merge policy.
10. Do not add broad cnt_asset FINAL scans, cross-network joins, or heavy
    metadata payloads to live stream bundles.

Implementation order:

1. PF-00 to PF-02: ratify docs and correct current overclaims.
2. PF-10 to PF-13: add minimal projection contracts/runners/table specs and
   route existing sinks through them without row-shape changes.
3. PF-20 to PF-22: extract/adapt the shared DEX block step and normalize DEX
   replay/idempotency documentation.
4. PF-30 to PF-31: wrap CNT as a snapshot projection and strengthen production
   reload guard wording/tests.
5. PF-40 to PF-43: extract metadata resolver policy, export CIP-25/CIP-68 with
   provenance, and add explicit metadata table/view.
6. PF-50 to PF-51: update Worker routes/UI labels with bounded metadata
   presentation.
7. PF-60 to PF-63: add fixtures, runbooks, staging proof, production smoke, and
   handoff.

Definition of done:

- All plan tasks are either completed with evidence or explicitly deferred with
  blockers.
- Current code/documentation claims match ground truth.
- Projection row/table contracts are tested.
- DEX/CNT/metadata paths use the projection foundation where planned.
- Public Worker routes stay bounded and tested.
- lode docs and indexes are fresh.
- A handoff records accepted state, verification, and remaining work.
```

## Blockers and pickup points

- PF-20/PF-21/PF-22 remain open: extract/adapt the shared DEX block step for
  live trackers and export, then review replay/idempotency paths. This branch
  deliberately stopped at sink/table contract wiring.
- PF-30/PF-31 remain open: wrap CNT export as a named snapshot projection and
  strengthen staged reload invariants. Current CNT behavior is unchanged.
- PF-41/PF-42/PF-43 remain open: no public sentry CIP-25/CIP-68 metadata
  table/view was added. Do not claim public sentry CIP-25/CIP-68 support until
  rows, schema, tests, and Worker presentation prove it.
- PF-50 enriched metadata fields remain blocked on PF-43. The branch only adds
  responsiveness guards and preserves current public route shape.
- Operator/staging ClickHouse access is still needed for PF-62/PF-63 production
  proof if future metadata tables/routes are added.
- Production publication must wait for table/view presence and route smoke
  evidence for any new public metadata surface.
- If the implementation discovers that CIP-68 decimals or other properties
  cannot be safely normalized, keep them as raw/source-specific properties and
  do not claim first-class decimal support.
- If `SundaeV3FastBackfill` cannot fit the common runner without making the
  runner too broad, document it as a specialized projection path and keep its
  tests separate.

## Verification run on the implementation branch

- `nix develop -c gradle :bean-index:test --tests com.zw3rk.bean.index.projection.ProjectionTableSpecsTest`
- `nix develop -c gradle :bean-index:test --tests com.zw3rk.bean.index.cnt.CntAssetRowsTest`
- `nix develop -c gradle :bean-index:test --tests com.zw3rk.bean.index.CntDexExportMainTest`
- `nix develop -c gradle :bean-index:test --tests com.zw3rk.bean.index.cnt.TokenMetadataResolverTest --tests com.zw3rk.bean.index.http.ScanAssetMetadataTest`
- `nix develop -c sh -c 'cd cloud/sentry-api-cf && node --test --experimental-transform-types test/panels.test.ts'`
- `nix develop --accept-flake-config .#coordinator-cf -c sh -c 'cd cloud/sentry-api-cf && npm ci'`
- `make sentry-api-cf-test`
- `bash scripts/lode-index.sh`
- `bash scripts/lode-index.sh --check`
- `make docs-check`

Note: the first `make sentry-api-cf-test` attempt failed before `npm ci` because
`cloud/sentry-api-cf/node_modules` was absent and tests importing `src/mcp.ts`
could not resolve `@modelcontextprotocol/sdk`. After `npm ci` from the lockfile,
the full Worker suite passed.

## Next safe move

Run final verification after this handoff edit, then fast-forward merge the
feature branch into local `master` if green. The next implementation slice after
merge should be PF-20/PF-21 (shared DEX step) or PF-30 (CNT snapshot projection);
PF-41/PF-42/PF-43 should wait until the operator is ready to add and prove a new
public metadata table/view.
