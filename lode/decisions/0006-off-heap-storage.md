---
type: ADR
title: "ADR-0006 — Off-heap storage: implement, or rescope the claim"
---

# ADR-0006 — Off-heap storage: implement, or rescope the claim

- **Status:** Accepted — direction (1), staged. The settled block store no longer holds block bytes
  on the heap (done — see Update); the UTxO/LedgerDb off-heap store is the remaining milestone work.
- **Date:** 2026-06-08 (raised by sweep #2 from the full-codebase review,
  `lode/review/2026-06-08_1_full-codebase-review.md`, finding **C-1**)

## Context

CLAUDE.md states a defining goal: *"Large state lives off-heap / on-disk (mmap via
the Foreign Function & Memory API)"* — a Cardano node with a small memory footprint,
the differentiator versus the canonical node's ~24 GB resident UTxO.

The codebase review found this is **not yet realised**: `storage/ImmutableDb` and
`ledger-conway/LedgerDb` hold the chain and ledger state on the **Java heap**.
`VolatileDb` is the only store that reads bytes back from disk. Consequence: memory
grows linearly and unbounded with chain/UTxO size — an OOM on any real sync, and the
small-footprint architecture is, today, aspirational rather than implemented.

This did not block M1–M3 (devnet/short syncs fit in heap; the gates passed), but it
blocks the stated footprint goal at Preview/mainnet scale.

## The decision

Two coherent directions; the owner picks one:

1. **Implement off-heap storage (realise the goal).** Back the ImmutableDB chunk
   files, indices, and the UTxO/LedgerDB store with `MemorySegment` over
   `FileChannel.map` (FFM), keeping only recent diffs (≤ k) and in-flight data on
   heap. Sizeable, milestone-scale work (its own design + ADRs); confines
   `--enable-native-access` to `storage` (already the plan in ADR-0002 / the module
   architecture). Delivers the differentiator.

2. **Rescope the claim (accept on-heap for now).** Update CLAUDE.md to describe the
   current on-heap reality and defer off-heap to a named future milestone, so the
   docs stop overstating the architecture. Cheap; honest; abandons the footprint
   differentiator until later.

## Recommendation

Pursue **(1)** as the next major milestone after the current goal — it is the
project's defining value proposition and ADR-0002 already anticipates it — but treat
it as owner-gated milestone work, not a tech-debt-sweep fix (too large for a
time-boxed sweep). Until it lands, keep CLAUDE.md honest about the on-heap reality
(a one-line caveat), so we neither silently ship the wrong thing nor quietly drop the
goal.

## Consequences

- Until resolved, footprint-sensitive work (large Preview/mainnet sync, the
  continuous-RSS harness from the plan) will surface the on-heap limit; size test
  fixtures accordingly.
- The other review findings (durability/fsync C-2; the HIGH correctness items —
  unsigned-64 overflow, witness-set completeness, ChainSync tip deadlock) are tracked
  in the review and addressed as their own focused changes, not folded into this ADR.

## Update (2026-06-08) — block store off the heap

Direction (1) is accepted and started with the cheapest, highest-leverage piece: the **settled
block store** (`storage/ImmutableDb`). Its in-memory indices now hold a small `Entry` per block —
the hash plus the header/body **file offsets and lengths** — and the block bytes are **read back
from disk on demand** (the same shape `VolatileDb` already used). So `ImmutableDb` heap is bounded by
the block *count*, not the chain's byte size; a long sync no longer grows the heap with every
block's bytes. Behaviour and the public `StoredBlock` API are unchanged (existing ImmutableDb /
ChainDb tests pass); reads now do a positional `FileChannel.read`, and the publish order (bytes
fsync'd, then the entry) keeps concurrent reads safe.

**Still pending (the larger half):** the UTxO / `LedgerDb` store is the ~24 GB item and remains
heap-resident — backing it (and ultimately the block files/indices) with `MemorySegment` over
`FileChannel.map` (FFM, confined to `storage`) is the next storage milestone. Until that lands,
CLAUDE.md carries a one-line caveat so the footprint claim is not overstated.

**The index half — DONE (`bean-index` at genesis scale).** The from-genesis indexer
([bean-index-from-genesis.md](../plan/bean-index-from-genesis.md) §3.8) now folds every era from
genesis into a whole-history index that lives **off heap**: `storage.OffHeapHashMap` — a *mutable*,
file-backed memory-mapped hash map/multimap (open-addressing slot table + append log, `put`/`add`/
`getAll`/`forEachLive`), the mutable complement to the immutable `IndexSegment`/`RawUtxoStore` — backs
`bean-index`'s `OffHeapIndex` (matches + 8 secondary indexes + side tables, all off heap). `--off-heap-dir`
folds the chain with bounded heap (the OS pages the sparse map files) and serves every surface via the
`QueryIndex` seam; a differential test pins it equal to the on-heap `InMemoryIndex`. So direction (1) is
now realised for the indexer. **Still the node's half:** the live UTxO/`LedgerDb` store remains
heap-resident (the ~24 GB item) — that is the remaining milestone work; `OffHeapHashMap` is a reusable
primitive for it.
