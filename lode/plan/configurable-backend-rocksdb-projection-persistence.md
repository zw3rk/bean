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

Status: **implemented (core)** · Owner: bean-index · Gate: blocks the RocksDB Production-Readiness Gate.

> **Landed (2026-07-02).** The persist + restore seam is implemented (a teammate added
> `writeProjectionBundle`/`loadProjectionBundle`), and the reopen path is now crash-safe:
> `RocksDbBackendFactory.open` **reconciles** a lagging bundle instead of throwing
> (`manifestTip < indexTip` within the retained rollback window → `index.rollbackTo(manifestTip)`;
> the read-only `RocksDbIndex.canRollbackTo` probes without mutating; too-stale → a **projection-only
> catch-up** re-folds just the trackers over the ImmutableDB (`ProjectionBootstrapCatchup`,
> `open(opts, decoder)`), preserving the index; ImmutableDB doesn't cover the gap → `resetToEmpty` /
> `--allow-missing-projections` degrade). A **periodic checkpointer**
> (`RocksDbProjectionCheckpointer`, `--rocksdb-projection-persist-seconds` default 300) keeps the
> on-disk bundle within the rollback window so the cheap roll-back path is the norm. Proven in
> production: preprod self-healed the tip-mismatch crash-loop on reopen. Regression tests:
> `Regression_rocksdb_projection_bundle_lag_crashloop`, `_stale_catchup`.

Operational update, 2026-07-01: `idx.kalxas.com` preview hit the production failure mode this
plan is meant to close. The live RocksDB projection manifest tip lagged the RocksDB index tip, so
`bean-index-preview.service` failed closed on reopen. The service was restored with a runtime
systemd override to `BEAN_BACKEND=lsm`; do not remove that override or reboot the host until the
live preview RocksDB projection bundle is repaired or rebuilt.

The experimental RocksDB backend reaches tip and serves point/secondary reads at
parity with LSM, but after a reopen it reports `projections=empty/degraded`
(`BeanIndexMain.java:182-183`). This document scopes *why*, the design space, a
recommended approach, a task breakdown, the rollback/recovery semantics, the
test strategy, and how it fits alongside the in-flight perf-tuning work.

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

**The gap is on both sides:**

- **Restore-side:** `RocksDbBackendFactory.open` hard-codes `ProjectionSeed.EMPTY`
  (`RocksDbBackendFactory.java:50`). The three rehydration calls in
  `BeanIndexMain` are each guarded by `projectionSeed.bundle().ifPresent(...)`
  (`:281`, `:296-297`, `:303`), so with an empty bundle none execute — the
  trackers start empty. (Contrast `LsmBackendFactory.java:55,173`, which returns
  `new ProjectionSeed(true, snapshots, Optional.of(bundle))`.)
- **Write-side:** the only projection-bundle writer is `writeLsmBuildArtifacts`
  (`BeanIndexMain.java:377-409` → `ProjectionBundleStore.writeBundle`), reachable
  only under the gate `"lsm".equals(--backend) && --build` (`BeanIndexMain.java:91`).
  There is no RocksDB `--build`/persist path and no projection write anywhere in
  `RocksDbIndex` (its `Cf` enum, `RocksDbIndex.java:95`, has only UTxO/index
  families — no handle/dex/ledger CF).
- **On reopen** the RocksDB index restores its tip and resumes backfill *after*
  that tip (`resumeAfter = index.tip()`), so the live projections only ever see
  blocks applied *after* reopen — there is no from-genesis re-fold to rebuild
  them. Hence "empty/degraded".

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
   handle, ledger/governance) must report "warming" until the projections have
   caught up to the served tip; point/secondary UTxO routes are unaffected.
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
- [ ] Investigate the `librocksdbjni` SIGSEGV (`FailIfCfHasTs`, ForkJoinPool
      workers) seen in the preview run. Determine whether RocksDB
      iterators/handles are shared across virtual/FJP threads without
      synchronization. A backend that crashes under concurrency cannot pass the
      readiness gate regardless of projections. (Separate doc/issue.)

**Phase 1 — restore-side seam (smallest useful step):**
- [ ] Add a settled-frontier bundle reader/validator for the RocksDB backend
      (reuse `ProjectionBundleStore.readBundle` + a RocksDB manifest, mirroring
      `LsmBackendFactory.validateProjectionBundle`).
- [ ] Change `RocksDbBackendFactory.open` to return a populated `ProjectionSeed`
      when a valid bundle is present; keep `EMPTY` + `--allow-missing-projections`
      as the dev bypass.
- [ ] On open, run the projection-only catch-up `(bundleTip, immutableTip]` from
      the ImmutableDB, then hand off to live follow.
- [ ] Gate projection-backed routes behind a "projections warming" readiness flag
      until caught up to the served tip.

