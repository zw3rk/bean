---
type: Plan
title: "Configurable backend bean index todos"
---

# Configurable Backend Bean Index Todos

Date: 2026-06-25

Detailed remaining-work plan:
[`configurable-backend-bean-index-remaining.md`](configurable-backend-bean-index-remaining.md).

Scope note: the original backend plan explicitly keeps RocksDB out of this LSM rollout.
Workstream 3 is therefore tracked as a follow-on backend-ready implementation queue, not as a
prerequisite for switching `bean-index` from snapshot runtime paths to the configurable LSM backend.

## In Progress

- [x] Refactor `bean-index` around a shared runtime with backend selection.
- [x] Finish `HandleIndex` settled snapshot export/import tests and verification.
- [x] Finish DEX tracker settled snapshot export/import tests and verification.
- [x] Finish `LedgerProjection` settled snapshot export/import tests and verification.
- [x] Add deterministic CBOR projection snapshot reader/writer tests and verification.

## Core Runtime

- [x] Add `LiveIndex` and make `InMemoryIndex` implement it.
- [x] Change `IndexIngestor` to depend on `LiveIndex`.
- [x] Add `IndexBackend`, `BackendFactory`, and backend capability metadata.
- [x] Add snapshot backend factory.
- [x] Add LSM backend factory.
- [x] Add `LayeredLsmIndex` for read-only LSM base plus rollback-aware live overlay.
- [x] Add `CompositeBlockStore` for settled ImmutableDB plus volatile live blocks.
- [x] Wire `--backend=snapshot|lsm`, `--build`, `--lsm-dir`, and compatibility aliases.

## Shared Projections

- [x] Ensure handle, DEX pool, DEX trade, ledger projection, and anchor archive are wired by the shared runtime.
- [x] Run one anchor reconcile immediately after projection seeding when archive output is configured.
- [x] Add a versioned LSM manifest and runtime fail-closed checks.

## Workstream 1: LSM Projection Snapshot Persistence

- [x] Define `ProjectionSnapshot` metadata with `name`, `version`, `tip`, `contentHash`, and `path`.
- [x] Model projection snapshots as settled baselines with empty restored undo logs.
- [x] Choose the projection manifest format: Java properties with deterministic relative paths and SHA-256 entries.
- [x] Choose the projection state file format: deterministic CBOR if practical, otherwise stable project-local JSON.
- [x] Include projection format version inside each projection file.
- [x] Add `HandleIndex` export API for current state and rollback baseline.
- [x] Add `HandleIndex` import API for current state and rollback baseline.
- [x] Ensure `HandleIndex` import derives current holders from restored handle histories.
- [x] Add `DexPoolTracker` export API for latest pools and retained rollback baseline.
- [x] Add `DexPoolTracker` import API for latest pools and retained rollback baseline.
- [x] Add `DexTradeTracker` export API for volume, trades, OHLC state, and rollback baseline.
- [x] Add `DexTradeTracker` import API for volume, trades, OHLC state, and rollback baseline.
- [x] Include `DexTradeTracker.prevPool` in export/import so first post-restore swaps are not missed.
- [x] Add `LedgerProjection` export API for pool params, metadata anchors, DRep anchors, governance anchors, and tip.
- [x] Add `LedgerProjection` import API for pool params, metadata anchors, DRep anchors, governance anchors, and tip.
- [x] Add missing `LedgerProjection` bulk getters needed for active pool VRFs, delegations, and DRep registrations.
- [x] Add a `GovState` export path for tabled proposals and votes.
- [x] Add projection snapshot writer under `<lsm-dir>/projections/`.
- [x] Add projection snapshot reader under `<lsm-dir>/projections/`.
- [x] Extend `LsmBackendFactory.writeManifest` to list projection names, versions, hashes, and tips.
- [x] Write LSM projection snapshots only after index compaction succeeds.
- [x] Write the LSM manifest last through a temp file and atomic move.
- [x] Update LSM build mode to create all projection trackers before from-genesis fold.
- [x] Update LSM build mode to feed each decoded block to the index and projection trackers in one pass.
- [x] Update LSM runtime to load projection snapshots before subscribing projections to the live `ChainEventBus`.
- [x] Update LSM runtime to verify each projection tip equals the LSM base tip.
- [x] Update LSM runtime to pass loaded projections into shared runtime assembly.
- [x] Keep `--allow-missing-projections` as the only development bypass for missing projection bundles.
- [x] Add unit tests for each projection snapshot codec round-trip.
- [x] Add unit tests proving snapshot files are deterministic for identical projection state.
- [x] Add manifest validation tests for missing projection files.
- [x] Add manifest validation tests for corrupt or hash-mismatched projection files.
- [x] Add manifest validation tests for version-incompatible projection files.
- [x] Add manifest validation tests for tip-mismatched projection files.
- [x] Add runtime test that LSM backend opens with a complete listed projection bundle.
- [x] Add runtime test that loaded projections subscribe to live follow.
- [x] Add rollback test that restored projections apply a live block and roll back to base snapshot state.
- [x] Create or identify a small ImmutableDB fixture suitable for exercising `--backend=lsm --build`.
- [x] Run `bean-index --backend=lsm --build --lsm-dir=<tmp> --immutabledb=<fixture> --network=<net>` against the fixture.
- [x] Inspect the generated `<lsm-dir>/bean-index-lsm.properties` manifest for backend schema, network, tip, and projection entries.
- [x] Inspect the generated `<lsm-dir>/projections/bean-index-projections.properties` manifest for all projection hashes and matching tips.
- [x] Decode or open each generated projection bundle file and confirm it is non-empty and versioned.
- [x] Add an automated regression test proving build finalization writes index and projections at one tip.
- [x] Add negative regression test that mismatched base/projection tips fail before manifest publish.
- [x] Verify `--backend=lsm --build` writes a complete projection bundle and manifest at one tip.
- [x] Verify `--backend=lsm` fails before serving when projection bundle is absent or inconsistent.

