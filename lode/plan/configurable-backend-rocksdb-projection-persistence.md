---
type: Plan
title: "RocksDB Projection Persistence — Scope & Plan"
---

<!--
Apache-2.0; Moritz Angermann <moritz@zw3rk.com>, zw3rk pte. ltd.
Detailed plan for closing the RocksDB projection-persistence gap.
Companion to lode/plan/configurable-backend-rocksdb-follow-on.md and the
"Workstream 3: RocksDB Backend" checklist in configurable-backend-bean-index-todos.md.
-->

# RocksDB Projection Persistence — Scope & Plan

Status: **implemented / preview-validated** · Owner: bean-index · Gate: no longer blocks the
RocksDB default on `idx.kalxas.com`; keep the LSM backend available as fallback/comparison.

Operational update, 2026-07-01: `idx.kalxas.com` preview hit the production failure mode this
plan is meant to close. The live RocksDB projection manifest tip lagged the RocksDB index tip, so
`bean-index-preview.service` failed closed on reopen. The service was restored at that time with a
runtime systemd override to `BEAN_BACKEND=lsm` until a repaired live projection bundle could be
validated end-to-end.

Operational update, 2026-07-02: commit `5cc00bc154` added stale-manifest repair and periodic
projection checkpoints. Preview RocksDB was repaired on `idx.kalxas.com`, the temporary
`BEAN_BACKEND=lsm` drop-in was removed, and post-restart local/public health checks passed. Evidence:
[`../reports/2026-07-02-bean-index-rocksdb-projection-repair.md`](../reports/2026-07-02-bean-index-rocksdb-projection-repair.md).

Current slice: RocksDB is the default backend target on `idx.kalxas.com`; LSM remains only as a
fallback/comparison backend for validation and incident recovery.

> **Coordination (read first).** A teammate is actively tuning RocksDB in a
> separate working copy (`~/Projects/iohk/cardano-bean-rocksdb-profile-work`,
> uncommitted). Their work owns `RocksDbIndex` leaderboard/holder code and adds
> its *own* persisted holder-count projection (CFs `ASSET_ADDRESS_QTY`,
> `ASSET_HOLDER_COUNT`, `rebuildHolderProjection()`). **This plan deliberately
> targets only the broad DEX/handle/ledger `ProjectionSeed` bundle, not the
> holder analytics**, and its single integration point in `RocksDbIndex` is the
> seed returned by the factory — so it can land without colliding with their
> edits. Sync on the `RocksDbBackendFactory.open` signature before implementing.

---

## 1. The gap, precisely (verified from code)

bean-index maintains four rollback-aware **projections** folded from the chain,
decoupled from the index:

| Projection | Defined | Holds |
|---|---|---|
| Handle | `HandleIndex.java:50` | handle→address ownership timeline |
| DEX pools | `dex/DexPoolTracker.java:49` | latest `PoolState` per pool |
| DEX trades | `dex/DexTradeTracker.java:51` | per-pair volume stats + bounded recent-trades ring |
| Ledger | `LedgerProjection.java:53` | pools/VRF, metadata, delegations, DReps, governance state |

The seam between projection logic and storage is a single SPI method,
`IndexBackend.projections() -> ProjectionSeed` (`IndexBackend.java:35-37`;
`ProjectionSeed = {complete, snapshots, Optional<Bundle>}`, `ProjectionSeed.java:29-34`).

**The gap has moved:**

- **Restore-side:** `RocksDbBackendFactory.open` now validates a RocksDB
  projection manifest, validates bundle snapshots, and returns a populated
  `ProjectionSeed` for valid bundles. `--allow-missing-projections` remains the only
  development bypass.
- **Write-side:** RocksDB runtime now writes projection checkpoints via
  `BeanIndexMain.subscribeRuntimeProjectionCheckpoints` and
  `BeanIndexMain.persistRuntimeProjections` using `--rocksdb-projection-checkpoint-slots`
  / `--rocksdb-projection-checkpoint-sec` (default 1000 slots / 60s), plus shutdown.
