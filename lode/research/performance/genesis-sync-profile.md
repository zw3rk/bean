---
type: Research
title: "From-genesis validating sync — full-mainnet result, profile, and speed levers"
---

# From-genesis validating sync — full-mainnet result, profile, and speed levers

> **Result.** A single `make genesis-replay` validated **all of mainnet from
> genesis to the tip** — 8,803 immutable chunks, **121,759,698 transactions**,
> every era (Byron→Shelley→Allegra→Mary→Alonzo→Babbage→Conway) — in **2 h 10 m at
> 15,545 tx/s**, with **dangling=0, witness=0, conservation=0**. Every UTxO input
> resolves, every Ed25519 vkey witness verifies, and value is conserved on all
> ~122M txs. This document records the run, the throughput/profile data, the one
> bug the full run exposed (and fixed), and the speed levers (with measurements).

The engine is `MultiEraReplay` (`node-app/.../replay/`), driven by
`GenesisReplayMain` / `make genesis-replay IMMUTABLE=<dir> GENESIS=<byron-genesis>`.
It seeds the Byron AVVM genesis UTxO and folds every block on one value-carrying
`(txId,index)→coin` UTxO, validating per the genesis-sync plan
([../../plan/sync-from-genesis.md](../../plan/sync-from-genesis.md) §10).

## 1. Throughput & block-height over time

The per-checkpoint time-series is **[genesis-sync-throughput.csv](genesis-sync-throughput.csv)**
(columns: `elapsed_s, chunk, era, blockHeight, byronTx, segwitTx, totalTx, liveUtxo,
cumulative_txps, interval_txps, interval_blkps`). Wall time is exact —
`elapsed_s = totalTx / cumulative_rate`, last row 7,832 s = the reported 7,832.5 s.
Block height is real, from the ImmutableDB secondary index (56 B/entry; total
13,561,356 = the mainnet tip height). Two graphs fall out: `elapsed_s` vs
`blockHeight` (the sync curve) and `elapsed_s` vs `interval_txps` (throughput).

Throughput is strongly era-dependent (interval tx/s):

| Era | interval tx/s | note |
|---|---|---|
| Byron / Shelley | ~46–51K | no / light witnesses; blocks fly (~89K blk/s) |
| Allegra / Mary | ~30–32K | |
| **Alonzo** | **~14–20K** | slowest: peak DeFi witness density (chunk 2800 = 14,077) |
| **Babbage** | **~8–15K** | chunk 4800 = 8,075 — the global low |
| Conway | ~14–26K | recovers (lighter blocks than the Babbage DeFi peak) |

The witness-dense middle (Alonzo + mid-Babbage) is where the bulk of the wall time
goes — most signatures per block.

## 2. Profile — where the time goes

**Component split** (`ReplayProfile` over a Babbage window, BouncyCastle backend,
pre-turbo): **witness 76% · decode 20% · UTxO+conservation 5%**. After the turbo
work (below) the witness wall-time dropped ~3.4×, so on the *current* engine
witness and decode are roughly comparable (~45% each), UTxO ~10%.

**JFR flame (Java-side CPU, libsodium backend; the native Ed25519 verify runs on
the parallel threads and is _off_ the Java profiler):**

| Java hot path | ~% of Java CPU | source |
|---|---|---|
| CBOR decode | ~38% | `CborReader.readArgument`/`skipValue`, `forEach*`, MemorySegment bounds checks |
| UTxO map (ByteBuffer-keyed) | ~20% | `ByteBuffer.hashCode` 8.7% + `HashMap` put/remove/resize |
| Blake2b txid hashing | ~11.5% | BouncyCastle `Blake2bDigest.compress` (hash each tx body for its id) |
| FFM/MemorySegment overhead | ~5% | `MemorySessionImpl.checkValidStateRaw`, `copyMemoryInternal` |

**Allocation (GC pressure):** `byte[]` copies dominate (the `CborReader`
`readRawItem → toArray` pattern, one array per segment/body/witness), then
MemorySegment wrappers, `HashMap$Node`s, and the `ByteBuffer` UTxO keys. G1 young
pauses are small individually (~4–20 ms) but frequent.

Takeaway: with witness verification now native (libsodium), the *JVM-side*
bottleneck has shifted to **decode + the ByteBuffer-keyed UTxO map + Blake2b**.

## 3. The bug the full replay found (and fixed)

