---
type: ADR
title: "ADR-0023 — L2: versioned ledger handles (CoW diff layers over shared settled runs)"
---

# ADR-0023 — L2: versioned ledger handles (CoW over shared runs)

- **Status:** Accepted — the L2 layer sketched in
  [ADR-0022](0022-layered-utxo-storage-engine.md); L2.1/L2.2 buildable now,
  L2.3 (fork-path integration) and L2.4 (Leios) staged + gated.
- **Date:** 2026-06-24
- **Related:** [ADR-0022](0022-layered-utxo-storage-engine.md) (the engine; L1 is
  the default live UTxO). Research: the upstream V2 reference digest below
  (`ouroboros-consensus` LedgerDB V2) + `IntersectMBO/lsm-tree`.

## Context

L1 (`LsmUtxoStore`, ADR-0022) is a **single** live-UTxO handle: one memtable over
a stack of immutable runs (`AtomicReference<List<RunRef>>`). A reorg is handled by
**rollback-replay** — the live overlay undoes the orphaned blocks' diffs and
re-applies the winning fork's. Two things make that insufficient as bean's scope
grows:

1. **Competing forks replay.** bean already tracks competing chains as k-bounded
   header windows per peer (`CandidateFragment`); chain selection picks the best.
   But the *ledger* side has one handle, so switching forks means undo+redo of up
   to `k` blocks of UTxO diffs — wasted work that scales with reorg depth.
2. **Leios needs many cheap speculative states.** Pipelined IB/EB application and
   competing/speculative ledger states (≥1000 TPS) need *many* concurrent ledger
   versions, each cheap to fork and bounded in memory — not one mutable handle.

cardano-node solved this with **LedgerDB V2**: each ledger state is a small value
plus a `LedgerTablesHandle` into a shared backing store, and a fork is an **O(1)
copy-on-write `duplicate`** of the handle. ADR-0022 anticipated this ("L1's
read/write API is handle-shaped from day one … a generalisation, not a rewrite").

### Upstream V2 reference (digest)

`ouroboros-consensus` `Storage/LedgerDB/V2/LedgerSeq.hs`, `…/Forker.hs`, `…/Backend/{LSM,InMemory}.hs`:

- **`LedgerTablesHandle`** — `duplicate` (O(1) CoW), `duplicateWithDiffs`,
  `read(keys)`, `close`. **`Forker`** wraps it for an evaluation-at-a-point:
  `forkerPush(diff)`, `forkerCommit` (atomic swap into the main DB),
  `forkerClose`.
- **CoW** = the **immutable backing store** (LSM runs) is *shared*; only a small
  **diff map** (`TxIn → insert/delete`) is per-version. `duplicate` ref-counts the
  shared runs; it must be **O(1)** (a hard contract — else memory explodes).
- **`LedgerSeq` = `AnchoredSeq`**: an anchor (≥k, immutable) + ≤k volatile
  `StateRef`s (one per block = state + handle). `prune` advances the anchor when a
  block becomes immutable; commit splits the main seq at the fork intersection and
  joins the winner's suffix, closing the orphaned handles.
- **Pitfalls** (from the code): `duplicate` MUST be O(1); Java needs **GC or
  explicit ref-counting** for shared runs; **diffs are not commutative across a
  hard-fork's encoding change**; don't close a run a live handle still reads;
  watch lock ordering on the open-handles lock.

## Decision

Add **L2: versioned ledger handles** as an immutable **diff-layer chain over the
shared, settled L1 runs**.

```
LedgerHandle  =  (head : OverlayLayer | null)   ──parent──▶ … ──▶ (anchor)
                          │ each layer = immutable { key → Present|Tombstone } at a slot
                          ▼ read fall-through
                 LsmUtxoStore   (the SHARED, SETTLED backing: immutable runs)
```

- **`OverlayLayer`** — immutable: a small map of `(txId,ix) → Present(bytes)|Tombstone`
  (one block's diffs, byte-leaf like L1) tagged with its slot, plus a `parent`
  pointer. Sharing a layer is sharing a pointer; dead layers are GC-reclaimed.
- **`LedgerHandle`** — `(OverlayLayer head, LsmUtxoStore settled)`.
  - `read(txId,ix)` walks the layer chain newest→oldest; the first `Present`/
    `Tombstone` wins; on fall-through it consults `settled.lookup` (the shared
    runs). O(depth ≤ k) + the run lookup.
  - `apply(diffs, slot)` → a **new** handle with a prepended layer (O(diffs)).
  - `duplicate()` → a new handle sharing the same `head` + `settled` — **O(1)**.
- **Why the shared backing is safe without manual ref-counting.** *Settled* data
  (≥k deep) is **never rolled back** (k is the max reorg depth), so **every fork
  agrees on it** and reads the *current* `LsmUtxoStore` runs. L1 compaction is
  **data-transparent** (a merge yields the same key→value), so no handle ever
  holds a frozen, deleteable run list — the run-deletion hazard dissolves. Only
  the volatile (<k) diff layers are per-handle, and those are immutable + GC'd.
- **Anchor / flush (L2.2).** When the oldest volatile layer's slot is ≥k below the
  *common* fork point (so all live handles share it and it can never be rolled
  back), **fold it into a settled run** via `LsmUtxoStore` and drop it from every
  chain (advance the anchor). Total memory = the volatile diff layers (bounded by
  `k × the live forks' divergence`) + the shared settled backing.
- **Byte-leaf sidesteps the era pitfall.** bean's layers + runs store **opaque
  TxOut bytes** (ADR-0012/0022), not era-typed values, so the "diffs not
  commutative across a hard-fork encoding change" hazard does not arise — a
  Dijkstra TxOut and a Conway TxOut are just bytes at a key.

### Staged plan

| Stage | Scope | Status |
|---|---|---|
| **L2.1** | `OverlayLayer` (immutable) + `LedgerHandle` read/apply/duplicate over a settled `LsmUtxoStore`. +/- + a differential property test (handle view == reference map; duplicate independent). | now |
| **L2.2** | Anchor/flush: fold the settled-prefix layers into runs; bound the chain; reclaim dead forks. Heap-bound property + crash/regression tests. | now |
| **L2.3** | Wire handles into the follow/fork path — *switch* handles on a `CandidateFragment` reorg instead of rollback-replay. | gated (fork-choice soak) |
| **L2.4** | Leios speculative handles (pipelined IB/EB application over duplicated handles). | gated (Leios milestone) |

## Consequences

- A reorg becomes **O(1) handle switch** instead of O(reorg-depth) undo+redo; Leios
  gets cheap, bounded speculative states. The handle API is the V2-shaped seam
  ADR-0022 promised.
- L2 **reuses** L1 unchanged as the settled backing — no rewrite. The volatile
  state migrates from L1's single memtable to per-handle layers at L2.3.
- More moving parts (the layer chain, the anchor). Mitigated by immutability
  (lock-free reads, GC lifetime) + the byte-leaf/settled-is-stable invariants that
  remove the upstream's ref-counting + era hazards.

## Alternatives considered

- **Keep rollback-replay (status quo).** Rejected: O(reorg-depth) per switch; no
  path to Leios's many speculative states.
- **Mutable per-fork memtables (copy on fork).** Rejected: `duplicate` is O(n),
  violating the V2 O(1) contract; memory multiplies with forks.
- **Explicitly ref-count runs (the LSM-lib model).** Not needed in Java: settled
  data is stable + shared, so handles read the current runs and GC reclaims the
  immutable layers. We keep the option open if L2.3 ever freezes run snapshots.
