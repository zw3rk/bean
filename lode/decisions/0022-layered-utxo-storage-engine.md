---
type: ADR
title: "ADR-0022 — Layered UTxO/ledger storage engine (a minimal LSM over MemorySegment)"
---

# ADR-0022 — Layered UTxO/ledger storage engine (a minimal LSM over MemorySegment)

- **Status:** Accepted — generalises ADR-0010's single immutable base into a
  multi-run LSM for the live UTxO; staged (L1 now, L2/L3/L4 at their milestones).
  **L1 is the DEFAULT live-UTxO path as of 2026-06-24**, after a ≥1-epoch
  byte-exact + bounded-RSS soak vs a stock cardano-node oracle (Preview epoch
  1337→1338: zero tip/pparams/utxo/header/phase-1/gov divergence; bean heap held
  ~650 MiB / RSS ~1.5 GiB under `-Xmx2g` while following). The proven on-heap
  `SnapshotUtxo` overlay (and the `UtxoViewConformanceTest` guard) were then
  **retired** once L1 also passed a broad equivalence gate — `SnapshotUtxo` ≡
  `SnapshotUtxoLsm` byte-for-byte over 300 blocks incl. the flush/compaction
  machinery — so `SnapshotUtxoLsm` is now the sole live-UTxO path.
