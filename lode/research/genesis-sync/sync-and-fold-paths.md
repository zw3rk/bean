---
type: Reference
title: "From-genesis: the sync paths and the fold paths (disambiguated)"
---

# From-genesis: sync paths and fold paths

> **Retirement status (2026-07-26).** ADR-0041 §5 retired the optional
> `from-genesis-indexer` application and its `FromGenesisLiveMain` entrypoint. The one-process rows
> below remain historical performance/design evidence. Supported operation is the normal two-phase
> Bean Index backfill (`ImmutableDbBackfill.run`) followed by `BeanIndexMain.liveFollow`; the
> `runLive` library method remains tested, but no supported application currently composes it with
> node sync.

A single reference, because "turbo sync" is overloaded and the build vs project stages are easy to
conflate. Two independent axes: **how you build the `ImmutableDb`** (sync) and **how you project it
into the index** (fold).

## Sync paths — building the `ImmutableDb`

| path | gradle task | source | mechanism | use when |
|---|---|---|---|---|
| **`fromGenesisSync`** | `:node-app:fromGenesisSync` | **N2N peers — the peers ARE the CDN** | header conn → fixed-size units → **parallel multi-connection BlockFetch** + sharded decode/validate, saturating all cores | the default; needs no local data, just good peers |
| **`turboSync`** | `:node-app:turboSync` (`TurboChunkSyncMain`) | **`--dir <local immutable>` OR `--mirror <http chunk url>`** | whole **chunk** bulk download, bypassing the ChainSync header protocol | only when you already HAVE a cardano-node immutable dir on disk or an HTTP chunk mirror |

> **The trap:** "turbo" means two different things. **`fromGenesisSync` is the peer-CDN turbo** —
> parallel N2N, no mirror. **`turboSync` is the chunk-bulk path** that *requires* a `--dir`/`--mirror`
> source. They are not the same; do not say "turbo sync needs a mirror" — the peer one does not.
> (See `from-genesis-peer-bound`: both are N2N-peer-bound for the default case; the chunk path is the
> only one that takes a mirror, and only if you provide one.)

**Peer pool matters** (the sync is bandwidth-bound). `--peers <comma-separated host:port>` seeds the
pool; `--discover <n>` grows it via transitive PeerSharing. One peer ≈ 3–4 MB/s ⇒ ~17 h for mainnet;
a wide pool (e.g. the 8 IOG + 11 CF backbone relays, grown to ~88) ⇒ **~1.5 h mainnet genesis→tip**.
PeerSharing from a single seed may return nothing — seed broadly. Validation needs the **dalek
ed25519 batch lib** (`make ed25519-batch-lib`); without it, witness verification is per-verify (much
slower). With both: 13.59 M mainnet blocks validated in ~1h32m, 0 violations.

## Fold paths — projecting blocks into the index

| path | what it does | disk footprint |
|---|---|---|
| **`ImmutableDbBackfill.run`** | two-phase: fold a **complete** `ImmutableDb` once | needs the whole chain on disk (mainnet ~225 GB) |
| **`ImmutableDbBackfill.runLive`** | **historical fold-during-sync library path**: fold a *growing* db as a caller writes it | only the retention window + the index; former application wiring retired by ADR-0041 |
| **`BeanIndexMain.liveFollow`** (`--relay-host`) | N2N relay live-**tip** follow: fold NEW blocks to stay current after the backfill | bounded window |

`run` is the supported historical fold and `liveFollow` keeps it current: backfill the history,
then `--relay-host` follows the tip. `runLive` remains a tested library primitive, not a supported
fold-during-sync application.

## Era gotcha — Byron EBBs (the index projection)

The from-genesis **fold** projects every era via `MultiEraBlockDecoder`. **Byron Epoch Boundary
Blocks (EBBs)** — `cardanoBlock` **arm 0** — carry no transactions and **share their slot with the
first regular block of the epoch**. The decoder must return `Optional.empty()` for arm 0 so the
backfill *skips* them; otherwise the index's strictly-monotonic apply sees two blocks at one slot and
throws `non-monotonic apply` (first hit at mainnet **slot 43200**, the epoch-2 boundary).