## Workstream 2: Shared `BlockProjector` Mutation Stream

- [x] Add a sealed `IndexMutation` hierarchy in `bean-index`.
- [x] Add `IndexMutation.PutTx`.
- [x] Add `IndexMutation.PutMetadata`.
- [x] Add `IndexMutation.PutDatum`.
- [x] Add `IndexMutation.PutScript`.
- [x] Add `IndexMutation.CreateOutput`.
- [x] Add `IndexMutation.SpendOutput`.
- [x] Add `IndexMutation.ApplyMint`.
- [x] Add `BlockProjector.project(IngestBlock)` returning an ordered immutable mutation list.
- [x] Move valid transaction input/output/mint projection logic into `BlockProjector`.
- [x] Move phase-2-failed collateral spend and collateral-return projection logic into `BlockProjector`.
- [x] Move sorted-input spend ordering into `BlockProjector`.
- [x] Move spend redeemer attribution into `BlockProjector`.
- [x] Move witness datum indexing into `BlockProjector`.
- [x] Move witness script indexing into `BlockProjector`.
- [x] Move inline datum hashing into `BlockProjector`.
- [x] Move reference script indexing into `BlockProjector`.
- [x] Move collateral return output index handling into `BlockProjector`.
- [x] Add `InMemoryIndex.applyMutation(BlockUndo, IndexMutation)`.
- [x] Change `InMemoryIndex.apply(IngestBlock)` to consume `BlockProjector` mutations.
- [x] Add `OffHeapIndex.applyMutation(IndexMutation)`.
- [x] Change `OffHeapIndex.apply(IngestBlock)` to consume `BlockProjector` mutations.
- [x] Change `LayeredLsmIndex` tombstone pre-scan to use `SpendOutput` mutations.
- [x] Remove duplicated transaction-folding methods from `InMemoryIndex`.
- [x] Remove duplicated transaction-folding methods from `OffHeapIndex`.
- [x] Keep `BlockProjector` storage-free except for existing domain values.
- [x] Add projector unit test for exact mutation order in valid transactions.
- [x] Add projector unit test for phase-2-failed collateral-only spend and collateral-return create.
- [x] Add projector unit test for redeemer input-index attribution.
- [x] Re-run existing real-block `InMemoryIndex` vs `OffHeapIndex` differential tests.
- [x] Add regression test that `LayeredLsmIndex` tombstones still patch base spends after projector extraction.
- [x] Verify no semantic folding logic remains duplicated between `InMemoryIndex` and `OffHeapIndex`.

## Workstream 3: RocksDB Backend

Planning and dependency gate:

- [x] Confirm RocksDB JNI dependency policy for this repository.
- [x] Check whether existing dependency governance allows GPL-compatible native RocksDB artifacts.
- [x] Check Gradle dependency locking or version catalog impact for adding RocksDB JNI.
- [x] Decide how RocksDB native artifacts are packaged in development and distribution bundles.
- [x] Decide whether RocksDB is distributed through the application bundle, Nix package inputs, or both.
- [x] Verify Linux and Darwin native library availability for supported development machines.
- [x] Update native-access governance checks if RocksDB JNI requires native access.

Backend shape and CLI gate:

- [x] Write an ADR or lode note confirming RocksDB is a follow-on backend enabled by the storage SPI.
- [x] Define production-readiness criteria for removing the experimental RocksDB gate.
- [x] Add `RocksDbIndex implements LiveIndex`.
- [x] Add `RocksDbBackendFactory implements BackendFactory`.
- [x] Add CLI selection for `--backend=rocksdb --rocksdb-dir=<dir>`.
- [x] Remove the `--experimental-rocksdb` gate; require `--rocksdb-dir=<dir>`.

Physical schema:

- [x] Extract shared index key/value codecs for off-heap LSM and RocksDB backends.
- [x] Define RocksDB column family for matches.
- [x] Define RocksDB column family for `spentAt`.
- [x] Define RocksDB column families for secondary indexes.
- [x] Define RocksDB column families for tx, datum, script, and metadata side tables.
- [x] Define RocksDB column families for asset supply and first mint.
- [x] Define RocksDB column family for rollback journal.
- [x] Define RocksDB column family or manifest file for tip/backend metadata.

Write path:

- [x] Map every `IndexMutation` variant to one RocksDB `WriteBatch` operation group.
- [x] Implement RocksDB mutation applier using `WriteBatch`.
- [x] Record per-block inverse operations before applying each block.
- [x] Implement RocksDB rollback journal inverse-op storage per block.
- [x] Enforce bounded rollback depth in RocksDB backend.
- [x] Fail closed on RocksDB rollback below retained window.

Open and recovery path:

- [x] Implement RocksDB reopen/open-existing path.
- [x] Add corrupt/missing manifest checks for RocksDB backend.
- [x] Add tip consistency checks between manifest, journal, and query column families.

Tests and docs:

- [x] Add runtime factory selection test for RocksDB with ephemeral ports.
- [x] Add query surface parity tests against `InMemoryIndex`.
- [x] Add rollback parity tests against `InMemoryIndex`.
- [x] Add restart test proving RocksDB preserves tip and query state.
- [x] Add backend-selection test proving RocksDB opens without the experimental gate.
- [x] Add negative test for rollback below RocksDB retained window.
- [x] Update operational docs for RocksDB backend.
- [x] Update distribution packaging if RocksDB native libraries are bundled.
- [x] Verify snapshot and LSM CLI behavior does not regress.

Projection persistence (the reopen `projections=empty/degraded` gap):

- [x] Re-implemented per dedicated plan: `RocksDbBackendFactory` validates
      projection manifests and returns populated `ProjectionSeed`s; stale-manifest
      repair is done via `RocksDbProjectionRepair` from `ImmutableDb`, and startup
      fails closed if that replay source is missing or malformed.
- [x] Added explicit recovery command-mode: `--rocksdb-repair-projections` to
      re-run stale manifest replay to `index.tip()` against `--immutabledb`.
- [x] Added RocksDB projection checkpointing controls:
      `--rocksdb-projection-checkpoint-slots` and
      `--rocksdb-projection-checkpoint-sec`, including shutdown checkpoints.
- [x] Repaired `idx.kalxas.com` preview RocksDB projection bundle, removed the
      temporary runtime `BEAN_BACKEND=lsm` drop-in, and restarted preview on RocksDB;
      evidence is in
      [`../reports/2026-07-02-bean-index-rocksdb-projection-repair.md`](../reports/2026-07-02-bean-index-rocksdb-projection-repair.md).
- [x] Add explicit projection-route readiness ("warmed") behavior before serving
      tier-2 projection-backed APIs after replay.
- [x] Add projection replay/rebuild recovery when a restored projection checkpoint is above
      the post-rollback RocksDB index tip and an origin-retained `--immutabledb` is available;
      missing/unreliable replay sources still fail safe by marking projection APIs not ready.
- [x] Root-cause the `librocksdbjni` SIGSEGV (`FailIfCfHasTs`, ForkJoinPool
      workers) seen under concurrent access in the preview RocksDB run: direct
      `RocksDbIndex` public native-facing calls were not monitor-guarded against
      `close()`, even though most server callers took `synchronized(index)`.
      `RocksDbIndex` now enforces that boundary itself, with a regression for new
      public methods.