The first full run was clean on dangling (0) and witnesses (0) but reported **83
conservation outliers, all in Conway**. Root cause: `ValueConservation` summed
certificate deposits but not the Conway **governance proposal deposit**
(`proposal_procedure`, tx body key 20) — each tabled proposal locks
`govActionDeposit` into the deposit pot, which belongs on the produced side of
preservation-of-value. The windowed `MultiEraConservationIT` had missed it because
those proposal txs' inputs didn't resolve within a sample window; the from-genesis
replay resolves *everything*, so it caught them — exactly what a full replay is
for. Fixed (`produced += Σ proposal deposit`, commit `bce9437e`), unit-tested, and
the **re-run confirmed conservation=0** end-to-end.

## 4. Turbo speed work (what's already landed)

Profiling said witness (76%) was the lever. Three changes, **3.5× on the
witness-heavy window** (4,011 → 14,118 tx/s), correctness preserved:

1. **libsodium Ed25519 with per-thread buffer reuse** — the per-call `Arena`
   allocation had eaten libsodium's edge (only 1.2× over BouncyCastle); a
   thread-local scratch (one confined arena + fixed `sig`/`pk` buffers) makes a
   verify three copies + the downcall → **3.4× single-thread**. (`SodiumEd25519`.)
2. **Whole-chunk parallel witness batch** — per-block ~100-witness batches don't
   saturate the cores; a chunk's ~39k do → **31.5k verifies/s on 8 cores** (5.9×
   over single-thread). (`MultiEraReplay.applyBlocks`.)
3. **Parallel per-chunk decode** — decode is pure/independent per block;
   `applyBlocks` decodes via `parallelStream`, order preserved → 14,118 tx/s.

(Commits `e53d460b`, `d0d97665`. Also installs the libsodium backend in the replay,
which is *more correct* too — cofactorless, matching cardano-node's accept set.)

## 5. Further levers (measured / estimated)

| Lever | Gain | Status / notes |
|---|---|---|
| **More cores** | ~linear | Per-verify parallel scaled **5.9× on 8 cores**; a 32-core box ⇒ sub-30-min sync. Zero code — the single biggest lever. |
| **Primitive / off-heap UTxO map** | ~15–20% Java CPU + big GC cut | JFR-confirmed: `ByteBuffer.hashCode` is 8.7% alone. Replace `Map<Ref(ByteBuffer),Long>` with a primitive open-addressing `long`-keyed map (pack/hash txId+ix) — kills the boxing, the ByteBuffer keys, and most resize churn. Also drops the 3 GB heap. |
| **Fewer `byte[]` copies in decode** | GC reduction | The dominant allocation is `CborReader` `toArray` copies. Decode against MemorySegment slices/offsets instead of copying. |
| **Native Blake2b for txid** | ~11.5% | Replace BouncyCastle `Blake2bDigest` (txid = Blake2b256(body)) with libsodium `crypto_generichash` — already a sanctioned native dep. |
| **Ed25519 batch verification — via libsodium** | ❌ net loss | **Measured:** `crypto_scalarmult_ed25519_noclamp` = 7,234 ops/s ≈ per-verify 7,600/s. A batch composed from libsodium's individual scalarmults needs ≥2/sig → ~3,617 sigs/s, **~2× slower** — libsodium has no fused multi-scalar-mult. |
| **Ed25519 batch verification — via curve25519-dalek** | ✅ **~5×** (new native dep) | **Measured** (real witnesses; [ed25519-batch-experiment/](ed25519-batch-experiment/README.md)): dalek `verify_batch` (fused Pippenger MSM) = **31,789/s single-thread (4.2×), 161,059/s parallel (5.1×)** vs libsodium 7,600/31,500. Correct (accepts valid, rejects a flipped sig/key). **Cost:** a new native dep (Rust-built `cdylib`, pulls curve25519-dalek) + build/cross-compile plumbing, and the **cofactored-vs-cofactorless accept-set caveat** (CRY-1): exact for honest-history replay, but a live node must keep per-verify libsodium (or re-verify failures individually). Strong candidate given witness was the #1 cost. |
| **I/O pipelining + mmap** | ~10–20% | The tool reads each chunk via `Files.readAllBytes` (full copy from the external disk) before decoding; prefetch the next chunk while validating the current, and mmap (bean's `ImmutableDb` already does). More if the disk is the slow part. |

**Recommended order** (no new deps): primitive/off-heap UTxO map → native Blake2b
for txid → fewer decode copies → I/O pipelining. These attack the JVM-side hot
path the JFR identified and should close much of the gap to ~1 h on the same
8-core box; beyond that it's cores. Batch verify is parked (negative result).

## Provenance

Clean-sweep run 2026-06-19 (mainnet ImmutableDB on the external volume; 16 GB
heap). Profile from a JFR `settings=profile` capture of a representative Alonzo
window via the batched libsodium engine. Scalarmult benchmark via direct FFM load
of `libsodium-vrf`. Data: [genesis-sync-throughput.csv](genesis-sync-throughput.csv).