**Phase 2 — write-side checkpointing:**
- [ ] Add a settled-frontier checkpoint trigger in the RocksDB serving runtime
      (every N settled blocks + on graceful shutdown), writing the four snapshots
      via `ProjectionBundleStore.writeBundle` into `<rocksdb-dir>/projections/`
      with a manifest (name/version/tip/sha256), written atomically (tmp + rename)
      and only at a settled tip.
- [ ] Make checkpoint + manifest update crash-safe (a half-written checkpoint must
      be ignored in favour of the previous valid one).

**Phase 3 — rollback / deep-recovery:**
- [ ] Confirm in-window rollback works via the trackers' existing undo logs.
- [ ] On a rollback below the last checkpoint, re-fold projections from the
      checkpoint to the new tip (reuse the Phase-1 catch-up path).

**Phase 4 — tests + gate (see §6).**

## 5. Rollback & recovery semantics

- The bundle is **only ever written at a settled (immutable) tip**, so it is never
  itself rolled back — identical invariant to LSM (`rollbackBelowSettledTip` for
  *projections* is effectively false even though the RocksDB *index* journal can
  go deeper).
- In-window rollbacks are serviced by each tracker's bounded in-memory undo log
  (already implemented; e.g. `LedgerProjection.java:100,330-342`).
- A rollback below the volatile window (or a cold open) is serviced by **re-fold
  from the last checkpoint** — the same code path, so there is one recovery
  mechanism, not two.
- Because the RocksDB index may sit ahead of the restored projections during the
  re-fold, route gating (§2.4) prevents serving inconsistent projection answers.

## 6. Test strategy (synthetic-first, per project convention)

- [ ] **Codec reuse** is already covered by the LSM bundle round-trip tests; add
      a RocksDB-dir variant asserting the same bytes.
- [ ] **Restore parity:** build a small fixture chain, run RocksDB to a settled
      tip, checkpoint, reopen, and assert each projection's query surface equals a
      same-chain `InMemoryIndex`/LSM oracle (DEX pools/trades, handle ownership,
      ledger pool params + governance).
- [ ] **Re-fold correctness:** checkpoint at S, advance to T, reopen, assert
      projections at T match the never-restarted run (synthetic ground truth — no
      external oracle needed).
- [ ] **Rollback parity:** in-window and below-checkpoint rollbacks vs the oracle.
- [ ] **Crash safety:** kill mid-checkpoint; assert the previous valid bundle is
      used and the node still converges.
- [ ] **Negative:** corrupt / tip-mismatched / version-incompatible bundle fails
      closed before binding (mirror the existing LSM manifest tests).
- [ ] **Preview restart soak** alongside LSM, recorded in `lode/reports/`.

## 7. Production-Readiness Gate additions

Extend the gate in `configurable-backend-rocksdb-follow-on.md` (§Production-Readiness
Gate) with:
- [ ] Projection persistence implemented (or explicitly scoped out) — DEX, handle,
      and ledger projection query parity holds **after reopen**, not only on a
      fresh fold.
- [ ] The `librocksdbjni` concurrency SIGSEGV is root-caused and fixed (Phase 0).

## 8. Open questions

1. **Checkpoint cadence vs cost** — N blocks? epoch boundary? size-triggered?
   Pick from a measured serialize-cost of the ledger/handle snapshots.
2. **Volatile-tail source on cold open** — re-fold the `(immTip, indexTip]`
   volatile portion from live follow (re-synced from peers, like LSM's overlay),
   or persist enough to avoid waiting? Start with live follow (simplest).
3. **Should the RocksDB index tip be capped at the settled frontier** (so index
   and projections share one recovery point), trading a little volatile-read
   freshness for a simpler single-tip model? Decide with the index owner.
4. **Holder projection unification** — once the teammate's holder CFs land, decide
   whether the holder projection joins the bundle or stays Option C.

## 9. References

- Gap evidence: `RocksDbBackendFactory.java:50`, `BeanIndexMain.java:91,182-183,281,296-297,303,377-409`, `RocksDbIndex.java:95`.
- LSM reference: `LsmBackendFactory.java:55,113-174`, `backend/ProjectionBundleStore.java`, `IndexBackend.java:35-37`, `ProjectionSeed.java:29-34`.
- Projections: `HandleIndex.java`, `dex/DexPoolTracker.java`, `dex/DexTradeTracker.java`, `LedgerProjection.java`.
- Sibling plans: `configurable-backend-rocksdb-follow-on.md`, `configurable-backend-bean-index-todos.md` (Workstreams 1 & 3).
- Profiles: `lode/reports/2026-06-29-bean-index-rocksdb-lsm-profile.md` (§Projection Persistence Gap), `lode/reports/2026-06-30-bean-index-query-profile.md`.
