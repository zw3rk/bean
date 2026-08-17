---
type: Research
title: "From-genesis sync + bean-index fold — hard timing (Preview & mainnet)"
---

# From-genesis sync + bean-index fold — hard timing (Preview & mainnet)

**Date:** 2026-06-21
**Host:** `ingest.kalxas.com` (`intelligence`) — NixOS, **8 cores, 62 GiB RAM, 446 GiB free disk**, ~25–66 MB/s per-peer bandwidth.
**Goal:** reliable, uncontended from-genesis numbers to answer *"how long does bean-index need to
bootstrap from genesis to a full serving index?"*, and to contrast that with the snapshot bootstrap
(documented separately; not retained in this repository). Measured on a fast idle machine, not the
contention-prone laptop.

## Headline

| Stage (Preview) | Result |
|---|---|
| **From-genesis node sync** (genesis → tip, builds the bean `ImmutableDb`) | **~10 min** for **2,059,991 blocks** to tip (slot 115,376,168), multi-peer |
| **bean-index fold** (`ImmutableDb` → full Match serving index) | **71.6 s** (incl. a full index scan-rebuild; see caveat) |
| **Total from genesis → serving index** | **≈ 11 min** |
| *Contrast: snapshot bootstrap* (no sync, no fold) | **~51 s** for 2.45M UTxOs (documented separately; not retained in this repository) |

So a from-genesis bean-index is **~11 min** end-to-end on a fast link, of which the **multi-key fold
itself is only ~72 s** — the chain *sync* dominates. The snapshot bootstrap (~51 s, no sync) remains
the production fast-path; from-genesis is the trustless fallback and is dominated by network sync, not
by bean's indexing.

## Method

Two stages, both `com.zw3rk.bean.node.sync.FromGenesisSync` then `bean-index`:

1. **Node sync** — `FromGenesisSyncMain` (origin intersect → parallel BlockFetch → validate + store)
   builds a resumable single-file bean `ImmutableDb`. ed25519 witness verify uses the in-repo
   ed25519-dalek **batch** path (`libed25519batch.so`, settled-history fast path).
2. **Index fold** — `BeanIndexMain --immutabledb=<db>` opens the store and rolls every block forward
   into the in-memory multi-key `Match` index (`ImmutableDbBackfill` → `InMemoryIndex.apply`), then
   serves Kupo/Ogmios/UtxoRPC. Timed from the JVM/`indexServe` task start to the
   `[bean-index] backfilled N blocks` line. Verified live: Kupo `/health` →
   `{"connected":true,"most_recent_checkpoint":115376168}` (serving at the Preview tip).

The fold ran in an **isolated fresh checkout** (`~/cardano-bean-fold`, rsync of the integrated master
source) over a **reflink copy** of the synced db, so it never touched the machine's in-progress
mainnet-sync WIP tree.

## Preview — detail

- **Peers:** Preview public peering is sparse. The ledger peer-snapshot relays were almost all dead
  (immediate `Socket closed`); the **IOG relays** (`preview{,1,2}-node.play.dev.cardano.org:3001`)
  gave **4 live peers @ up to 40 MB/s**. A *single* relay (the first attempt) was only ~400 blk/s —
  i.e. relay-bound, not bean-bound; multi-relay reached **~7,000–14,600 blk/s**.
- **Sync:** genesis → tip (slot 115,376,168) = **2,059,991 blocks**, ~17 GB on disk, in **~10 min**,
  uncontended (`--magic 2 --byron-slots-per-epoch 4320 --fetch-conns 16`).
- **Fold:** **71.6 s** for the 2,059,991-block `ImmutableDb` → full serving index (Match set +
  by-address / payment+stake-cred / asset / policy secondary keys, datums, scripts). gradle build
  (one-time dev cost, excluded) was 38 s.

## Mainnet — detail (bonus data point)

The machine's own in-progress mainnet from-genesis run (curated 180-peer list, `--fetch-conns 64`,
44 GiB heap) reached **~13.58M blocks / ~224 GB to ~tip in ~55 min** (confirming the prior "~50 min"
result) — 20 active peers @ up to 66 MB/s, ~9,600 blk/s peaks.

## Caveats (honest)

- **Tail-wedge (WIP).** On *both* networks the from-genesis sync did the bulk fast then **wedged on
  the final tip-probe units** (`inFlight=N/…` frozen, repeated `mux … Socket closed`), never printing
  a clean `[from-genesis] done:` line. The store is complete to tip (bean-index folded to slot
  115,376,168), but the **node-sync wall-clocks above are bulk-to-tip, not a clean completion**.
  **Root-caused** — `collectUnit` blocks on a pipelined chain-sync drain at the tip and never sets
  `totalUnits`, so the consumer waits forever: see
  [from-genesis-tail-wedge-rca.md](from-genesis-tail-wedge-rca.md) (code path + live virtual-thread
  dump). It is *not* the adaptive-peer layer.
- **Fold includes a one-time index scan-rebuild.** Because the wedged sync never cleanly closed, no
  persisted `.idx` sidecar was written, so opening the db **rebuilt the offset index by scanning the
  full 17 GB** (dropping the half-written tail). The **71.6 s includes that scan**; with a persisted
  `.idx` (the normal clean-close case) bean-index loads the index and the fold-only time is somewhat
  lower.
- **Block-count metric.** The sync's `[WEDGE] storedBlocks=4,404,000` is a *fetch-sequence* counter,
  not the block count; the authoritative figure is bean-index's `backfilled 2,059,991 blocks`.

## Reproduce

```sh
# 1) from-genesis node sync (Preview) → bean ImmutableDb
nix develop -c gradle :node-app:fromGenesisSync -PsyncHeap=12g \
  -PsyncArgs="--peers preview-node.play.dev.cardano.org:3001,preview1-node.play.dev.cardano.org:3001,preview2-node.play.dev.cardano.org:3001 \
              --magic 2 --byron-slots-per-epoch 4320 --discover 100 --fetch-conns 16 --db preview.immutabledb"

# 2) bean-index from-genesis fold (→ full serving index, ephemeral ports)
nix develop -c gradle :bean-index:indexServe \
  -PindexArgs="--immutabledb=$(pwd)/preview.immutabledb --kupo-port=0 --ogmios-port=0 --ogmios-ws-port=0 --utxorpc-port=0 --rich-port=0"
# → "[bean-index] backfilled 2059991 blocks; tip=…slot=115376168" then serving.
```
