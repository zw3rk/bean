---
type: Reference
title: "From-genesis off-heap index: build performance & time estimates"
---

# From-genesis off-heap index — build performance & time estimates

What governs how long a from-genesis off-heap **index fold** takes, with measured numbers and
per-network estimates. Companion to [sync-and-fold-paths](sync-and-fold-paths.md) (the *paths*) and
[ADR-0024](../../decisions/0024-growable-off-heap-maps.md) (why the tables/arenas grow).

## The governing model: index size vs free RAM

The fold's per-block work is **CBOR decode + Blake2b key hashing + hash-table inserts**. The hash
tables are probed at **random**, so the throughput is set by **whether the growing index fits the
page-cache RAM**, not by the block count:

- **Index ≤ free RAM ⇒ CPU-bound.** Inserts are ~80 ns main-memory hits; the CPU (decode + hash)
  dominates. Measured: **~35,000 blk/s** on the early (light) eras, ~thousands on the heavy ones.
- **Index > free RAM ⇒ page-fault-bound.** Each random probe misses cache and reads the SSD. On a
  box shared with other heavy processes this collapses to **a few hundred blk/s** (CPU sits idle, the
  SSD saturates on random reads).

Growing the tables **dense from small** ([ADR-0024](../../decisions/0024-growable-off-heap-maps.md),
#145) keeps the working set ≈ the keys-so-far, which **maximises the CPU-bound fraction** — but it
cannot beat physics: once the *whole* dense index exceeds RAM, the tail is page-fault-bound. So:

> **Build time is dominated by RAM headroom, not by the code or the chain length.**

## Measured anchor — the mainnet fold (2026-06-24, on idx)

idx = 8 cores, 62 GB RAM, ~**19 GB free** (3 production snapshot indexers hold ~43 GB); index on the
root SSD, ImmutableDb on the HDD ([#144](sync-and-fold-paths.md)).

| phase | progress | rate | index size | bound by |
|---|---|---|---|---|
| Byron + early Shelley | 0 → ~40 % | **~35,000 blk/s** | < 19 GB | CPU (decode + hash) |
| crosses free RAM | ~44 % | drops sharply | **~28 GB > 19 GB** | onset of page faults |
| Shelley → Conway tail | ~44 → 100 % | **~200–500 blk/s** | 28 → ~120 GB | SSD page faults |

The dense growth (ADR-0024) pushed the RAM wall from **~11 %** (final-size tables) to **~44 %**
(dense tables) and shrank the index ~10× — a ~175× speedup on the CPU-bound part — but the RAM-bound
tail remains on a 19 GB-free box.

## Chain sizes (the inputs)

| network | tip slot (2026-06) | blocks | dense index (est.) |
|---|---|---|---|
| **preview** | ~115 M | ~5 M (approx., from slot) | ~10 GB |
| **preprod** | ~126 M | ~5 M (approx., from slot) | ~16 GB |
| **mainnet** | ~190 M | **13,587,204** (measured) | ~100–150 GB |

Testnet indexes are far smaller than mainnet's *per block* — preview/preprod carry little real
activity (no NFT boom), so their data + dense tables stay small.

## Estimates — on idx (~19 GB free RAM)

| network | fits free RAM? | **estimated build** | notes |
|---|---|---|---|
| **preview** | yes (~10 GB) | **~5–10 min** | CPU-bound start-to-finish |
| **preprod** | borderline (~16 GB) | **~10–20 min** | CPU-bound; small page-fault hit near the very end |
| **mainnet** | no (exceeds at ~40 %) | **~6–12 h** | ~3 min CPU-bound, then the RAM-bound tail |

Preview and preprod are "make coffee" jobs anywhere. Mainnet's number is **entirely a function of RAM
headroom on the host**, because its index can't fit a normal box:

| mainnet host | free RAM | index fits until | **estimate** |
|---|---|---|---|
| idx (shared) | ~19 GB | ~40 % | ~6–12 h |
| a box with ~64 GB free | ~64 GB | ~60 % | ~2–4 h |
| a box with ≥150 GB free | ≥150 GB | ~100 % (CPU-bound throughout) | **~30–60 min** |

The pure **compute floor** for mainnet (decode + hash for 13.6 M blocks, all in RAM) is only
**~10–15 min** — everything above that is page-fault tax. **The single highest-leverage lever for a
fast mainnet build is more free RAM (a bigger / less-contended box), not code.**

## Practical guidance

- **Testnets:** fold anywhere; minutes. No tuning needed (the index self-sizes, ADR-0024).
- **Mainnet, fast:** a dedicated box with ≥128–150 GB RAM → ~sub-hour. Failing that, more free RAM
  on idx (pausing a co-resident indexer frees ~15–25 GB, moving the wall later).
- **Mainnet, hands-off on idx:** it completes in the ~6–12 h tail; the index is small (~100–150 GB),
  correct, and self-sizing — it's purely a time trade.
- After the fold, the **serve** path is unaffected by all of this (point queries touch hot, cached
  pages); only the *build* sweeps the whole index.
