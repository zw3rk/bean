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
- Starting branch for this document: `docs/projection-foundation`.
- Scope: implementation of the projection foundation and metadata provenance
  plan, not a redesign of the base ledger/index fold.
- Merge/push status at document creation: documentation only, no production
  deployment.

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
- DEX has shared recognizer/extraction helpers today, but live trackers and
  export rows still duplicate state packaging.
- CNT public sentry rows are snapshot output from `CntDexExportMain`, not live
  sentry ingest.
- Public sentry `cnt_asset` metadata fields are CIP-26-only today. CIP-25 and
  CIP-68 are available in Bean asset APIs but are not public sentry ClickHouse
  metadata rows.
- Worker responsiveness depends on bounded, network-scoped ClickHouse queries
  and must not regress.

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

- Operator/staging ClickHouse access may be needed for PF-62/PF-63.
- Production publication must wait for table/view presence and route smoke
  evidence.
- If the implementation discovers that CIP-68 decimals or other properties
  cannot be safely normalized, keep them as raw/source-specific properties and
  do not claim first-class decimal support.
- If `SundaeV3FastBackfill` cannot fit the common runner without making the
  runner too broad, document it as a specialized projection path and keep its
  tests separate.

## Verification already run for this handoff

This document is a prompt/handoff, not an implementation. Its creation should be
verified with:

- `bash scripts/lode-index.sh`
- `bash scripts/lode-index.sh --check`
- `make docs-check NIX=`

## Next safe move

Start PF-00/PF-01 on a feature worktree. Correct claim mismatches before adding
new projection code, then introduce the smallest contracts needed to wrap
existing DEX/CNT row output without changing public behavior.