## Workstream 4: Deployment Module Update

- [x] Search this checkout for `modules/bean-index.nix`.
- [x] Confirm no local `modules/bean-index.nix` or `bean-index.nix` deployment module is present in this repository.
- [x] Locate the deployment repository that owns `modules/bean-index.nix`.
- [x] Check `zw3rk/infra` for the deployment repository copy of `modules/bean-index.nix`.
- [x] Record local evidence that Workstream 4 must be completed in the external deployment repo.

Module options:

- [x] Add module option for backend selection.
- [x] Add module option for LSM directory.
- [x] Add module option for snapshot directory.
- [x] Add module option for ImmutableDB directory.
- [x] Add module option for missing-projection development bypass.

Defaults:

- [x] Set default `BEAN_BACKEND=lsm`.
- [x] Set default `BEAN_LSM_DIR=/srv/bean-index/lsm/$BEAN_NET/current`.
- [x] Set default `BEAN_IMMUTABLEDB=/srv/bean-index/fg/$BEAN_NET-fg.db`.

Command generation:

- [x] Generate runtime command with `--backend="$BEAN_BACKEND"`.
- [x] Generate LSM runtime flags `--lsm-dir` and `--immutabledb`.
- [x] Generate snapshot rollback flags `--backend=snapshot --snapshot="$BEAN_SNAPSHOT_DIR"`.

Compatibility and safety:

- [x] Preserve existing public ports.
- [x] Preserve existing public domains.
- [x] Preserve existing service user and permissions.
- [x] Preserve existing firewall rules.
- [x] Preserve existing restart policy.
- [x] Add service pre-start validation for LSM dir in LSM mode.
- [x] Add service pre-start validation for snapshot dir in snapshot mode.
- [x] Add service pre-start validation for ImmutableDB when configured.
- [x] Reject `--allow-missing-projections` unless an explicit development flag is set.
- [x] Ensure build jobs publish LSM generations through atomic `current` symlink update.

Docs and module tests:

- [x] Document snapshot rollback procedure.
- [x] Add Nix eval checks for preview, preprod, and mainnet.
- [x] Add generated-command test for LSM mode.
- [x] Add generated-command test for snapshot rollback mode.

Deployment verification:

- [x] Add an operator smoke harness for preview LSM generation, side-by-side runtime capture, route checks, restart evidence, and public-route cutover checks.
- [x] Add an evidence validator that maps preview smoke artifacts to the remaining todo items.
- [x] Add manifest/projection bundle consistency checks to the preview smoke harness.
- [x] Add pass/fail comparison verdicts for LSM vs snapshot status, JSON shape, and selected count checks.
- [x] Add before/after restart manifest and projection hash equality evidence.
- [x] Add public-route smoke capture and validation, not only generated operator commands.
- [x] Add public before/after baseline comparison for cutover domain and route stability.
- [x] Add validated OKF lode report generation for preview smoke evidence.
- [x] Add UtxoRPC `FetchBlock` capture for the followed live block to prove volatile block-store reads.
- [x] Add explicit public URL comparison evidence for public port/domain stability.
- [x] Add post-cutover snapshot comparison evidence to prove snapshot service/data stays intact.
- [x] Require live, hash-matched UtxoRPC `FetchBlock` evidence in final validation.
- [x] Require non-zero selected count comparison coverage in LSM-vs-snapshot validation.
- [x] Require expected route coverage in LSM-vs-snapshot comparison validation.
- [x] Require after-restart smoke statuses for every expected LSM route.
- [x] Require public before/after artifacts for cutover validation.
- [x] Validate projection manifest paths, hashes, and tips, not just main manifest entries.
- [x] Require distinct post-cutover restart, live-follow, and rollback evidence.
- [x] Add evidence-backed command to mark preview smoke todos complete after validation passes.
- [x] Require all public smoke routes in final public cutover validation.
- [x] Require snapshot-after count verdict in snapshot intact validation.
- [x] Require post-cutover `FetchBlock` hash to match post-cutover live-follow tip.
- [x] Validate captured runtime commands contain required backend flags.
- [x] Require side-by-side PID/keep-started evidence, not just verdict pass.
- [x] Validate generation manifest schema/network/tip fields in final evidence validation.
- [x] Document a shared `OUT_DIR` for multi-step preview smoke evidence capture.
- [x] Add a stop command for runtimes started by the preview smoke harness.
- [x] Document rollback evidence as mandatory for preview cutover completion.
- [x] Add configurable public smoke paths so large `/matches` probes can use narrower patterns.
- [x] Require post-cutover public route evidence to match direct LSM route evidence.
- [x] Require rollback evidence bundles with before/after overlay and projection samples.
- [x] Add preflight evidence for preview smoke prerequisites before runtime/cutover steps.
- [x] Add an end-to-end stub runtime regression for side-by-side LSM/snapshot smoke capture.
- [x] Add an end-to-end stub runtime regression for LSM restart evidence capture.
- [x] Add regression coverage for post-cutover finalization evidence capture.
- [x] Reject projection manifest paths outside the LSM generation projection bundle.
- [x] Require captured JSON route bodies and shapes in final evidence validation.
- [x] Record side-by-side runtime liveness after probes and validate it.
- [x] Include Ogmios and UtxoRPC tips in LSM base-tip validation.
- [x] Validate rollback source enum and rollback slot direction.
- [x] Capture exact public cutover command, revision, or service state before public-after validation.
- [x] Support recording an already-running snapshot comparison runtime or require harness-started snapshot in final docs.
- [x] Require final OKF lode report artifact before marking the report todo complete.
- [x] Reject cardano-node ImmutableDB layout in preview preflight before LSM build attempts.
- [x] Require DEX route body evidence to prove the route is available, not merely HTTP 200.
- [x] Include detailed Workstream 5 checklist items in validated todo completion.
- [x] Require stop-started-runtimes cleanup evidence before final preview smoke validation.
- [x] Prove local cardano-node chunk data can be converted into bean `ImmutableDb` for LSM builds.
- [x] Add or document a controlled rollback driver suitable for preview cutover evidence.
- [x] Verify preview can run LSM and snapshot services side by side on alternate ports.
- [x] Verify public cutover does not change public ports or domains.

## Workstream 5: Preview Smoke And Cutover

Remaining discrete task queue:

- [x] Implement a controlled preview rollback driver that can emit real mid-stream `RollBackward` after one or more live `RollForward` messages.
- [x] Add rollback-driver regression coverage proving the first post-intersection cursor rollback is distinct from the real rollback under test.
- [x] Add rollback-driver regression coverage proving the requested rollback block remains fetchable through BlockFetch.
- [x] Add an operator command or Gradle task for running the rollback driver against a preview LSM runtime.
- [x] Add a synthetic rollback fixture generator for local LSM rollback drills.
- [x] Capture rollback `before-tip.json`, `after-tip.json`, `before-overlay.json`, `after-overlay.json`, `before-projection.json`, `after-projection.json`, `event.log`, and `rollback-evidence.properties`.
- [x] Verify rollback evidence shows `rollback_source=synthetic` or `rollback_source=observed`.
- [x] Verify rollback evidence shows `rollback_to_slot` lower than `rollback_from_slot`.
- [x] Verify rollback overlay samples return to their pre-forward values.
- [x] Verify rollback projection samples return to their pre-forward values.
- [x] Inspect deployment-generated preview public listener ports before cutover.
- [x] Inspect deployment-generated preview public domains before cutover.
- [x] Inspect deployment-generated preview backend flags before cutover.
- [x] Record the exact cutover command, revision, and service state in `public-cutover.properties`.
- [x] Apply the preview public service cutover to LSM without deleting snapshot data or snapshot rollback configuration.
- [x] Capture post-cutover direct LSM smoke evidence in the same `OUT_DIR`.
- [x] Capture post-cutover public route smoke evidence in the same `OUT_DIR`.
- [x] Capture post-cutover snapshot comparison evidence in the same `OUT_DIR`.
- [x] Capture post-cutover restart evidence in the same `OUT_DIR`.
- [x] Capture post-cutover live-follow and matching `FetchBlock` evidence in the same `OUT_DIR`.
- [x] Capture post-cutover rollback-window evidence in the same `OUT_DIR`.
- [x] Finalize the post-cutover evidence namespace with `scripts/bean-index-preview-smoke.sh finalize-post-cutover`.
- [x] Validate the full evidence bundle with `scripts/bean-index-preview-smoke.sh validate-evidence`.
- [x] Write the final OKF lode report under `lode/reports/`.
- [x] Run `scripts/bean-index-preview-smoke.sh complete-validated-todos` only after final validation and report generation pass.
- [x] Run `nix develop -c make docs-check` after the final lode report and todo updates.
- [x] Commit the final validated preview cutover evidence and todo updates.

