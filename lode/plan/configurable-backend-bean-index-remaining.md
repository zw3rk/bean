---
type: Plan
title: "Configurable backend bean index remaining work"
---

# Configurable Backend Bean Index Remaining Work

Date: 2026-06-25
Updated: 2026-06-26

This plan expands the open items from
[`configurable-backend-bean-index-todos.md`](configurable-backend-bean-index-todos.md) into
implementation workstreams. The current branch already has the backend selector, `LiveIndex`,
snapshot/LSM factories, `LayeredLsmIndex`, `CompositeBlockStore`, LSM manifest checks, and shared
runtime wiring.

## Current Open Items

- Run the remaining preview smoke and cutover checklist in
  [`configurable-backend-bean-index-todos.md`](configurable-backend-bean-index-todos.md).
- Cut preview public traffic to the LSM backend only after side-by-side, restart, live-follow, and
  rollback-window evidence is recorded in one validated evidence bundle.

Completed since this remaining-work plan was created:

- LSM projection snapshots and manifest validation are implemented.
- Shared `BlockProjector` mutation extraction is implemented.
- RocksDB backend is implemented as a production-supported selectable backend.
- The external deployment module in `/Users/angerman/Projects/zw3rk/infra` defaults services to LSM,
  retains snapshot rollback, adds generated-command checks, and adds operator-started LSM generation
  build services.

## Workstream 1: Projection Snapshot Persistence

**Goal:** LSM build and runtime must carry consistent handle, DEX, and ledger projection state at the
same tip as the LSM base index.

**Status:** Complete on this branch. Retained here as design and acceptance history.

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

**Status:** Complete on this branch. Retained here as design and acceptance history.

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

**Status:** Complete as a production-supported selectable backend on this branch. It is not the
global default; staged rollout and projection-persistence sign-off still live in deployment policy.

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
   - no experimental gate; missing `--rocksdb-dir` still fails closed.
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

**Status:** Complete in external repository `/Users/angerman/Projects/zw3rk/infra`.

Commits:

- `b959471 feat(bean-index): default services to lsm backend`
- `bd12677 test(bean-index): check generated backend commands`

The main repository report is
[`../reports/2026-06-26-bean-index-lsm-infra.md`](../reports/2026-06-26-bean-index-lsm-infra.md).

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

Operator harness:

- [`../../scripts/bean-index-preview-smoke.sh`](../../scripts/bean-index-preview-smoke.sh) captures
  generation evidence, direct-port smoke outputs, snapshot comparison evidence, restart evidence,
  live-follow tip advancement, rollback evidence templates, and generated public-route Caddy smoke
  commands. Its `validate-evidence` subcommand maps the captured artifacts back to the remaining
  todo items and fails closed when required evidence is missing, contradictory, or still template-only.
  Its `public-baseline`/`public-after` commands compare public route status, shape, counts, and exact
  URLs across cutover. Its `snapshot-after` command proves the snapshot comparison service still
  answers with the same status/shape/count evidence after cutover, and `write-lode-report` writes an
  OKF report only after validation passes.
- Regression coverage:
  [`../../scripts/test/bean-index-preview-smoke-test.sh`](../../scripts/test/bean-index-preview-smoke-test.sh)
  checks that generated public smoke commands use the Caddy-prefixed `/rich`, `/utxorpc`, and
  `/ogmios` routes rather than direct backend paths, that projection bundle hashes/tips are validated,
  and that positive and negative evidence-validation cases behave correctly.

Use one evidence directory for the whole preview run. Every command below should inherit the same
`OUT_DIR`, otherwise evidence is split across timestamped directories and final validation will fail:

```sh
export TIMESTAMP="$(date -u +%Y%m%dT%H%M%SZ)"
export OUT_DIR="$PWD/lode/reports/preview-lsm-smoke/$TIMESTAMP"
export NETWORK=preview
export LSM_DIR=/srv/bean-index/lsm/preview/current
export IMMUTABLEDB=/srv/bean-index/fg/preview-fg.db
export PUBLIC_BASE_URL=https://preview.idx.kalxas.com
```

Run a non-mutating preflight before starting generation, runtimes, live-follow, or cutover work:

```sh
scripts/bean-index-preview-smoke.sh preflight
```

The final evidence validator requires `preflight.properties` to pass.

The local regression suite exercises `start-side-by-side` against stub LSM and snapshot runtimes, so
operator failures in this phase should reflect real preview inputs rather than untested harness flow.
It also exercises `restart-lsm` against a stub LSM runtime and asserts after-restart route captures
plus manifest/projection hash stability.
It also exercises `finalize-post-cutover`, including the failure path for missing FetchBlock body
evidence and the success path that copies restart, live-follow, FetchBlock, and rollback artifacts
into the distinct `post-cutover/` namespace required by final validation.
Projection bundle validation rejects manifest paths outside `projections/`, and rollback validation
requires `rollback_source=synthetic|observed` with `rollback_to_slot` lower than
`rollback_from_slot`.
Side-by-side validation also requires the captured LSM and snapshot runtime PIDs to still be alive
after route probing completes.
LSM base-tip validation checks Kupo, Ogmios, and UtxoRPC tip evidence; any served tip source below
the LSM manifest tip fails validation.
Before `public-after`, record the actual cutover command, revision, or service state change with
`scripts/bean-index-preview-smoke.sh record-public-cutover`; final validation requires
`public-cutover.properties`.
Every required 200 route capture must include a non-empty valid JSON body and generated shape file,
so stale hand-written `statuses.tsv` evidence is not sufficient.

