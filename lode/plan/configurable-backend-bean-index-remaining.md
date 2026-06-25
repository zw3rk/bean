---
type: Plan
title: "Configurable backend bean index remaining work"
---

# Configurable Backend Bean Index Remaining Work

Date: 2026-06-25

This plan expands the open items from
[`configurable-backend-bean-index-todos.md`](configurable-backend-bean-index-todos.md) into
implementation workstreams. The current branch already has the backend selector, `LiveIndex`,
snapshot/LSM factories, `LayeredLsmIndex`, `CompositeBlockStore`, LSM manifest checks, and shared
runtime wiring.

## Current Open Items

- Persist real LSM projection snapshots under `<lsm-dir>/projections/`.
- Extract a shared `BlockProjector` mutation stream from `InMemoryIndex` and `OffHeapIndex`.
- Add RocksDB as a backend-only implementation behind the storage SPI.
- Update deployment module defaults when `modules/bean-index.nix` is present in the deployment repo.
- Run preview smoke checks before service cutover.

## Workstream 1: Projection Snapshot Persistence

**Goal:** LSM build and runtime must carry consistent handle, DEX, and ledger projection state at the
same tip as the LSM base index.

**Scope:**

- Add versioned projection snapshot codecs under `bean-index`.
- Persist snapshots under `<lsm-dir>/projections/`.
- Extend `LsmBackendFactory.writeManifest` to record projection names, versions, hashes, and tip.
- Extend LSM runtime validation to fail closed when any required projection file is missing,
  corrupt, version-incompatible, hash-mismatched, or tip-mismatched.
- Keep `--allow-missing-projections` as a development-only bypass with a clear warning.

**Implementation Steps:**

1. Define `ProjectionSnapshot` metadata:
   - `name`
   - `version`
   - `tip`
   - `contentHash`
   - `path`
2. Add snapshot APIs to projection owners:
   - `HandleIndex` export/import current state and rollback baseline.
   - `DexPoolTracker` export/import latest pools and retained rollback window baseline.
   - `DexTradeTracker` export/import volume/trade/OHLC state and rollback baseline.
   - `LedgerProjection` export/import pool params, metadata anchors, DRep anchors, governance anchors, and tip.
3. Add file format:
   - Prefer deterministic CBOR if local helpers already exist for the data shapes.
   - Use JSON only if the projection data is operator-facing and the project already has stable JSON helpers.
   - Include format version inside each file, not only in the manifest.
4. Update LSM build mode:
   - Create projection trackers before the from-genesis fold.
   - Feed each decoded block to the index and all projections in one pass.
   - Write projection snapshots only after index compaction succeeds.
   - Write the manifest last through a temp file plus atomic move.
5. Update LSM runtime:
   - Load projection snapshots before subscribing projections to the live `ChainEventBus`.
   - Verify every loaded projection tip equals the LSM base tip.
   - Pass loaded projections into the shared runtime instead of constructing empty ones.

**Tests:**

- Unit: each projection round-trips through its snapshot codec.
- Unit: snapshot files are deterministic for the same projection state.
- Unit: manifest rejects missing, corrupt, version-incompatible, hash-mismatched, and tip-mismatched projections.
- Runtime: LSM backend opens with a complete projection bundle and wires loaded projections to live follow.
- Rollback: restored projections correctly apply a live block, roll it back, and return to the base snapshot state.

**Acceptance Criteria:**

- `--backend=lsm --build` writes a complete projection bundle and manifest at one tip.
- `--backend=lsm` fails before serving if the projection bundle is absent or inconsistent.
- `--allow-missing-projections` is the only path that serves without projection snapshots.

## Workstream 2: Shared BlockProjector Mutation Stream

**Goal:** `InMemoryIndex`, `OffHeapIndex`, and future backends consume identical ordered mutations so
backend differences remain storage-only.

**Scope:**

- Extract block-folding semantics into `BlockProjector`.
- Replace duplicated transaction folding in `InMemoryIndex` and `OffHeapIndex`.
- Preserve existing query behavior and rollback behavior.

**Mutation Model:**

- `PutTx`
- `PutMetadata`
- `PutDatum`
- `PutScript`
- `CreateOutput`
- `SpendOutput`
- `ApplyMint`