This is **mainnet-specific**: mainnet has a Byron EBB per epoch (~200 of them); preprod/preview have a
minimal Byron and never produce the colliding EBB, so every preprod fold was clean and only the
mainnet fold exposed it. The validating *sync* handled EBBs fine — it was the decode-only *projection*
that had never met one. Fixed + regression-tested (`MultiEraBlockDecoderTest.skipsByronEbbBoundaryBlocks`).

## Mainnet deployment (idx, 2026-06-23)

- **Box:** `idx.kalxas.com` (159.69.57.53), 8c/62 GB. The 3 production snapshot-mode indexers
  (mainnet/preprod/preview) run from `~/db` on the root disk; the from-genesis build is `nice -n 19`
  so it never starves them.
- **Disk layout (critical — #144).** The box has two storage tiers: a **5.5 TB spinning HDD**
  (`sdb`, btrfs, `/srv/bean-index`) and the **root, on Micron SSDs** (`sda`/`sdc`, RAID, XFS,
  ~405 GB free). The off-heap **index is random-access** (open-addressing probes + per-spend
  `matches.get`); on the HDD it crawled at **140 blk/s** (112 ms read-await, 93 % util — the disk
  saturated while the CPU sat 84 % idle), a ~26 h ETA. The same fold with the **index on the SSD**
  *starts* at **26,500 blk/s** (≈190×). So: **the off-heap index goes on the SSD** (`~/mainnet-idx`);
  the **`ImmutableDb` stays on the HDD** (its reads are sequential — spinning rust tolerates that).
- **RAM is the second constraint (the build's tail).** That 26,500 blk/s only holds while the index
  fits free RAM. The build is **random-access** (open-addressing probes + per-spend `matches.get`), so
  once the index outgrows the ~15 GB of free page cache (production holds ~30 GB, the fold's JVM
  ~10–17 GB, of 62 GB) it page-faults hard: by ~35 % the rate had fallen to the low hundreds of blk/s
  — **SSD at 81 % util doing ~9,600 reads/s while the CPU sat 85 % idle**. So the full all-history
  build on this shared 62 GB box is **page-fault-bound and takes many hours**, dominated by the slow
  tail, even though the SSD is what makes it finish *at all* (the HDD never would). The fix is still
  right; RAM is just the next wall. A box with more free RAM — or fewer co-resident production
  indexers competing for page cache — would build far faster. **Serving is unaffected** (point queries
  touch hot, cached pages; it's the *build* that sweeps the whole index). The root is shared with
  production's `~/db`, so the monitor enforces a 20 GB abort floor. (An operational finding — no code
  regression test applies; the lessons are the two deployment rules.)
  **Since refined by dense-grow (#145) + growable maps (#146,
  [ADR-0024](../../decisions/0024-growable-off-heap-maps.md)):** growing the tables dense-from-small
  moved the RAM wall from ~11 % to ~44 % and cut the index ~10× (now ~100–150 GB, not ~285–320 GB).
  The current model + per-network build-time estimates are in
  [index-build-performance](index-build-performance.md).
- **Two-phase** (used for the mainnet build — the disk is plentiful): Phase 1 `fromGenesisSync` →
  `mainnet-fg.db` (225 GB, 13.59 M blocks, 1h32m, 0 violations); Phase 2 `bean-index --from-genesis
  --immutabledb=… --off-heap-dir=… --network mainnet` folds it into the all-history off-heap index.
  After the fold, the 225 GB db is droppable (the off-heap index + `--relay-host` serve).
- **Historical one-phase (retired)** — the former `from-genesis-indexer` module
  (`FromGenesisLiveMain`, #143) ran the sync (writer thread) + `runLive` fold (main thread) over one
  shared `ImmutableDb`, so the whole chain never landed on disk at once. ADR-0041 retired that
  optional composition; a future disk-lean product requires a new bounded settled-block/sync stream
  contract and cannot revive the `node-app` source edge.
- **Why idx and not ingest:** ingest had only 132 GB free; idx's secondary disk has ~5.3 TB.