Current post-cutover execution queue:

- [x] Fix the preview startup blocker where initial anchor archive reconcile could prevent listener binding.
- [x] Remove failed `curl_error_56` direct-smoke captures from `lsm-after/` or replace them with a fresh passing capture.
- [x] Probe the remote preview service loopback ports directly on `idx` to determine whether failures are service-side or SSH-forward-side.
- [x] Reopen SSH local forwards for Kupo, Rich, Ogmios, Ogmios WS, and UtxoRPC only after direct remote loopback probes pass.
- [x] Re-run `scripts/bean-index-preview-smoke.sh smoke-direct` into a temporary output directory and atomically copy the passing `lsm/` capture to `lsm-after/`.
- [x] Re-run `scripts/bean-index-preview-smoke.sh public-after` with the same `OUT_DIR`, `PUBLIC_BASE_URL`, and narrow `PUBLIC_MATCHES_PATH`.
- [x] Re-run `scripts/bean-index-preview-smoke.sh public-smoke` and verify every required public route has a non-empty valid JSON body and shape file.
- [x] Restart or attach a documented snapshot comparison runtime on alternate ports and run `scripts/bean-index-preview-smoke.sh snapshot-after`.
- [x] Recapture post-cutover restart evidence and confirm the LSM manifest and projection hashes are unchanged across restart.
- [x] Recapture post-cutover live-follow evidence and record an advanced served tip.
- [x] Recapture post-cutover UtxoRPC `FetchBlock` evidence for the followed block and verify the fetched hash matches the live-follow tip hash.
- [x] Recapture rollback-window evidence using the controlled rollback driver or approved synthetic fixture.
- [x] Run `scripts/bean-index-preview-smoke.sh finalize-post-cutover` to copy the post-cutover restart, live, fetch, and rollback artifacts into `post-cutover/`.
- [x] Run `scripts/bean-index-preview-smoke.sh validate-evidence` and fix every failed item with new evidence or a harness correction.
- [x] Run `scripts/bean-index-preview-smoke.sh write-lode-report` with `REPORT_FILE` under `lode/reports/`.
- [x] Run `scripts/bean-index-preview-smoke.sh complete-validated-todos` after validation and report generation pass.
- [x] Run `nix develop -c make docs-check`.
- [x] Commit the final validated post-cutover evidence, report, and todo updates.

Step-by-step execution checklist:

- [x] Choose one preview smoke `OUT_DIR` under `lode/reports/preview-lsm-smoke/<timestamp>`.
- [x] Export the shared smoke environment: `NETWORK`, `OUT_DIR`, `LSM_DIR`, `IMMUTABLEDB`, and `PUBLIC_BASE_URL`.
- [x] Run `scripts/bean-index-preview-smoke.sh preflight` with the final smoke environment.
- [x] Resolve every failed strict preflight check before starting preview runtime evidence capture.
- [x] Build or identify the preview LSM generation that `LSM_DIR` will point at.
- [x] Run `scripts/bean-index-preview-smoke.sh inspect-generation` against that exact `LSM_DIR`.
- [x] Save generation manifest, projection manifest, projection hash, schema, network, and tip evidence in the shared `OUT_DIR`.
- [x] Start the LSM runtime through `scripts/bean-index-preview-smoke.sh start-side-by-side`.
- [x] Start the snapshot comparison runtime through `scripts/bean-index-preview-smoke.sh start-side-by-side`.
- [x] Confirm both alternate-port runtimes stay alive after direct route probes.
- [x] Capture direct LSM route bodies, statuses, JSON shapes, Ogmios tip, and UtxoRPC tip with `smoke-direct`.
- [x] Capture snapshot comparison route bodies, statuses, JSON shapes, and counts with `compare-snapshot`.
- [x] Verify DEX direct route evidence says the route is available and not disabled or 404.
- [x] Verify served Kupo, Ogmios, and UtxoRPC tips are at or newer than the LSM manifest tip.
- [x] Run `scripts/bean-index-preview-smoke.sh restart-lsm` against the same generation.
- [x] Confirm restart evidence reports unchanged LSM manifest and projection bundle hashes.
- [x] Run `scripts/bean-index-preview-smoke.sh wait-live-follow` and capture one advanced live tip.
- [x] Run `scripts/bean-index-preview-smoke.sh fetch-tip-block` and capture live `FetchBlock` evidence for the followed block.
- [x] Fill in rollback evidence from a safe synthetic or observed rollback inside the live window.
- [x] Run `scripts/bean-index-preview-smoke.sh public-baseline` before preview public cutover.
- [x] Record the exact public cutover command, revision, or service state with `record-public-cutover`.
- [x] Switch preview public service to the LSM backend without deleting snapshot service data.
- [x] Run fresh direct LSM smoke after cutover so public-after can compare against current LSM evidence.
- [x] Run `scripts/bean-index-preview-smoke.sh public-after` after preview public cutover.
- [x] Run `scripts/bean-index-preview-smoke.sh public-smoke` against the post-cutover public routes.
- [x] Run `scripts/bean-index-preview-smoke.sh snapshot-after` to prove snapshot comparison service/data stayed intact.
- [x] Repeat restart, live-follow, `FetchBlock`, and rollback checks after public cutover.
- [x] Run `scripts/bean-index-preview-smoke.sh finalize-post-cutover` to copy post-cutover evidence into `post-cutover/`.
- [x] Stop harness-started alternate-port runtimes with `scripts/bean-index-preview-smoke.sh stop-started-runtimes`.
- [x] Run `scripts/bean-index-preview-smoke.sh validate-evidence` and fix every failed evidence item.
- [x] Run `scripts/bean-index-preview-smoke.sh write-lode-report` with `REPORT_FILE` under `lode/reports/`.
- [x] Run `scripts/bean-index-preview-smoke.sh complete-validated-todos` with the same `OUT_DIR` and `REPORT_FILE`.

Generation:

- [x] Build a complete preview LSM generation.
- [x] Confirm preview LSM generation includes a projection bundle.
- [x] Record preview LSM manifest tip and projection manifest hashes before runtime start.

Side-by-side runtime:

- [x] Start LSM runtime on alternate local ports.
- [x] Start or keep snapshot runtime on comparison ports.
- [x] Capture exact LSM runtime command and environment variables.
- [x] Capture exact snapshot comparison command and environment variables.

Route smoke:

- [x] Capture `GET /health` output from LSM runtime.
- [x] Capture `GET /matches` output from LSM runtime.
- [x] Capture `GET /rich/cnt/tokens?limit=0` output from LSM runtime.
- [x] Capture `GET /rich/dex/pools` output from LSM runtime.
- [x] Capture UtxoRPC `ReadTip` output from LSM runtime.
- [x] Capture Ogmios `queryNetwork/tip` or existing equivalent from LSM runtime.
- [x] Compare LSM and snapshot route response statuses.
- [x] Compare LSM and snapshot JSON shapes.
- [x] Compare selected route counts where they are expected to match.
- [x] Verify LSM tip is at or newer than the base LSM tip.
- [x] Verify DEX routes are available and not disabled or 404.

Restart:

- [x] Restart LSM runtime.
- [x] Repeat smoke checks after restart.
- [x] Confirm restart reuses the same LSM manifest and projection bundle without rebuild.

Live follow and rollback:

- [x] Exercise live follow for at least one block.
- [x] Verify a followed block advances the served tip.
- [x] Verify a followed block is available through volatile block store reads.
- [x] Exercise rollback inside the live window if a safe synthetic or observed rollback path is available.
- [x] Verify rollback reverts live overlay state.
- [x] Verify rollback reverts projection state.

Cutover:

- [x] Switch preview public service to LSM.
- [x] Keep snapshot service and data intact after cutover.
- [x] Repeat restart, live-follow, and rollback-window checks after cutover.
- [x] Record preview smoke results in `lode/reports/`.

Public cutover micro-task queue:

- [x] Confirm the remote preview service is still serving snapshot mode before changing it.
- [x] Restore or confirm usable SSH agent/key access for the `idx` host before remote deployment commands.
- [x] Confirm the remote preview host has passwordless operator access for the required service and deployment commands.
- [x] Confirm the remote preview host has enough free disk for preview bean `ImmutableDb` plus the LSM generation.
- [x] Record current remote snapshot service state, command line, unit fragment path, and active snapshot directory.
- [x] Record current public `/health` status and served tip before the cutover.
- [x] Create or use a clean external infra worktree so unrelated local infra changes are not deployed.
- [x] Record the infra revision that contains the LSM backend defaults.
- [x] Verify generated preview service command in that clean infra worktree contains `--backend=lsm`, `--lsm-dir`, and `--immutabledb`.
- [x] Verify generated preview service command in snapshot rollback mode still contains `--backend=snapshot` and a snapshot directory.
- [x] Deploy the clean infra revision to `idx` without including unrelated local infra changes.
- [x] Convert or build `/srv/bean-index/fg/preview-fg.db` from the remote preview cardano-node immutable chunks.
- [x] Verify `/srv/bean-index/fg/preview-fg.db` is a bean `ImmutableDb`, not a cardano-node chunk directory.
- [x] Start the preview LSM build service or equivalent `bean-index --backend=lsm --build` command.
- [x] Monitor the LSM build service to completion and capture its journal/status evidence.
- [x] Verify `/srv/bean-index/lsm/preview/current` points at a complete LSM generation.
- [x] Verify the remote LSM manifest network, schema version, tip, and projection bundle hashes.
- [x] Verify the remote LSM projection bundle exists and every projection tip matches the LSM base tip.
- [x] Record the exact public cutover command, service state, and infra/application revisions with `scripts/bean-index-preview-smoke.sh record-public-cutover`.
- [x] Restart `bean-index-preview.service` onto the LSM backend.
- [x] Verify the restarted preview service command line contains `--backend=lsm`, the expected LSM dir, and the expected bean `ImmutableDb`.
- [x] Verify `bean-index-preview.service` reaches active/running state after the restart.
- [x] Verify the old snapshot directory and rollback configuration still exist after restart.
- [x] Capture post-cutover public `/health` and served tip from `https://preview.idx.kalxas.com`.
- [x] Capture post-cutover public `/matches` evidence with the configured narrow `PUBLIC_MATCHES_PATH`.
- [x] Capture post-cutover public `/rich/cnt/tokens?limit=0` evidence.
- [x] Capture post-cutover public `/rich/dex/pools` evidence.
- [x] Capture post-cutover public Ogmios tip evidence.
- [x] Capture post-cutover public UtxoRPC `ReadTip` evidence.
- [x] Capture post-cutover direct LSM route evidence that `public-after` can compare against.
- [x] Run `scripts/bean-index-preview-smoke.sh public-after` with the shared `OUT_DIR`.
- [x] Run `scripts/bean-index-preview-smoke.sh public-smoke` with the shared `OUT_DIR`.
- [x] Restart or confirm the snapshot comparison runtime on alternate ports after cutover.
- [x] Run `scripts/bean-index-preview-smoke.sh snapshot-after` with the shared `OUT_DIR`.
- [x] Re-run post-cutover LSM restart evidence and confirm manifest/projection hashes are unchanged.
- [x] Re-run post-cutover live-follow evidence and capture an advanced live tip.
- [x] Re-run post-cutover UtxoRPC `FetchBlock` evidence for the followed block and verify the hash matches.
- [x] Re-run post-cutover rollback-window evidence using the controlled rollback driver or approved synthetic fixture.
- [x] Confirm post-cutover rollback evidence includes before/after tip, overlay, projection, event log, and properties artifacts.
- [x] Run `scripts/bean-index-preview-smoke.sh finalize-post-cutover` with the shared `OUT_DIR`.
- [x] Run `scripts/bean-index-preview-smoke.sh validate-evidence` with the shared `OUT_DIR`.
- [x] Fix every failed validation item by recapturing evidence or correcting the harness, then re-run validation.
- [x] Run `scripts/bean-index-preview-smoke.sh write-lode-report` with `REPORT_FILE` under `lode/reports/`.
- [x] Run `scripts/bean-index-preview-smoke.sh complete-validated-todos` only after validation and report generation pass.
- [x] Run `nix develop -c make docs-check` after the final lode report and todo updates.
- [x] Commit the final validated cutover evidence, report, and todo updates.

## Verification Tasks

- [x] Update packaged bean-index distribution docs for snapshot and LSM backend commands.
- [x] Run `nix develop -c gradle :bean-index:test` after each implementation workstream.
- [x] Run `nix develop -c make verify-rules` after each implementation workstream.
- [x] Run `nix develop -c make docs-check` after each documentation or lode update.