**Implementation Steps:**

1. Add a sealed `IndexMutation` hierarchy in `bean-index`.
2. Add `BlockProjector.project(IngestBlock)` returning an ordered immutable list of mutations.
3. Move shared logic into the projector:
   - valid vs phase-2-failed transaction handling
   - sorted-input spend order
   - spend redeemer attribution
   - witness datum/script indexing
   - inline datum hashing
   - reference script indexing
   - collateral return output position
4. Add mutation appliers:
   - `InMemoryIndex.applyMutation(BlockUndo, IndexMutation)`
   - `OffHeapIndex.applyMutation(IndexMutation)`
   - `LayeredLsmIndex` tombstone pre-scan should use `SpendOutput` mutations, not re-parse transactions.
5. Remove duplicated transaction folding methods after tests prove parity.
6. Keep `BlockProjector` free of storage-specific types except existing domain values.

**Tests:**

- Unit: projector emits exact mutation order for valid transactions.
- Unit: projector emits collateral-only spend and collateral-return create for phase-2-failed transactions.
- Unit: redeemer input-index attribution matches existing spend-redeemer tests.
- Differential: `InMemoryIndex` and `OffHeapIndex` remain equivalent on existing real-block fixtures.
- Regression: `LayeredLsmIndex` tombstones still patch base spends correctly after projector extraction.

**Acceptance Criteria:**

- No semantic folding logic remains duplicated between `InMemoryIndex` and `OffHeapIndex`.
- Existing `:bean-index:test` passes unchanged plus new projector tests.

## Workstream 3: RocksDB Backend

**Goal:** Add RocksDB as a backend-only storage implementation without changing runtime assembly.

**Prerequisites:**

- `BlockProjector` landed.
- Backend SPI stabilized after LSM projection bundle work.
- Dependency policy for RocksDB JNI approved, including native-access and packaging implications.
  Current policy note:
  [`configurable-backend-rocksdb-follow-on.md`](configurable-backend-rocksdb-follow-on.md).

**Scope:**

- Add `RocksDbIndex implements LiveIndex`.
- Add `RocksDbBackendFactory implements BackendFactory`.
- Keep server/runtime wiring unchanged.

**Implementation Steps:**

1. Decide dependency packaging:
   - Prefer a single module-local dependency if allowed by repository dependency rules.
   - Update native-access checks only if RocksDB JNI requires it.
2. Define column families:
   - matches
   - spentAt
   - secondary indexes
   - tx/datum/script/metadata side tables
   - asset supply and first-mint
   - rollback journal
   - manifest/tip
3. Implement mutation applier using `WriteBatch`.
4. Implement rollback journal:
   - Store inverse ops per block.
   - Enforce bounded rollback depth.
   - Fail closed below retained rollback window.
5. Add `RocksDbBackendFactory` CLI:
   - `--backend=rocksdb --rocksdb-dir=<dir>`
   - require `--experimental-rocksdb` until production soak is complete.
6. Add operational docs and distribution packaging updates.

**Tests:**

- Query surface parity against `InMemoryIndex`.
- Rollback parity against `InMemoryIndex`.
- Restart/open-existing preserves tip and query state.
- Corrupt/missing manifest fails closed.
- Runtime factory selection starts all surfaces with ephemeral ports.

**Acceptance Criteria:**

- RocksDB backend is selectable through `--backend=rocksdb` with no runtime branch split.
- No existing snapshot or LSM CLI behavior regresses.

## Workstream 4: Deployment Module Update

**Goal:** Production launchers should default to LSM while retaining snapshot rollback mode.

**Blocker:** `modules/bean-index.nix` is not present in this repository. Apply this work in the
deployment repo that owns the module. Local deployment docs point to `zw3rk/infra` as the place to
update the existing `bean-index.nix` module; this checkout only contains the application and bundle
machinery.

**Target Defaults:**

- `BEAN_BACKEND=lsm`
- `BEAN_LSM_DIR=/srv/bean-index/lsm/$BEAN_NET/current`
- `BEAN_IMMUTABLEDB=/srv/bean-index/fg/$BEAN_NET-fg.db`

**Runtime Command:**

