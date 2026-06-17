---
type: ADR
title: "ADR-0010 — UTxO/LedgerDb off-heap store via MemorySegment (FFM)"
---

# ADR-0010 — UTxO/LedgerDb off-heap store via MemorySegment (FFM)

- **Status:** Accepted — implementation in progress. **On-disk format revised
  2026-06-10** (see "Format decision" below): the base store is a sorted index
  over **raw value bytes**, not the fixed decomposed record this ADR first
  proposed.
- **Date:** 2026-06-10
- **Related:** [ADR-0006](0006-off-heap-storage.md) (parent — high-level direction), [ADR-0008](0008-confine-native-access.md) (native access confined to `crypto-ffi-sodium` + `storage`)

## Format decision (revised) — sorted index over raw bytes

The base store is implemented as `storage/RawUtxoStore.java`: a sorted
memory-mapped index (`utxo.idx`) over a raw value-byte segment (`utxo.dat`).
Keys are `(txId[32], ix)`; values are the **raw Conway TxOut CBOR kept
verbatim**. Lookup is an O(log n) binary search over the mmap'd index. This
**supersedes** the fixed decomposed record (`coin | addr_hash | …`) sketched in
"Architecture" below, which is kept for historical context.

Why raw bytes beat the decomposed record (the metrics that decided it):

| | sorted index over raw bytes (chosen) | fixed decomposed record |
|---|---|---|
| Index entry | `txId(32)·ix(8)·offset(8)·len(4)` = **52 B** | `txId·ix·coin·cred·off·len` ≈ **89 B** |
| Value data | reuse the snapshot's own bytes — **0 duplication** | must keep raw bytes *and* the decomposed fields |
| Build | one scan + sort; **no per-output decode** | decode every TxOut, then re-serialise |
| Correctness | **byte-exact** with the node oracle (M6a zero-divergence gate) | re-encoding risks divergence unless it *also* stores the raw bytes |
| Coupling | byte-oriented → `storage` stays a clean leaf (no `ledger-conway`) | needs ledger types to decompose |

It also fixes a latent bug in the prototype `MmappedUtxo`: that class maps via
`MappedByteBuffer`, whose `int` offsets overflow past 2 GiB — it cannot map a
mainnet-scale index. `RawUtxoStore` maps via `MemorySegment` (64-bit offsets).
`MmappedUtxo` (lossy — drops multi-assets, mislabels script credentials) is to
be retired once `RawUtxoStore` backs the live UTxO.

## Context

ADR-0006 accepted direction (1): implement off-heap storage to realise
cardano-bean's defining small-footprint differentiator. The settled block store
(`ImmutableDb`) was already moved off-heap (reads block bytes from disk on
demand). The **UTxO map and LedgerDb** remain heap-resident — the ~24 GB
component that blocks Preprod/Mainnet sync.

ADR-0008 confined `--enable-native-access` to `crypto-ffi-sodium` and
anticipated adding `storage` when it uses mmap. This ADR defines the design for
that step.

## Architecture

### Data structures on disk

```
utxo.dat          — mmap'd UTxO index: [txId (32B) | index (8B) | addr_hash (28B) | coin (8B) | offset (8B)]*
utxo_data.dat     — mmap'd UTxO value data: Address bytes + multi-asset entries
ledger_diff.dat   — mmap'd diff history: serialised LedgerDiff entries
```

- `utxo.dat` is a sorted array of fixed-size entries (84 bytes each). Lookup by
  txIn is binary search O(log n). Insert is append + merge sort.
- `utxo_data.dat` stores variable-length data (address bytes, multi-asset
  entries). Offsets in the index point here.
- `ledger_diff.dat` stores the last k diffs as a ring buffer. Each diff is
  CBOR-encoded.

### Memory mapping

```java
// UTxO index: mmap the entire file for random access
MemorySegment utxoIndex = arena.mapFrom(fileChannel, READ_WRITE, 0, utxoFileSize);
// UTxO data: mmap on demand or full
MemorySegment utxoData = arena.mapFrom(fileChannel, READ_WRITE, 0, dataFileSize);
```

- Use `Arena.ofShared()` for the mmap — lives as long as the node process.
- `FileChannel.map` returns a `MemorySegment` backed by OS virtual memory. Zero
  Java heap overhead. OS manages paging.
- Writes: copy-on-write semantics. New entries appended; old entries not
  mutated (UTxO is immutable for settled blocks).

### UTxO operations