- **Date:** 2026-06-23 (flipped to default 2026-06-24)
- **Related:** [ADR-0006](0006-off-heap-storage.md) (off-heap direction),
  [ADR-0010](0010-off-heap-ledger-storage.md) (off-heap UTxO base — this is its
  generalisation), [ADR-0008](0008-confine-native-access.md) (native confinement),
  [ADR-0011](0011-bean-index-component.md) (indexer = L3),
  [ADR-0012](0012-era-agnostic-architecture.md) (era-agnostic value bytes).
  Research: [`lode/research/storage/utxo-offloading.md`](../research/storage/utxo-offloading.md);
  upstream `IntersectMBO/ouroboros-consensus` UTxO-HD tech report (Coutts, *"Storing
  the Cardano ledger state on disk"*, 2025) and `IntersectMBO/lsm-tree`.
  Plan: [`lode/plan/utxo-lsm-engine.md`](../plan/utxo-lsm-engine.md).

## Context

ADR-0010 moved the **base** UTxO off-heap (`storage/RawUtxoStore`: a sorted,
mmap'd index over raw TxOut bytes) and layers post-snapshot mutations in an
on-heap overlay (`node-app/.../SnapshotUtxo`: `created` + `spent` + a bounded
`history`). Stages 1–4 landed; the base is no longer the ~24 GB heap blocker.

Two facts make that design insufficient for bean's *current* scope:

1. **The overlay is unbounded.** `SnapshotUtxo.created`/`spent`
   (`SnapshotUtxo.java:77,79`) accumulate **every** post-snapshot created/spent
   entry and are **never folded back into the base** (the 200-block `writeOverlay`
   is a disk *checkpoint*, not a heap eviction). Over a long Preview/mainnet or a
   from-genesis sync the overlay *becomes* the new ~24 GB blocker — so ADR-0010
   Stage 5's "RSS < 1 GB on a full sync" gate **cannot be met** by today's design.
2. **The base rebuild is O(n).** It is regenerated wholesale only on re-snapshot.
   A following node that must keep up with the chain cannot afford an O(n) rewrite
   (≈100 M entries at mainnet) on the hot path.

Bean's scope has also grown well past "validating relay": **from-genesis multi-era
sync to tip at scale**, **experimental Leios** (≥1000 TPS, pipelined IB/EB
application, competing/speculative ledger states), and **indexers**. Each adds
requirements (high write throughput, multiple cheap writable ledger versions, a
volatile window that does not blow the heap, address/history projections, a hard
RAM budget independent of the OS page cache).

Why an LSM, and why now: the upstream Coutts report lists eight reasons the LMDB
B-tree backend is unsuitable and an LSM-tree is required; cardano-node has since
**retired V1 + LMDB** in favour of an LSM (LedgerDB V2), Amaru uses **RocksDB**,
Dingo uses **Badger** — the whole validating-node ecosystem converged on the
**LSM-tree family** for the large mutable UTxO. Critically, **bean is one
structural step from an LSM**: `RawUtxoStore` already *is* an immutable sorted run
(an SSTable); `SnapshotUtxo`'s overlay already *is* a memtable. What is missing is
(a) more than one on-disk run, (b) a flush that turns the settled memtable into a
run, (c) a bloom filter per run, (d) incremental tiered compaction.

## Decision

We will evolve bean's UTxO/ledger storage into a **layered engine**, built as a
**dependency-free minimal LSM** over the Foreign Function & Memory API
(`MemorySegment`/`Arena`):

```
L4  Bounded byte-budget cache  (hot→LRU→cold)          — hard RAM budget (Coutts R8), constrained boxes
L2  Versioned ledger handles   (CoW over shared runs)   — Leios / the k-fork window
L1  Live-UTxO LSM (storage, byte-leaf):
      memtable ─► bloom-filtered sorted runs(.idx/.dat/.bloom) ─► incremental tiered compaction
      values COPIED (era-agnostic raw TxOut bytes); newest-wins, pluggable resolve
L3  Indexer projections (optional, deployment-gated)    — addr→TxIn, history; offset-refs into full-archive L0
L0  Durable block log = source of truth AND WAL: chunked block CBOR + txid→(chunk,offset,len) index; prunable
```

Locked design choices:

- **L1 lives in `storage` and is byte-oriented** (keys `(txId,ix)`, opaque
  `byte[]`/tombstone values). Block decoding stays in the ledger modules; this
  keeps `storage` a clean leaf and lets the same engine serve every era.
- **Values are COPIED into runs, not stored as offset-refs into blocks.** Bean
  prunes history (ADR-0020); a ref into a pruned block would dangle, and resolving
  a ref to a cold/old UTxO pulls a whole block for ~60 bytes (severe read
  amplification). cardano-node's LSM and Amaru's RocksDB both copy. Offset-refs are
  an **L3-only** technique (full-archive indexer, locality-friendly reads).
- **Two flush triggers.** *Stability flush* (data ≥ `k` deep → immutable run,
  never rolled back) is the current-scope mechanism that bounds heap. *Budget
  flush* (volatile window exceeds a heap budget → **slot-range-tagged, discardable**
  runs) is the Leios extension that keeps heap bounded at ≥1000 TPS.
- **Recovery by replay.** The durable block log (L0) is the WAL: on open, load the
  manifest's runs (flushed at slot S), then replay L0 blocks S→tip to rebuild the
  memtable. No separate UTxO WAL. (The overlay checkpoint becomes a fast-resume
  optimisation, not a correctness dependency.)
- **Concurrency = immutability + virtual threads.** Runs are immutable
  (shared `Arena`) → lock-free concurrent reads; the memtable is the sole mutable
  structure with the existing single-writer (follow loop) contract; readers see a
  consistent snapshot via an `AtomicReference<View>` swap; compaction runs on a
  background virtual thread and publishes after fsync.
- **Bloom hashing is free.** TxIn keys are Blake2b-256 hashes (uniformly random),
  so the per-run bloom's `k` hash functions are derived from disjoint bit-slices of
  the txId (Kirsch–Mitzenmacher double hashing) — no extra hashing.
- **`resolve` is pluggable** (newest-wins for the insert-once/delete-once UTxO
  today; leaves the seam for monoidal combine when stake/reward tables eventually
  move to disk — Coutts R3/R5).
- **L1's read/write API is handle-shaped from day one** (a single handle now) so L2
  (Leios) is a generalisation, not a rewrite — mirroring cardano-node V2's
  `LedgerTablesHandle.duplicate`.

## Consequences

- **Heap is bounded by the memtable budget, not the UTxO size** — GC cost is flat
  across 0→100 M entries and 7→1000 TPS. This is bean's (Java) analogue of the
  report's "~7 GB churning heap → GC CPU" concern, controlled by one knob.
- Unblocks **ADR-0010 Stage 5** (RSS-bounded full sync) and the from-genesis
  **"to-tip at scale (off-heap)"** blocker; positions bean to *apply* (not only
  relay) Leios.
- `storage` gains `--enable-native-access` (ADR-0008 anticipated this); the lossy
  `MmappedUtxo` + `LedgerDbBlockSink` are retired and the `storage → ledger-conway`
  back-edge dropped (byte-leaf restored).
- More moving parts (bloom, manifest, compaction scheduler, recovery-by-replay).
  Mitigated by staging behind the existing **byte-exact-vs-stock-node** oracle and
  RSS gates, and by reusing proven pieces (`RawUtxoStore` → a run, the overlay → a
  memtable).
- No new runtime dependency — consistent with the crypto-only dependency policy and
  "we build our own … storage."

## Alternatives considered

- **Embed RocksDB (JNI) / Badger / LMDB.** Rejected: a heavyweight native runtime
  dependency beyond the crypto-only policy, re-introduces the OS-page-cache coupling
  the Coutts report criticises (R8), and violates build-own-storage. We copy the
  ecosystem's *engine choice* (LSM), not its dependency.
- **Keep one base + an unbounded overlay (status quo).** Rejected: it is the
  current blocker; cannot do from-genesis-to-tip or Leios.
- **Wholesale periodic base rebuild (OneShot full compaction).** Rejected: an O(n)
  pause stalls a following node at mainnet/Leios scale. The upstream `lsm-tree`
  makes the same point — `OneShot` is *linear* worst-case; `Incremental` is
  *logarithmic*. We use incremental tiered compaction.
- **Dingo-style offset-refs for the consensus UTxO.** Rejected for L1 (prune-dangle
  + cold-read amplification); adopted only for L3.
- **V1-style heap diff-sequence for the volatile window** (bean's current shape).
  Rejected for Leios: ~7 GB heap at 1000 TPS. Use on-disk CoW handles (the V2
  model) at L2.