```sh
bean-index \
  --backend="$BEAN_BACKEND" \
  --lsm-dir="$BEAN_LSM_DIR" \
  --immutabledb="$BEAN_IMMUTABLEDB" \
  --network="$BEAN_NET" \
  --relay-host="$BEAN_RELAY_HOST"
```

**Implementation Steps:**

1. Add module options for backend, LSM dir, snapshot dir, ImmutableDB dir, and missing-projection bypass.
2. Preserve existing ports, domains, service user, firewall rules, and restart policy.
3. Add snapshot rollback mode:
   - `BEAN_BACKEND=snapshot`
   - `--snapshot="$BEAN_SNAPSHOT_DIR"`
4. Ensure build jobs publish LSM generations through an atomic `current` symlink update.
5. Add service pre-start validation:
   - LSM dir exists for LSM mode.
   - Snapshot dir exists for snapshot mode.
   - ImmutableDB exists when configured.
   - Reject `--allow-missing-projections` unless an explicit dev flag is set.
6. Document rollback procedure.

**Tests:**

- Nix eval for preview/preprod/mainnet.
- Generated systemd command contains expected backend flags.
- Snapshot rollback mode command contains `--backend=snapshot --snapshot=...`.
- LSM mode command contains `--backend=lsm --lsm-dir=... --immutabledb=...`.

**Acceptance Criteria:**

- Preview can run LSM and snapshot services side by side on alternate ports.
- Public cutover does not change public ports/domains.

## Workstream 5: Preview Smoke And Cutover

**Goal:** Prove the LSM backend serves the same public surfaces before switching traffic.

**Prerequisites:**

- A complete preview LSM generation with projection bundle.
- Deployment module or equivalent manual service command available.
- Snapshot backend still available for comparison.

**Smoke Matrix:**

| Surface | Check |
|---|---|
| Health | `GET /health` returns OK on all HTTP surfaces that expose it. |
| Kupo | `GET /matches` returns valid JSON and stable pagination shape. |
| CNT | `GET /rich/cnt/tokens?limit=0` returns valid response shape. |
| DEX | `GET /rich/dex/pools` returns pool list or an explicit empty list, not disabled/404. |
| UtxoRPC | `ReadTip` returns the same or newer tip than the base LSM tip. |
| Ogmios | `queryNetwork/tip` or the existing equivalent returns a valid tip. |
| Live Follow | A followed block advances tip and appears in volatile block store reads. |
| Rollback Window | A synthetic or observed rollback inside the live window reverts overlay/projections. |

**Implementation Steps:**

1. Build preview LSM generation.
2. Start LSM runtime on alternate local ports.
3. Start or keep snapshot runtime on existing comparison ports.
4. Capture route outputs from both runtimes.
5. Compare:
   - response status
   - JSON shape
   - selected counts where expected to match
   - tip monotonicity
   - DEX route availability
6. Restart LSM runtime and repeat smoke checks.
7. Exercise live follow for at least one block.
8. Switch preview public service to LSM.
9. Keep snapshot service/data intact until restart/live-follow/rollback checks pass after cutover.

**Acceptance Criteria:**

- All smoke routes pass on LSM.
- No public API route is intentionally removed.
- Operators have a documented snapshot rollback path.

## Suggested Commit Sequence

1. `feat(bean-index): persist lsm projection snapshots`
2. `test(bean-index): validate lsm projection bundle compatibility`
3. `refactor(bean-index): extract block projector mutations`
4. `test(bean-index): pin projector parity across backends`
5. `feat(bean-index): add rocksdb backend`
6. `ops(bean-index): default deployment module to lsm`
7. `docs(bean-index): record preview lsm smoke results`

## Verification Checklist

Run after each implementation workstream:

```sh
nix develop -c gradle :bean-index:test
nix develop -c make verify-rules
nix develop -c make docs-check
```

Run before preview cutover:

```sh
curl -fsS http://127.0.0.1:<rich-port>/health
curl -fsS http://127.0.0.1:<kupo-port>/matches
curl -fsS 'http://127.0.0.1:<rich-port>/rich/cnt/tokens?limit=0'
curl -fsS http://127.0.0.1:<rich-port>/rich/dex/pools
```