- **On reopen:** when manifest tip is behind index tip and `--immutabledb` is available,
  `RocksDbBackendFactory.open` invokes `RocksDbProjectionRepair.repairStaleBundle`
  to replay the manifest-to-index tail from `ImmutableDbBackfill` into all four trackers.
  If replay source is missing, startup fails closed.

For reference, the LSM model is: write the four snapshots **once** as
deterministic CBOR sidecar files under `<lsm-dir>/projections/` at the settled
**base tip** during an offline `--build` fold; on open, validate (tip + SHA-256)
and `restore()` them, then **re-fold the volatile tail from live follow**
(trackers subscribe to the `ChainEventBus`). Snapshots deliberately exclude the
in-memory rollback undo log (`LedgerProjection.java:57`, `HandleIndex.java:65`);
`restore()` clears it and pins the tip to the baseline, so projections can only
roll back within the live post-restore window. This is the contract RocksDB must
match.

## 2. Requirements / invariants

1. **Atomic cross-projection tip.** All four restored projections must share one
   tip (the `Bundle` compact constructor enforces this) and that tip must be a
   settled point ≤ the index tip.
2. **Survive reopen** without re-folding from genesis: cold-start projection
   recovery must be bounded (seconds–minutes), not a full historical replay.
3. **Roll back in lockstep** with the index within the volatile window; below it,
   re-derive rather than corrupt.
4. **Never serve stale projection answers.** Projection-backed routes (DEX,
   handle, ledger/governance) report "warming" until the projections have caught
   up to the served tip.
5. **No regression** to LSM or snapshot backends; reuse their codecs/contracts.

## 3. Design options

### Option A — periodic CBOR bundle checkpoint + re-fold on open (recommended for the complex projections)

Mirror LSM, but checkpoint **during serving** instead of once at build:

- Reuse `ProjectionBundleStore` (`backend/ProjectionBundleStore.java`) to write
  the four snapshots into `<rocksdb-dir>/projections/` at the **settled
  frontier** (the immutable tip, ≥ k behind the volatile tip), on a cadence
  (every N settled blocks / epoch boundary) and best-effort on graceful shutdown.
- `RocksDbBackendFactory.open` reads + validates the bundle and returns a
  populated `ProjectionSeed` (the *only* `RocksDbIndex`-adjacent change, at the
  factory seam — no `RocksDbIndex` edits).
- On open: `restore()` at bundle tip S, then **re-fold settled blocks `(S, immTip]`
  from the ImmutableDB** into the trackers (a projection-only catch-up pass,
  reusing `ImmutableDbBackfill` to feed the projection bus, *not* re-applying to
  the index), then subscribe to live follow for the volatile tail — exactly the
  LSM "settled baseline + live tail" shape. Re-fold cost is bounded by the
  checkpoint interval.

*Pros:* maximal reuse (codec, manifest, SHA validation, snapshot/restore APIs all
exist); keeps projections opaque (no decomposition of the rich Handle timeline /
DEX ring / governance state); rollback invariant identical to LSM (bundle always
at a settled tip, never rolled back). *Cons:* periodic full-state serialization
cost; a bounded re-fold on every cold start; transient "warming" window for
projection routes after reopen.

### Option B — native projection column families in the WriteBatch

Decompose each projection into RocksDB CFs and write projection mutations into
the **same per-block `WriteBatch`** as the index, with inverse ops in the
rollback journal (the pattern Workstream 3 already uses for the index, and the
pattern the teammate uses for holder counts).

*Pros:* atomic with the index at the exact tip; no re-fold gap; rollback unified
with the index journal; crash-exact. *Cons:* large — requires rewriting each
tracker's persistence and decomposing nested structures (timelines, ring
buffers, governance state) into row schemas + inverse ops; changes the projection
abstraction. Disproportionate for the rich projections.

### Option C — rebuild-on-open from the persisted index

For any projection **derivable from the already-persisted index/UTxO**, skip
persistence entirely and rebuild it at open from the index (a bounded scan), with
a schema-version guard. This is exactly what the teammate's `rebuildHolderProjection()`
does for holder counts.

