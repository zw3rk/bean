---
type: ADR
title: "ADR-0021 — Indexer memory: RCA and the path to a lean index"
---

# ADR-0021 — Indexer memory: RCA and the path to a lean index

- **Status:** Accepted — direction, staged (measure → fix → re-measure). The diagnostics +
  from-genesis profile precede the structural fix.
- **Date:** 2026-06-23

## Context

`bean-index` serves queries from an **on-heap** `InMemoryIndex`. Two symptoms:

- The **deployed mainnet indexer** (snapshot mode, 11.3 M UTxO) sits at **18.8 GB heap** /
  27.7 GB RSS against `-Xmx28g` — close enough to the cap to be a footprint risk.
- **`--from-genesis`** (folding the whole chain on-heap) **OOMs**.

Before optimizing we wanted to know *where the memory actually goes* — not assume. So we
profiled the **live** mainnet process (`jcmd <pid> GC.heap_info` + `GC.class_histogram`),
which is hard data, not a model.

## The data (live mainnet indexer, snapshot mode, 11.3 M UTxO)

`GC.heap_info`: **heap used 18.84 GB** (G1 committed 28 GB). RSS 27.7 GB ⇒ ~9 GB is off-heap
(the mmap'd snapshot/block files + metaspace + native), **not** heap.

Top of `GC.class_histogram`, with the component each class belongs to:

| # | class | instances | bytes | belongs to |
|---|-------|----------:|------:|------------|
| 1 | `[B` (byte[]) | 84.4 M | **5.05 GB** | raw bytes (txId/addr/hash) + hex-String key backings |
| 2 | `HashMap$Node` | 126.4 M | **4.04 GB** | entries of *all* maps (matches + secondaries + set members) |
| 3 | `[Ljava.util.HashMap$Node;` | 30.3 M | **3.02 GB** | the **30.3 M HashSet backing tables** |
| 4 | `java.util.HashMap` | 30.3 M | **1.45 GB** | the **30.3 M HashSet backing maps** |
| 5 | `io.iohk…index.Match` | 11.3 M | **0.63 GB** | **the UTxO set** |
| 6 | `java.util.HashSet` | 30.3 M | **0.48 GB** | the secondary-index value sets |
| 7 | `…conway.AssetId` | 18.7 M | **0.45 GB** | multi-asset |
| 8 | `java.lang.String` | 14.1 M | **0.34 GB** | hex keys (`byAddress`/`byCreatingTx`) |
| 10 | `io.iohk…index.OutputRef` | 11.4 M | **0.27 GB** | shared keys/refs |
| 11 | `java.math.BigInteger` | 6.6 M | **0.27 GB** | asset quantities |
| 12 | `…conway.Credential` | 6.8 M | **0.16 GB** | by-cred keys |
| 24 | `io.iohk…index.TxRecord` | **43.8 K** | **0.0014 GB** | `txById` (raw tx bodies) |

Grouped into components (of 18.8 GB):

- **Secondary indexes** `Map<K, HashSet<OutputRef>>` — HashSet (0.48) + backing HashMap (1.45)
  + backing `Node[]` tables (3.02) + their share of the 126 M nodes (~2.3) ≈ **~7.2 GB (≈38 %)**.
- **Raw `byte[]`** ≈ **5.0 GB (≈27 %)**, of which ~1.6 GB is **hex-`String` key backings**, ~1.4 GB
  is txId/address/block-hash, the rest asset names/datums/scripts.
- **Multi-asset data** (`AssetId`+`BigInteger`+`int[]`+`MultiAsset`) ≈ **~1.0 GB (≈6 %)**.
- **`OutputRef`/`Credential`/`String` objects** ≈ **~0.8 GB**.
- **The UTxO set itself (`Match` shells)** ≈ **0.63 GB (≈3 %)**.
- **`txById`** ≈ **0 GB** (snapshot mode doesn't fold txs).

## Root cause

**The UTxO set is not the problem — it is ~3 % of the heap.** The cost is **index overhead**:

1. **The secondary representation `Map<K, HashSet<OutputRef>>` (~38 %, ~7 GB).** Every distinct key
   gets a `HashSet`, and a `HashSet` is a full `HashMap` + `Node[]` table + nodes — **~163 B of pure
   overhead per key before any contents**. There are **30.3 M** of them. The histogram's matched
   triple (30.3 M `HashSet` ≈ 30.3 M `HashMap` ≈ 30.3 M `Node[]`) is the signature; `MultiAsset` uses
   `ImmutableCollections` (not `HashSet`), so these are unambiguously the secondary value-sets.
   The likely worst offender is **`byAsset`/`byPolicy`**: mainnet has **millions of unique native
   assets (NFTs)**, each landing in its own **singleton** `HashSet` (1 ref, ~163 B overhead). *(To be
   confirmed per-index — see Decision.)*
2. **Hex-`String` keys (~1.9 GB).** `byAddress`/`byCreatingTx` key by `HEX.formatHex(address)` — 14 M
   `String`s + ~1.6 GB of backing arrays — instead of the raw bytes.
3. **Duplicated `byte[]` (~0.4 GB).** The snapshot bootstrap puts the *same* snapshot-point 32-byte
   block hash into all 11.3 M `Match.createdAt`.

Our earlier guess that `txById` (tx bodies) dominates was **wrong for snapshot mode** (1.4 MB) —
caught precisely because we measured.

## From-genesis projection — `txById` dominates (the OOM scenario)

The snapshot breakdown does **not** carry over to `--from-genesis`, and one measured number proves it.
A from-genesis fold populates `txById` with **every** transaction — and the node's genesis→tip
validating sync measured the mainnet chain at **121.7 M transactions**. So on-heap:

- `txById` **per-tx overhead** alone — `TxRecord` (48 B) + `IndexPoint` (72 B) + the hex-`String`
  key (~144 B) + `HashMap$Node` (32 B) ≈ **~296 B × 121.7 M ≈ 36 GB** — which by itself **exceeds the
  entire 18.8 GB snapshot heap**, before a single tx-body byte.
- plus the retained **tx bodies** (`TxRecord.bytes`, ~300–500 B each) ≈ **another ~40–60 GB**.

So `txById` ≈ **70–100 GB** for a mainnet from-genesis fold — the **dominant** consumer, an order
above the secondary-index cost that dominates the *snapshot*. The from-genesis OOM is `txById`-driven;
the snapshot leak is secondary-index-driven. This is exactly why we measure the workload we are fixing
(and why fix 1 waits for the real fold).

> **Status of the real fold:** runnable. `FromGenesisSyncMain` (`node/sync`) does a **trustless
> from-genesis N2N sync** that builds a validated bean `storage.ImmutableDb` (`--db`, resumable, all
> eras, **no Mithril** — `~1 h` mainnet genesis→tip with good peers), which `bean-index --from-genesis
> --immutabledb=<db>` folds directly. No full-chain store sits on a box *yet*, so the step is **sync
> → fold**: build the `ImmutableDb` (#128), then profile the fold (#120) with the diagnostics binary +
> heap-dump-on-OOM. The 121.7 M number above is grounded in the node's *measured* genesis→tip sync;
> the real fold confirms it + measures the secondaries at all-history scale.

## Decision

1. **Measure, don't assume.** Add `memoryReport()` diagnostics (per-component exact counts) and
   **profile the `--from-genesis` OOM** (heap-dump-on-OOM) to ground the OOM scenario **before** the
   structural fix — from-genesis adds `txById` + spent history + more distinct keys, so the snapshot
   breakdown is only a hypothesis for it.
2. **Lean the on-heap index** (benefits the deployed snapshot indexers *and* the default path):
   - **Don't retain tx bodies in `txById`** — store only `(point, blockNo, blockIndex)` and serve the
     raw tx from the block store (`ImmutableDb`) on demand. **The from-genesis lever (~70–100 GB).**
   - **Compact secondary multimap** — replace the per-key `HashSet` with a singleton/array-backed
     value (most keys, especially NFT assets, hold exactly one ref). The snapshot lever (~7 GB).
   - **Byte-keyed indexes** — drop the hex-`String` keys (~1.9 GB).
   - **Object dedup** (#124): the block hash is *already* shared (the snapshot passes one
     `IndexPoint` to every match; live blocks share the block's point — the earlier ~0.4 GB
     duplicate-hash claim was verified **wrong**). The real duplicate: a spend builds a *second*
     `OutputRef` for the same output; reuse the canonical create-time ref instead (~0.5 GB / ~16 M
     `OutputRef`s on a from-genesis fold).

   *Priority differs by workload:* **from-genesis** is `txById`-dominated (fix the tx bodies first);
   the **snapshot** indexers are secondary-index-dominated (the compact multimap first).
3. **Off-heap for genesis scale** (ADR-0006 / #115). `--off-heap-dir` already backs matches +
   secondaries + `txById` in mmap'd `OffHeapHashMap`s (chained refs, no `HashSet`) — the
   from-genesis path. This RCA validates that direction *and* shows a cheaper on-heap win for the
   snapshot indexers that don't use it.

## Sequencing

`diagnostics → from-genesis profile → fixes (grounded by both datasets) → re-profile.` Fix 3 (share
hash) is cheap + snapshot-grounded and may land early; the invasive fix 1 waits for the profile so we
optimize the *measured* dominant consumer, not the assumed one.

## Alternatives considered

- **Bigger heap** — doesn't scale (already 28 GB; from-genesis is ~10× the snapshot set). Treats the
  symptom.
- **Off-heap only (#115)** — solves from-genesis but leaves the deployed snapshot indexers on-heap at
  18.8 GB; the on-heap lean wins are independently worth several GB.
- **Embedded KV store (RocksDB/SQLite, Kupo's model)** — a heavy runtime dependency; CLAUDE.md keeps
  us building our own storage (cbor/mux/storage). Our mmap `OffHeapHashMap` is that path.
- **Drop / lazily rebuild secondary indexes** — loses the O(1) query latency the servers rely on.

## Consequences

- The deployed snapshot indexers fit materially smaller heaps (target: well under 18.8 GB), easing
  the mainnet RSS pressure (27.7 / 28 GB).
- From-genesis on-heap headroom extends; `--off-heap-dir` stays the genesis-scale path.
- The compact multimap is a reusable pattern — the node's on-heap ledger state carries the same
  `Map<K, Set<…>>` shapes.
- The "measure → change → re-measure" discipline is retained: every fix lands with a before/after
  profile (tracked as tasks #119–#125).

## Results — measured (preprod from-genesis, 20.46 M UTxO / 6.03 M txs)

Baseline (pre-fix) and post-fix folds both run to tip at `-Xmx50g`; numbers are jmap
`GC.class_histogram` (the per-class live counts are unambiguous; the post-fix total is after a forced
full GC).

| | baseline | post-fix | |
|---|--:|--:|---|
| **live heap at tip** | ~37 GB | **27.6 GB** | −26 % |
| `byte[]` (tx bodies, hex keys, payloads) | 17.66 GB | 11.39 GB | #127 + #123 |
| `Node[]` backing tables (instances) | 4.65 GB / **19.17 M** | 1.87 GB / **204 K** | #122 — per-key HashSets gone |
| `HashMap` (HashSet backings) | 1.23 GB / 19.17 M | ~0 | #122 |
| `HashMap$Node` | 7.04 GB | 5.28 GB | #122 |
| `OutputRef` (instances) | 1.18 GB / 36.8 M | 0.65 GB / **20.5 M** | #124 dedup |
| `String` | 0.99 GB | 0.51 GB | #123 |
| secondary indexes (model est) | 7.27 GB | **1.74 GB** | 4.2× |
| `txById` (model est) | 6.05 GB | **1.21 GB** | 5× |

The 19.17 M per-key HashSets are eliminated (#122 — `Node[]` 19.17 M → 204 K), tx bodies dropped
(#127), hex-`String` keys are byte-keyed (#123), the spend-time `OutputRef` duplication is gone
(#124 — 36.8 M → 20.5 M). What remains is the **inherent** UTxO + history data (`byte[]` payloads,
`Match`/`AssetId` shells, the map entries for 20.5 M UTxOs); the index *overhead* is largely gone.

**Deployed snapshot indexers** (the 18.8 GB mainnet symptom) are *secondary-dominated*, so they
benefit most: ~7 GB of secondaries → ~1.7 GB, plus hex backings + `OutputRef` dedup ≈ another ~2 GB,
i.e. ~18.8 GB → **~11–12 GB**. Mainnet **from-genesis** is still ~10× preprod and stays the off-heap
path (#115).

**Off-heap fold throughput (#130).** With the fixes the genesis-scale off-heap fold (`--off-heap-dir`)
runs at **~20–33 k blocks/s** on preprod — comparable to the on-heap fold and ~5–8× the pre-fix rate —
because #127 (no tx bodies) shrinks the mmap'd maps (less page-cache pressure) and the redundant
per-op header write is gone (persisted on close/`flush` instead). That puts a mainnet from-genesis
off-heap fold around **~10 min**, not a blocker. The remaining dead-space (a spend rewrites a match
record, leaving the old one dead in `.dat`) is a disk-efficiency item — a future compaction pass —
not a throughput one.

The full preprod genesis fold (20.46 M UTxO / 6.03 M txs) **completes** with the **JVM heap bounded at
3.2 GB** — vs **27.6 GB** for the same fold on-heap. The chain's data lives in **23.9 GB of OS-paged
mmap** (matches 11.7 GB, of which ~half is the spend dead-space; secondaries 11.6 GB; `txById` 0.6 GB
post-#127). That is the off-heap path's whole purpose (ADR-0006 / #115): a whole-history fold in
bounded heap, the OS paging the sparse map files.

**Spend-side map — done (#130).** A spend is now recorded in a separate `spentAt` map (keyed by the
same output-ref) and merged on read, so the create record in `matches` is **never rewritten** — the
matches `.dat` carries no dead-space. Measured on the same preprod fold: the matches `.dat` drops
from **11.7 GB → ~6 GB** (create-only), `spentAt` adds ~2.3 GB, so net match storage is **11.7 →
7.93 GB** and total off-heap mmap **23.9 → 20.1 GB**; the JVM heap is **2.4 GB** (still bounded) and
the fold completes with no data-full (create-only fits the `m*512` budget — the sizing is now exact,
not 2×). The differential test vs `InMemoryIndex` confirms spent status resolves correctly through
the merge, including through secondary queries.

**Key-dedup in the off-heap multimap — done (#136).** A secondary multimap stored its key in *every*
chained value-record (`byAddress` kept the ~57-byte address ~20 M times for 2.67 M distinct
addresses — ~59 % of its 1.98 GB). Now a key's first value lives in a head record (byte-identical to
a `put` record, the slot points to it) and every further value is a key-less `valLen ‖ value ‖
nextPtr` record chained off it — the key is stored **once**, single-valued keys pay zero overhead.
Measured on the same preprod fold: the secondaries drop **11.55 → 7.46 GB (−35 %)** — byAddress
1.98 → 1.19, byAsset 2.12 → 1.23, byPolicy 1.86 → 1.16 — pulling the total off-heap mmap **20.1 →
16.0 GB**; matches/spentAt and the JVM heap (2.2 GB) are unchanged, the differential test stays green.

**Net of both off-heap wins:** the preprod off-heap index is **23.9 → 16.0 GB (−33 %)** in bounded
heap. The index is now meaningfully *smaller* than the raw chain (20 GB) rather than equal to it. It
still extrapolates to **~240 GB for mainnet** (down from ~300) — above this box's 215 GB free — so a
full-history mainnet fold needs a larger box or a prune-spent (live-UTxO-only) mode; the remaining
chain-sized cost is the inherent all-history matches + the 6-way secondary replication, not key
repetition.

> **A regression caught by re-measuring (#122):** the first compact form grew an array by one per add
> — O(n) per add, so O(n²) over the fold for a high-fan-out key (a popular address / large policy) —
> and **OOM'd** the post-fix fold at `refAdd`. The unit tests (small ref counts) missed it; the fold
> caught it. The fix promotes such keys to a HashSet. This is exactly the worth of measure → change →
> **re-measure**.

## Fold-during-sync (#129)

> **Historical design, superseded 2026-07-30.** ADR-0041 retired the only application composition,
> and the owner-safe split boundary now exposes a read-only `SettledBlockReader` over a fixed
> settled store. The unused `ImmutableDbBackfill.runLive` primitive and its three tests were
> removed; the paragraphs below record the former design rather than a current capability.

To avoid landing the whole chain on disk before folding, `bean-index` folds **as the sync runs**.
`ImmutableDbBackfill.runLive` (tested) is the index-side primitive: it folds `max(lastFolded+1,
firstNo) .. tip`, re-reads the (grown) tip, and returns when the writer signals done and the fold has
caught up — throwing if it falls behind a prune horizon. Two orchestrations sit on top:

- **Same-process (recommended).** One process, one `ImmutableDb`: a writer thread runs the
  from-genesis sync engine (appending; `blockCount`/index are volatile, so the reader sees growth)
  and a reader thread runs `runLive`. Needs a small app module **above both** `node-app` (the sync)
  and `bean-index` (the index) — ADR-0011 keeps `node-app` index-free, so the dependency points the
  right way only from a new top leaf, not from `node-app`.
- **Inter-process.** `FromGenesisSyncMain` writes; a separate `bean-index` process `runLive`-follows.
  `ImmutableDb` loads its index once at open, so the reader process must **rescan the growing segment
  files** on each poll (a refresh method) — more work than the same-process path.

Combined with `FromGenesisSyncMain --history-retention` (the truncation work), either keeps only the
retention window + the index on disk — the "no full `ImmutableDb`" goal. The primitive + this design
are done; wiring the chosen orchestration into a runnable binary is the follow-on milestone.

## References

- [ADR-0006](0006-off-heap-storage.md) — off-heap storage (the genesis-scale half).
- [ADR-0011](0011-bean-index-component.md) — the indexer component.
- [bean-index-from-genesis.md](../plan/bean-index-from-genesis.md) §3.8 — the off-heap fold (#115).
