# ADR-0010 — UTxO/LedgerDb off-heap store via MemorySegment (FFM)

- **Status:** Accepted — design. Awaiting implementation.
- **Date:** 2026-06-10
- **Related:** [ADR-0006](0006-off-heap-storage.md) (parent — high-level direction), [ADR-0008](0008-confine-native-access.md) (native access confined to `crypto-ffi-sodium` + `storage`)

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

## Phased implementation

### Stage 1: UTxO replacement (cheapest, highest impact)
1. Create `MmappedUtxo` class implementing the same interface as the current
   HashMap-based UTxO.
2. On `LedgerDb` construction, mmap `utxo.dat` and `utxo_data.dat` from the
   snapshot directory.
3. All UTxO reads go through binary search on the mmap'd index.
4. UTxO writes (apply block diffs) append to a write buffer; periodic
   compaction merges the buffer into the index.
5. Gate: unit tests pass unchanged.

### Stage 2: LedgerDb diff persistence
1. Extend `MmappedUtxo` with a write-ahead log for block diffs.
2. On `rollbackTo`, replay diffs in reverse from the log.
3. Gate: rollback tests pass with mmap'd state.

### Stage 3: Full sync test
1. Sync a full Preview epoch with mmap'd UTxO. Verify RSS < 1 GB (target).
2. Gate: `make ci-local` green; memory profile shows bounded heap.

## Consequences

- `storage` module gains `--enable-native-access` (already anticipated by
  ADR-0008). No other module changes required.
- Binary search on mmap'd index replaces HashMap — negligible perf impact
  (UTxO lookups are not the bottleneck; script evaluation is).
- Disk space: ~8 GB for UTxO index (100M entries × 84 bytes) + variable data.
  Acceptable for server deployment.
- Recovery: files are crash-consistent by design (append-only, mmap). Write
  buffer flush on graceful shutdown.