If full `GET /matches` is too large for the public smoke timeout, set `PUBLIC_MATCHES_PATH` to
a narrower `/matches/<pattern>` before `public-smoke`, `public-baseline`, and `public-after`.
`public-after` must also run with fresh direct LSM route evidence in the same `OUT_DIR`; validation
requires the public post-cutover statuses, shapes, and served tip to match the direct LSM evidence.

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

1. Confirm the preview bean `ImmutableDb` exists. This must be the bean segment-store layout
   (`seg-*.dat` plus `index`), not a cardano-node ImmutableDB directory (`*.chunk`, `*.primary`,
   `*.secondary`). The preview smoke preflight rejects the cardano-node layout because
   `bean-index --backend=lsm --build` opens `storage.ImmutableDb` directly.

   ```sh
   test -d /srv/bean-index/fg/preview-fg.db
   find /srv/bean-index/fg/preview-fg.db -maxdepth 1 -type f -name 'seg-*.dat' -print -quit
   ```

   If only a cardano-node ImmutableDB is available, first convert the local chunk directory into a
   bean `ImmutableDb` with the existing turbo chunk path:

   ```sh
   nix develop -c make turbo-sync \
     DIR=/path/to/cardano-node/db/immutable \
     GENESIS=$PWD/config/preview/byron-genesis.json \
     DB=/srv/bean-index/fg/preview-fg.db
   ```

   The conversion is resumable with `FROM=<chunk-number>` and writes the bean segment-store format
   expected by `bean-index`.

2. Build and publish a preview LSM generation through the operator service:

   ```sh
   sudo systemctl start bean-index-lsm-build-preview
   readlink -f /srv/bean-index/lsm/preview/current
   ```

3. Record generation evidence:

   ```sh
   gen="$(readlink -f /srv/bean-index/lsm/preview/current)"
   find "$gen" -maxdepth 2 -type f | sort
   find "$gen/projections" -maxdepth 1 -type f -print0 | sort -z | xargs -0 sha256sum
   sed -n '1,220p' "$gen/bean-index-lsm.properties"
   ```

4. Start the LSM runtime on alternate local ports. Use ports that do not overlap the public preview
   service:

   ```sh
   cd /home/angerman/cardano-bean
   bundle="$(find dist -maxdepth 1 -type d -name 'cardano-bean-index-*' | sort | tail -1)"
   export BEAN_JAVA_OPTS="-Xmx8g"
   bash "$bundle/bin/bean-index" \
     --backend=lsm \
     --lsm-dir=/srv/bean-index/lsm/preview/current \
     --immutabledb=/srv/bean-index/fg/preview-fg.db \
     --network=preview \
     --relay-host=preview-node.play.dev.cardano.org \
     --relay-port=3001 \
     --relay-magic=2 \
     --kupo-port=1542 \
     --ogmios-port=1537 \
     --ogmios-ws-port=1538 \
     --utxorpc-port=50151 \
     --rich-port=1543
   ```

5. Start the snapshot comparison runtime through `start-side-by-side` or `start-snapshot` so the
   evidence bundle includes `runtime/snapshot.command`, `runtime/snapshot.environment.properties`,
   snapshot route captures, and comparison verdicts. Final validation does not accept an
   undocumented already-running snapshot process. Use another alternate port set:

   ```sh
   snap_root=/home/angerman/cardano-bean/db/preview/db/ledger
   snap="$(for d in "$snap_root"/*/; do [ -f "$d/state" ] && echo "$d"; done \
     | awk -F/ '{print $(NF-1), $0}' | sort -n | tail -1 | cut -d' ' -f2-)"
   bash "$bundle/bin/bean-index" \
     --backend=snapshot \
     --snapshot="${snap%/}" \
     --network=preview \
     --relay-host=preview-node.play.dev.cardano.org \
     --relay-port=3001 \
     --relay-magic=2 \
     --kupo-port=1642 \
     --ogmios-port=1637 \
     --ogmios-ws-port=1638 \
     --utxorpc-port=50161 \
     --rich-port=1643
   ```

