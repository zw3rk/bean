---
type: ADR
title: "ADR-0020: Configurable history truncation (chunked block store + pruning)"
---

# ADR-0020: Configurable history truncation (chunked block store + pruning)

<!-- Numbered 0020 (next free on master). The in-flight leios branch also targets
     0020; whichever integrates second renumbers (cf. the ADR-0011/0012 cross-branch
     note). -->

- **Status:** Accepted — **implemented** on branch `history-truncation-2`. The chunked
  `ImmutableDb` (segments + O(1) prune), `RetentionPolicy`/`SealPolicy`/`Pruner`, the relay
  origin-intersect fix, and the CLI wiring into `Main`/`FullNodeMain` **and the real
  from-genesis engine** (`FromGenesisSyncMain`) are done; storage + node-app suites green.
- **Date:** 2026-06-22
- **Related:** [ADR-0006](0006-off-heap-storage.md) (off-heap storage — the *"no epoch
  chunking"* this delivers); [ADR-0018](0018-genesis-sync-full-historical-validation.md) +
  [../plan/sync-from-genesis.md](../plan/sync-from-genesis.md) (the from-genesis engine this
  prunes behind); [ADR-0004](0004-conway-snapshot-bootstrap.md) (snapshot bootstrap — why
  settled blocks aren't replayed). Execution detail: [../plan/history-truncation.md](../plan/history-truncation.md).

## Context

The settled block store `storage/ImmutableDb` was a **single append-only file**
(`db/<net>/immutable`) — records `[blockNo, slotNo, hash, header, body]`, a heap offset
index, plus (M8-net #30) a persisted `<db>.idx` sidecar for fast open and a batched-fsync
`append(…, fsync)`/`sync()` for the from-genesis bulk loader. It **grows without bound** with
chain length — both the file and the heap index — which contradicts the small-footprint goal
(ADR-0006) and means a long follow, and especially a **from-genesis sync** (genesis→tip builds
the whole history), eventually fills the disk. The UTxO/ledger artifacts are bounded by UTxO
size, not history; the block store is the one unbounded grower.

We want **configurable retention** — keep the last 7 / 14 / 30 days (or epochs/slots), GC
older — so the footprint is bounded, for the snapshot-bootstrapped follow **and** the
from-genesis sync ("GC while catching up to the tip").

**Why pruning settled blocks is safe.** Settled blocks deeper than `k` are never rolled back
and never needed to reconstruct state: the snapshot path bootstraps the UTxO and applies blocks
*forward* (checkpointing the overlay); the from-genesis engine (`ChainStore`/`MultiEraReplay`)
builds its ledger **forward from the live stream** and **never re-reads stored blocks**
(`resumePoint()` is the tip). Their only remaining consumers are serving history to peers
(relay) / a local client (N2C). Pruning makes bean a non-archival ("pruned") node — it serves
from its retention horizon forward, not from genesis. That is the accepted cost.

## Decision

Replace the single-file `ImmutableDb` with a **chunked (segmented) block store** and add a
**configurable retention policy** that GCs whole segments below a horizon — preserving every
existing `ImmutableDb` capability (batched fsync, fast-open index, `blockCount`).

1. **Safety invariant.** Horizon = the *older* of the slot-age cutoff (`tipSlot − windowSlots`)
   and the k-floor (automatic — `ImmutableDb` only holds ≥k-deep blocks). Pruning is
   **whole-segment**: a straddling segment is kept intact (retention rounds up to a segment
   boundary), and the **active (tail) segment — which holds the tip — is never pruned**, so the
   tip and the rollback window always survive.

2. **Segmented store.** `ImmutableDb` manages a directory of `seg-NNNNNNNN.dat` files; the
   active segment is appended to (with the batched-fsync overload), rolling over per
   `SealPolicy`. A **segment-aware `<dir>/index` sidecar** (written on close) preserves master's
   fast open — loaded and verified against the actual segment files (size/id mismatch ⇒ scan).
   **GC = `unlink` of segments whose `lastSlot < horizon`** — O(1), no rewrite, transient
   headroom ≈ one segment. Lock-free reads stay safe against a concurrent prune via a
   `Segment` inflight/`retired` handshake. Legacy single-file stores migrate to the layout on
   first open.

3. **Retention + chunk config.** `--history-retention <months|days|hours|epochs|slots|none>`
   (default **archival**) and `--immutable-chunk <512MB|1GB|1epoch|Nslots|Nh>` (default
   **512 MB + epoch-break**) on `Main`/`FullNodeMain` (via `NodeConfig`) and
   `FromGenesisSyncMain`. A background **`Pruner`** runs from startup, frontier-relative (our
   settled tip), so it prunes **during catch-up and at runtime** — near-constant space
   throughout. On the snapshot path it caps the horizon at the **UTxO-overlay checkpoint** so a
   restart's resume point is never pruned; the from-genesis path needs no floor (the engine
   never re-reads stored blocks).

4. **Relay correctness.** `ChainDbChainReader.findIntersect` offers `Point.ORIGIN` only when
   `chainDb.holdsGenesis()`; a snapshot-bootstrapped / front-pruned node returns
   `IntersectNotFound` for an origin-only sync instead of serving its oldest block as the
   block-after-origin (a broken `prevHash` chain). Caught-up peers (recent points) are
   unaffected.

## Consequences

- **+** On-disk **and** heap-index footprint bounded by the retention window; a from-genesis
  sync reaches the tip in near-constant disk instead of storing all of history.
- **+** GC is O(1) segment `unlink` — no rewrite, no transient disk doubling, crash-clean (the
  directory is the source of truth; a stale sidecar falls back to a scan).
- **+** All of master's `ImmutableDb` capabilities are preserved (batched fsync, fast-open
  sidecar, long `blockCount`), so the from-genesis throughput and startup costs don't regress.
- **−** bean with pruning is **non-archival**: it can't serve far-behind peers/clients from
  genesis. Opt-in and accepted.
- **−** A storage-engine rewrite (segment roll/seal, segment-aware sidecar, refcount unlink) —
  real surface, mitigated by an API-preserving refactor (the prior `ImmutableDb`/`ChainDb` +
  relay suites pass) and a one-time file migration.

## Alternatives considered

- **Repack (copy-compact the single file).** Needs **~2× the retention window** transiently
  (old + compacted file coexist before the atomic rename), defeating the small-disk purpose;
  O(filesize) I/O per prune; throwaway. Rejected.
- **In-place front-truncate / `PUNCH_HOLE`.** Not crash-safe without a journal, or Linux-only
  with stale offsets. Rejected.
- **Pure per-epoch sealing as the default.** Whole-chunk GC floors retention at ~1 epoch
  (≈5 days on mainnet) and the store spans eras with different epoch lengths (Byron 21600 vs
  Shelley 432000). Kept as a configurable option; the default is a byte budget (+ epoch-break on
  the snapshot path).