| Operation | Current (HashMap) | Target (mmap index) |
|-----------|------------------|---------------------|
| `get(txIn)` | O(1) hash lookup | O(log n) binary search |
| `put(txIn, entry)` | O(1) hash insert | Append to end, periodic sort-merge |
| `remove(txIn)` | O(1) hash remove | Mark tombstone (next merge pass removes) |
| `containsKey(txIn)` | O(1) hash check | O(log n) binary search |

The O(log n) is acceptable — UTxO size ~100M entries, log₂(100M) ≈ 27
comparisons, each 32B compare, all in mmap'd memory (no syscalls after initial
page fault).

### LedgerDb diff history

Keep the last k diffs on heap (k = security parameter, typically 2160 for
Praos). Persist older diffs to `ledger_diff.dat`. On rollback beyond k,
reconstruct from on-disk history. This bounds heap to O(k * avgDiffSize) ≈ few
MB.

### Snapshot integration

`SnapshotLoader` already reads Mithril snapshot data via `MemorySegment`. The
loaded UTxO goes directly into the mmap'd files — no intermediate heap
allocation. The snapshot becomes the initial state of `utxo.dat` and
`utxo_data.dat`.

## Phased implementation (revised to the chosen format)

### Stage 1 — base store ✅ done
`storage/RawUtxoStore.java`: sorted mmap index over raw value bytes;
`build(dir, entries)` + `open(dir)` + O(log n) `get(txId, ix)`. Byte-oriented,
no ledger types. Gate: positive/negative unit tests + a jqwik differential
property vs a `HashMap` oracle — green.

### Stage 2 — live overlay ✅ done (no new code)
The base is immutable (the snapshot); the live UTxO mutates as blocks are
followed. The overlay over the base is `created (Input → raw TxOut bytes)` +
`spent (Set Input)` + a bounded undo log for rollback (reorg); a lookup is
overlay-first, then the base. This mechanism **already exists** as node-app's
`SnapshotUtxo` and is proven against a stock-node oracle on Preview (M4.3 — query
utxo kept current by followed blocks). It currently layers over the O(n) table
scan; **Stage 4** repoints its base lookups at `RawUtxoStore.get` so there is one
overlay over the O(log n) base. No second overlay is built.

### Stage 3 — bootstrap from the Mithril snapshot ✅ done
`node-app/.../RawUtxoBootstrap.fromTables`: scans the UTxO-HD `tables` CBOR map
of `MemPack TxIn → MemPack TxOut`, converts each value to Conway TxOut CBOR
(`MemPackTxOut.toConwayTxOut`, the same bytes queries return) via a lazy
iterator (only the current value on the heap), and feeds `RawUtxoStore.build`.
`storage` stays byte-oriented; the MemPack knowledge lives in node-app.

### Stage 4 — wire into queries + validation ✅ done (kills the heap blocker)
- **Validation:** `OverlayUtxoMap` (ledger-conway) layers the validator's
  mutations over an immutable base it never copies; `Mempool.setFullValidation`/
  `setTip` wrap the tip in it instead of `new HashMap<>(tipUtxo)`. The base is a
  `RawUtxoEntryView` (node-app) — a `Map<TxIn,UtxoEntry>` over `RawUtxoStore`
  that decodes each TxOut on demand (`ConwayTx.decodeTxOutEntry`). `FullNodeMain`
  hands that to the mempool instead of `SnapshotLoader.loadUtxo`'s heap map —
  the ~24 GB blocker is gone.
- **Queries:** `SnapshotUtxo.attachBaseStore` points by-txIn base lookups at
  `RawUtxoStore.get` (O(log n)) instead of the O(n) table scan; by-address still
  scans (no address index yet). Bytes returned are byte-identical to the scan.
- `FullNodeMain` builds the store once (cached under `db/<net>/utxo`, rebuilt
  only when `tables` is newer) and uses it for both paths.

### Stage 5 — full sync test (next; live)
1. Sync a full Preview/Preprod epoch on the off-heap UTxO. Verify RSS < 1 GB.
2. Gate: `make ci-local` green; memory profile shows bounded heap; N2C queries
   stay byte-exact vs the stock-node oracle. The gated `OffHeapUtxoCrossCheckIT`
   already proves the bootstrap+decode is byte-exact vs `loadUtxo` on a real
   snapshot; Stage 5 adds the live RSS + multi-epoch divergence run.

## Consequences

- `storage` module gains `--enable-native-access` (already anticipated by
  ADR-0008). No other module changes required.
- Binary search on mmap'd index replaces HashMap — negligible perf impact
  (UTxO lookups are not the bottleneck; script evaluation is).
- Disk space: ~8 GB for UTxO index (100M entries × 84 bytes) + variable data.
  Acceptable for server deployment.
- Recovery: files are crash-consistent by design (append-only, mmap). Write
  buffer flush on graceful shutdown.