*Pros:* no checkpoint, no bundle, trivially correct. *Cons:* only works for
projections that are a pure function of current index state; the DEX trades ring,
handle *history* timeline, and governance vote/proposal state are **not**
reconstructable from the UTxO index alone (they need block history), so Option C
cannot cover them.

### Recommendation — a hybrid, decided per projection

| Projection | Reconstructable from index? | Recommended path |
|---|---|---|
| Holder counts (teammate's) | yes | **C** (already in progress — not ours) |
| DEX pools (latest `PoolState`) | latest state only | **A** (or C if a pool-state CF is added) |
| DEX trades (volume + ring) | no (needs history) | **A** |
| Handle (ownership timeline) | no (needs history) | **A** |
| Ledger / governance | no (needs cert + vote history) | **A** |

Adopt **Option A** for the four `ProjectionSeed` projections (reusing the LSM
bundle codec), and leave holder analytics to Option C under the teammate. Revisit
Option B per-projection later only if checkpoint cost or cold-start re-fold time
becomes a measured problem.

## 4. Task breakdown (proposed Workstream 6)

**Phase 0 — de-risk (do first; may outrank projections):**
- [x] Investigate the `librocksdbjni` SIGSEGV (`FailIfCfHasTs`, ForkJoinPool
      workers) seen in the preview run. Root cause: the HTTP/RPC surfaces usually
      read under `synchronized(index)`, but `RocksDbIndex` did not enforce that
      monitor on its own public native-facing methods, so direct callers could race
      `close()` after the volatile `ensureOpen()` check and while RocksDB handles or
      iterators were still in use. Fix: `RocksDbIndex` now monitor-guards its public
      `LiveIndex`/`QueryIndex`/leaderboard surface, and a reflection regression keeps
      new public native-facing methods from bypassing that boundary.

**Phase 1 — restore-side seam (smallest useful step):**
- [x] Add a settled-frontier bundle reader/validator for the RocksDB backend
      (reuse `ProjectionBundleStore.readBundle` + a RocksDB manifest, mirroring
      `LsmBackendFactory.validateProjectionBundle`).
- [x] Change `RocksDbBackendFactory.open` to return a populated `ProjectionSeed`
      when a valid bundle is present; keep `EMPTY` + `--allow-missing-projections`
      as the dev bypass.
- [x] On open, run the projection-only catch-up `(manifestTip, indexTip]` from
      `ImmutableDb` using `RocksDbProjectionRepair`, then hand off to live follow.
- [x] Gate projection-backed routes behind a "projections warming" readiness flag
      until caught up to the served tip.

**Phase 2 — write-side checkpointing:**
- [x] Add a settled-frontier checkpoint trigger in the RocksDB serving runtime
      (every N slots / M seconds + on shutdown), writing the four snapshots
      via `ProjectionBundleStore.writeBundle` into `<rocksdb-dir>/projections/`
      with a manifest (name/version/tip/sha256), written atomically (tmp + rename).

**Phase 3 — rollback / deep-recovery:**
- [x] Confirm in-window rollback works via the trackers' existing undo logs.
- [x] Confirm rollback below the last checkpoint is covered by the same
      projection replay path.

**Phase 4 — tests + gate (see §6).**

## 5. Rollback & recovery semantics

- In-window rollbacks before a restart are serviced by each tracker's bounded in-memory undo log
  (already implemented; e.g. `LedgerProjection.java:100,330-342`) and are covered by
  `BeanIndexProjectionAssemblyTest.rocksDbProjectionCheckpointPersistsLiveRollbackTarget`.
- A restored checkpoint has no live undo log. If the canonical RocksDB index rolls back below that
  restored projection tip, checkpoint persistence now detects the projection/index tip mismatch and
  rebuilds the projection bundle to the post-rollback `index.tip()` when `--immutabledb` retains
  history from origin; otherwise it marks projection-backed APIs not ready instead of serving stale
  DEX, ledger/governance, or historical handle answers.
- Rollback to origin clears the RocksDB projection manifest and restores empty runtime projections,
  so restart does not fail on an above-tip sidecar.
- Projection-backed routes are gated by an explicit readiness flag: degraded RocksDB/LSM opens
  continue serving Tier-1 canonical queries, while DEX, ledger/governance, and historical handle
  routes report warming/unavailable until a complete projection bundle is present.

## 6. Test strategy (synthetic-first, per project convention)

- [x] **Codec reuse:** projection bundle write/read round-trips are tested for RocksDB
      using the existing `ProjectionBundleStore` and runtime persistence paths.
- [x] **Restore parity:** build a small fixture chain, run RocksDB to a settled
      tip, checkpoint, reopen, and assert each projection's query surface equals a
      same-chain `InMemoryIndex` oracle (DEX pools/trades, handle ownership, ledger
      pool params + governance). Coverage includes handles, DEX pool/trade state,
      ledger pool params, delegation, DRep, proposal, vote, and vote-anchor state.
- [x] **Re-fold correctness:** checkpoint at S, advance to T, reopen, and verify
      bundle repair/recover completes to index tip from stale manifest state.
- [x] **Rollback parity:** in-window rollback checkpointing, checkpoint-crossing
      replay/rebuild mechanics, and rich projection query-surface parity are covered.
- [x] **Crash safety:** projection snapshots are content-addressed and immutable
      under the manifest; a regression simulates a crash before manifest replacement
      and verifies startup keeps using the previous valid bundle.
- [x] **Negative:** corrupt / tip-mismatched / version-incompatible bundle fails
      closed before binding (mirror the existing LSM manifest tests).
- [x] **Preview restart smoke:** side-by-side restart evidence and fixed override policy
      are required before removing `BEAN_BACKEND=lsm` fallback.

## 7. Production-Readiness Gate additions

Extend the gate in `configurable-backend-rocksdb-follow-on.md` (§Production-Readiness
Gate) with:
- [x] Projection persistence implemented (or explicitly scoped out) — RocksDB persists
      and replays `handle`, `dex`, and `ledger` projections; explicit
      `--rocksdb-repair-projections` and checkpoint controls are available.
- [x] Repair the live `idx.kalxas.com` preview RocksDB projection bundle, restart with
      RocksDB selected, and record post-restart evidence before removing the temporary
      `BEAN_BACKEND=lsm` override.
- [x] The `librocksdbjni` concurrency SIGSEGV is root-caused and fixed (Phase 0).

## 8. Open questions

1. **Checkpoint cadence vs cost** — N blocks? epoch boundary? size-triggered?
   Pick from a measured serialize-cost of the ledger/handle snapshots.
2. **Volatile-tail source on cold open** — current path is manifest replay
   `(manifestTip, indexTip]` from `ImmutableDb` at open time; evaluate whether
   live-follow replay from LSM-style overlay should remain as a fallback.
3. **Should the RocksDB index tip be capped at the settled frontier** (so index
   and projections share one recovery point), trading a little volatile-read
   freshness for a simpler single-tip model? Decide with the index owner.
4. **Holder projection unification** — once the teammate's holder CFs land, decide
   whether the holder projection joins the bundle or stays Option C.

## 9. References

- Gap evidence: `RocksDbBackendFactory.java`, `BeanIndexMain.java`,
  `RocksDbProjectionRepair.java`, `ProjectionBundleStore.java`.
- LSM reference: `LsmBackendFactory.java:55,113-174`, `backend/ProjectionBundleStore.java`, `IndexBackend.java:35-37`, `ProjectionSeed.java:29-34`.
- Projections: `HandleIndex.java`, `dex/DexPoolTracker.java`, `dex/DexTradeTracker.java`, `LedgerProjection.java`.
- Sibling plans: `configurable-backend-rocksdb-follow-on.md`, `configurable-backend-bean-index-todos.md` (Workstreams 1 & 3).
- Profiles: `lode/reports/2026-06-29-bean-index-rocksdb-lsm-profile.md` (§Projection Persistence Gap), `lode/reports/2026-06-30-bean-index-query-profile.md`.