6. Capture LSM direct-port smoke output:

   ```sh
   mkdir -p lsm-smoke-preview
   curl -fsS http://127.0.0.1:1542/health | tee lsm-smoke-preview/kupo-health.json
   curl -fsS http://127.0.0.1:1542/matches | tee lsm-smoke-preview/kupo-matches.json
   curl -fsS 'http://127.0.0.1:1543/cnt/tokens?limit=0' | tee lsm-smoke-preview/rich-cnt-tokens.json
   curl -fsS http://127.0.0.1:1543/dex/pools | tee lsm-smoke-preview/rich-dex-pools.json
   curl -fsS -H 'Content-Type: application/json' \
     -d '{}' \
     http://127.0.0.1:50151/utxorpc.v1alpha.sync.SyncService/ReadTip \
     | tee lsm-smoke-preview/utxorpc-readtip.json
   curl -fsS -H 'Content-Type: application/json' \
     -d '{"jsonrpc":"2.0","method":"queryNetwork/tip","id":1}' \
     http://127.0.0.1:1537/ \
     | tee lsm-smoke-preview/ogmios-tip.json
   ```

   Note: public Caddy routes use `/rich/cnt/tokens` and `/rich/dex/pools`; direct Rich server ports
   use `/cnt/tokens` and `/dex/pools`.

7. Capture the same status/body files from the snapshot comparison runtime.

8. Compare:

   - HTTP response status for every checked route.
   - JSON top-level shape for every checked route.
   - Selected counts where snapshot and LSM are expected to match.
   - LSM served tip is at or newer than the LSM manifest tip.
   - DEX route is available and returns a list or explicit empty result, not 404.

9. Restart the LSM runtime and repeat the direct-port smoke checks. Confirm the runtime reuses the
   same `readlink -f /srv/bean-index/lsm/preview/current` and manifest hash.

10. Exercise live follow for at least one block:

    - Record Ogmios or UtxoRPC tip before waiting.
    - Wait for a followed preview block.
    - Record tip again and confirm slot advancement.
    - Run `scripts/bean-index-preview-smoke.sh fetch-tip-block` or
      `scripts/bean-index-preview-smoke.sh wait-live-follow` to capture UtxoRPC `FetchBlock`
      evidence for the followed block through the volatile block store surface.

11. Exercise rollback inside the live window. Preview cutover is blocked until either a safe
    synthetic rollback or an observed rollback has evidence proving overlay and projection state
    return to the pre-rollback values. Store the required rollback bundle under `rollback/`:
    `before-tip.json`, `after-tip.json`, `before-overlay.json`, `after-overlay.json`,
    `before-projection.json`, `after-projection.json`, and `event.log`, with matching
    `rollback-evidence.properties` slot/source fields. The controlled N2N driver contract and
    operator flow are documented in
    [`preview-lsm-rollback-driver.md`](../runbooks/preview-lsm-rollback-driver.md).

12. Switch preview public service to LSM using the deployment module default. Do not remove snapshot
    data.

13. Repeat restart, live-follow, and rollback-window checks after public cutover. Then run
    `scripts/bean-index-preview-smoke.sh finalize-post-cutover` so those artifacts are copied into
    the dedicated `post-cutover/` evidence namespace.

14. Run `scripts/bean-index-preview-smoke.sh snapshot-after` to capture post-cutover snapshot
    service evidence and compare it with the pre-cutover snapshot baseline.

15. Record the complete evidence bundle in a new report under `lode/reports/`.
    When `scripts/bean-index-preview-smoke.sh write-lode-report` succeeds, run
    `scripts/bean-index-preview-smoke.sh complete-validated-todos` with the same `OUT_DIR` and
    `REPORT_FILE`. Todo completion refuses to mark the report item complete until the final OKF
    report file exists.

16. If the harness started alternate-port runtimes, stop them with
    `scripts/bean-index-preview-smoke.sh stop-started-runtimes` after evidence capture is complete.

**Acceptance Criteria:**

- All smoke routes pass on LSM.
- No public API route is intentionally removed.
- Operators have a documented snapshot rollback path.

## Suggested Commit Sequence

Completed:

1. `feat(bean-index): persist lsm projection snapshots`
2. `test(bean-index): validate lsm projection bundle compatibility`
3. `refactor(bean-index): extract block projector mutations`
4. `test(bean-index): pin projector parity across backends`
5. `feat(bean-index): add rocksdb backend`
6. `ops(bean-index): default deployment module to lsm`

Remaining:

1. `docs(bean-index): record preview lsm smoke results`

## Verification Checklist

Run after each implementation workstream:

```sh
nix develop -c gradle :bean-index:test
nix develop -c make verify-rules
nix develop -c make docs-check
```

Run before preview cutover:

```sh
curl -fsS http://127.0.0.1:<kupo-port>/health
curl -fsS http://127.0.0.1:<kupo-port>/matches
curl -fsS -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","method":"queryNetwork/tip","id":1}' \
  http://127.0.0.1:<ogmios-port>/
curl -fsS 'http://127.0.0.1:<rich-port>/cnt/tokens?limit=0'
curl -fsS http://127.0.0.1:<rich-port>/dex/pools
```
