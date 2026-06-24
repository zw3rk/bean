---
type: ADR
title: "ADR-0024 — Growable off-heap maps (self-sizing tables + record arenas)"
---

# ADR-0024 — Growable off-heap maps (self-sizing tables + record arenas)

- **Status:** Accepted — implemented (`OffHeapHashMap` table rehash-grow #145 + `.dat`
  remap-grow #146; `OffHeapIndex` seeds small and grows). Proven on the mainnet
  from-genesis fold.
- **Date:** 2026-06-24
- **Related:** [ADR-0021](0021-indexer-memory-rca.md) (the off-heap index this backs);
  #144 (the from-genesis fold was I/O-bound), #145 (dense tables), #146 (growable `.dat`).
  Research: this is our own mmap hash map + arena; the dense-growth lesson mirrors why
  standard `HashMap`/`ArrayList` grow from small rather than pre-size to a guess.

## Context

The off-heap index ([ADR-0021](0021-indexer-memory-rca.md)) keeps the whole-history match set,
its secondary indexes, and side tables in memory-mapped `OffHeapHashMap`s, so the Java heap does
not grow with the chain. Each map is **two files**:

- **`.tbl`** — the open-addressing slot array (`fingerprint ‖ recPtr`), **random-access** (a probe
  hashes to `fingerprint & (capacity-1)`).
- **`.dat`** — the **append-only** record arena (`keyLen ‖ key ‖ valLen ‖ value ‖ nextPtr`, plus
  #136 value-only chain records). Records are addressed by absolute byte offset and never move.

Originally **both were fixed-size**, sized at creation from `expectedMatches`: overflowing either
threw a clear "full" error to re-create larger. Two problems surfaced on the mainnet fold:

1. **Scoping is fragile.** You had to guess `--off-heap-capacity` up front; a too-small guess
   wasted a multi-hour fold with "data full" / "table full".
2. **A table sized for the final count is *slow* long before it's full (#144/#145).** Because the
   `.tbl` is probed at random, sizing it for ~414M keys scatters the few-**million** early keys
   across a multi-GB table: the working set is the *whole* table from the start. With the index ≫
   RAM this is **page-fault-bound** — the fold crawled at ~70–200 blk/s, CPU 85 % idle, SSD
   saturated (8,700 random reads/s). Measured at 40 %: `matches.tbl` = 9.5 GB (scattered).

## Decision

Make **both files grow on demand**, seeded small, with mechanisms matched to their access patterns.
`expectedMatches` becomes a vestigial hint; the index sizes itself.

### `.tbl` — grow by **rehash** (because it is random-access)
A slot's position depends on `capacity`, so growing changes positions ⇒ **rehash**: map a 2× table,
re-insert every `(fingerprint, recPtr)` from the old slots, swap, free the old table's arena. O(N)
per grow, **amortised O(1)** (geometric, at load 0.75). Crucially, **seed small (64 K slots)** so the
table stays *dense* — sized to keys-so-far, not the final count.

### `.dat` — grow by **remap** (because it is append-only)
Records never move and are addressed by absolute offset, so growing needs only a **larger mapping
over the same file**: the existing bytes stay put, every `recPtr`/`nextPtr` stays valid. **No rehash,
no data copy** — map the file larger (chunked: double to 1 GB, then +1 GB), close the old mapping,
swap. The page cache is shared across mappings of one file, so writes through the old mapping are
visible through the new with no flush.

Each `.tbl` and `.dat` gets its **own `Arena`**, so either can be replaced and the old one freed
independently on its grow.

## Performance analysis

### Cost of the `.tbl` rehash-grow
O(N) copy per doubling, ~log₂N grows ⇒ ~2N re-inserts total over the map's life (~828M for a 414M-key
table, a few seconds). The rehash touches only the slot arrays (not `.dat`); near the end both old +
new tables are the working set and fit RAM, so it runs at memory speed. **The payoff dwarfs the
cost:** dense growth keeps the working set ≈ the current key count. Measured on the mainnet fold —
at 40 %, dense `matches.tbl` = **512 MB** vs scattered = **9.5 GB**, and the fold ran at **35,000
blk/s (CPU-bound)** vs **~200 blk/s (page-fault-bound)** — **~175×**. The fold is CPU-bound (CBOR
decode + Blake2b key hashing) for the bulk of the chain, hitting RAM pressure only near the very end
where the dense tables genuinely approach their full size.

### Cost of the `.dat` remap-grow
**O(1) per grow** — a remap syscall pair, *no data copy* (records don't move). ~tens to ~120 grows
over a 120 GB arena, each microseconds: negligible. The **access pattern is unchanged** (records at
the same offsets; sequential appends + random head-record reads), so the grow has **no page-fault
impact**. Footprint: the mapping tracks the actual data (~120 GB) instead of a huge sparse ceiling
(~307 GB) — same *physical* (sparse either way; only touched pages are resident), smaller *virtual*,
and a **cleaner apparent file size** (≈ actual, not a 307 GB sparse file that confuses `ls`/backups).

### Why `.dat` grow is fundamentally cheaper than `.tbl` grow
`.tbl` positions depend on `capacity` ⇒ grow must rehash (O(N) copy). `.dat` positions are absolute
offsets ⇒ grow just remaps (O(1)). So growing the data is *strictly cheaper* than growing the table,
which we already accepted. **Net: both grows are amortised-cheap and dwarfed by the dense-growth
page-fault savings.**

## Consequences

- **Hands-off.** No capacity to guess; the index grows from nothing. `--off-heap-capacity` /
  `expectedMatches` is a vestigial, ignored hint (kept for caller compatibility).
- **No mid-fold "full" failure** — a long fold can't be wasted by a bad estimate.
- The `OffHeapHashMap` is now a *growing* mmap structure, not fixed-size; `.tbl`/`.dat` each have
  their own arena.
- **Single-threaded ownership is required** (a grow swaps the segment; no concurrent reader of the
  old segment may exist). The from-genesis fold is single-threaded — holds. The live tip uses the
  on-heap, rollback-aware `InMemoryIndex`, not this.
- Crash mid-fold leaves a stale header (count/dataEnd persisted on close/flush, not per-op); a fold
  is rebuildable (re-fold, not resume), so that is acceptable.

## Alternatives considered

1. **Fixed-size + scope up front (status quo).** Requires guessing capacity, risks "full" mid-fold,
   sizes the random `.tbl` for the worst case (page-fault-bound), leaves huge sparse files. Rejected.
2. **Grow the `.tbl` but keep `.dat` a sparse ceiling.** The intermediate state (#145): tables grow
   dense (the speed win) but `.dat` still needs scoping. Superseded by also growing `.dat` (hands-off).
3. **Size every map to its *final* per-map cardinality (no dense growth).** Shrinks the *total* index
   but **not the fold speed** — the random working set is still the full (scattered) tables. Measured:
   ~same ~200 blk/s. Rejected; dense growth is the actual lever.
4. **`mremap` (Linux in-place remap).** Not exposed by Java's FFM; not portable. Rejected.
5. **One combined file (header + tbl + dat).** The two have different growth semantics (rehash vs
   remap) and a `.tbl` rebuild would disturb appended `.dat`; the split keeps each grow simple. Rejected.
6. **An LSM (sorted-run) index instead of a hash index.** Sequential, batched writes are I/O-friendly
   even ≫ RAM (CPU-bound regardless of density), but it is a different structure and the analytics
   index's point-query pattern fits a hash map. The bean already has an LSM for the *UTxO*
   ([ADR-0022](0022-layered-utxo-storage-engine.md)); the analytics index stays a hash map. Out of scope.
