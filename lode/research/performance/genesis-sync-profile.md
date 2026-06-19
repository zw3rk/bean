---
type: Research
title: "From-genesis validating sync — full-mainnet result, profile, and speed levers"
---

# From-genesis validating sync — full-mainnet result, profile, and speed levers

> **Result.** A single `make genesis-replay` validated **all of mainnet from
> genesis to the tip** — 8,803 immutable chunks, **121,759,698 transactions**,
> every era (Byron→Shelley→Allegra→Mary→Alonzo→Babbage→Conway), 11.1M live UTxO —
> with **dangling=0, witness=0, conservation=0**. Every UTxO input resolves, every
> Ed25519 vkey witness verifies, and value is conserved on all ~122M txs.
>
> The first clean-sweep ran in **2 h 10 m at 15,545 tx/s**. After the speed levers
> below (libsodium Ed25519 + `CoinUtxoMap` + native Blake2b + zero-copy chunk
> slices + ed25519-dalek settled-history batch verify), the same full validation
> now runs in **37.5 min at 54,111 tx/s — a 3.48× end-to-end speed-up**, still with
> **0 violations** (re-verified 2026-06-19). This document records the run, the
> throughput/profile data, the one bug the full run exposed (and fixed), and the
> speed levers (with measurements).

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

## 5. Levers — landed, and what's next

**Throughput ladder** (witness-heavy Babbage window, chunks 3500–3540, 821,607 txs,
8-core laptop; same conditions per step):

| Step | tx/s | × vs baseline |
|---|---|---|
| BouncyCastle Ed25519, per-block, `HashMap<Ref(ByteBuffer),Long>` (baseline) | 4,011 | 1× |
| + libsodium Ed25519 (per-thread buffers) + whole-chunk parallel witness batch | 12,701 | 3.2× |
| + parallel per-chunk decode | 14,118 | 3.5× |
| + primitive `CoinUtxoMap` (open-addressing `long[]`, backshift delete) | 24,151 | 6.0× |
| + native Blake2b txid (`SodiumBlake2b`, per-thread buffers) | **41,217** | **~10×** |

(Plus I/O prefetch — the next chunk is read on a background thread while the current
is validated; I/O measured at only ~11% on the 555 MB/s disk, so it overlaps away.)

**Landed levers**

| Lever | Gain | Where |
|---|---|---|
| libsodium Ed25519 + per-thread buffers | 3.4× single-thread | `SodiumEd25519` (also cofactorless = node-correct) |
| Whole-chunk parallel witness batch | 31.5k verify/s on 8 cores | `MultiEraReplay.applyBlocks` |
| Parallel per-chunk decode | — | `applyBlocks` `parallelStream` |
| **Primitive `CoinUtxoMap`** | **1.7×** | kills `ByteBuffer.hashCode` (8.7%) + per-entry alloc/GC; ~1 GB long[] vs ~3 GB |
| **Native Blake2b txid** | **1.7×** | `SodiumBlake2b` — byte-identical; removes per-tx `Blake2bDigest` alloc too |
| I/O prefetch (1-ahead) | ≤11% | `GenesisReplayMain` background reader |
| **Zero-copy chunk slices** | **−23% decode alloc, +12% decode/thread** | `ImmutableChunk.blockSlices` + `MultiEraReplay.applyChunkSlices` — decode straight off the chunk `MemorySegment`, no per-block `byte[]` copy (the legacy path copied each block 3×: read-as-array → record clone → accessor clone) and only the items the fold consumes are materialised. Measured A/B (`decodeBench`, Babbage chunks 4800–4810, 266 MB, single-thread decode-only): legacy 3505 MB/pass @ 81 MB/s → slices 2704 MB/pass @ 91 MB/s. Path equivalence is byte-exact (`MultiEraReplayPathEquivalenceTest` + a 300-chunk from-genesis run into Shelley: 170,930 segwit txs, 0 violations). |

**Remaining / evaluated**

| Lever | Gain | Status |
|---|---|---|
| **More cores** | ~linear | Witness parallel scaled 5.9×/8 cores; a 32-core box ⇒ sub-15-min sync. Zero code — biggest untapped lever (nothing to do *right now*). |
| **`ConwayTx` segment overloads** | ✅ **landed** — −8% decode alloc | Additive `MemorySegment` overloads on `ConwayTx.decodeBodies`/`decodeWitnessSets`/`decodeInvalidTransactions`; `MultiEraReplay.decodeOne` passes the chunk block slices straight in, removing the top-level bodies/witness-set/invalid copies. Measured (`decodeBench`, Babbage): slice-path decode alloc 2704 → 2495 MB/pass (on top of the slices' 3505 → 2704). Existing `byte[]` API untouched — live node safe. |
| **off-heap chunk buffers** | ❌ **net loss ~3–4% (settled on a quiet box)** | Reading chunks into off-heap direct buffers + decoding through `MemorySegment.ofBuffer` removes the ~25 MB/chunk heap `byte[]`. Resolved definitively on a **dedicated quiet machine** (`aarch64-darwin-4`, 97% idle — laptop whole-replay A/Bs are useless, swinging 23→39 s by thermal load). There, with a runtime toggle (`-Dcardano.bean.replay.offheap`) so one build does both, **best-of-4 alternating** over chunks 0–299: heap **12.8 s** (201k tx/s) vs off-heap **13.3 s** (194k tx/s) — off-heap is **consistently ~3–4% slower, heap < off-heap in all four pairs** (witness=0 throughout). Decode itself is *neutral* (interleaved `decodeBench`: 1.03× heap), so the penalty is the `FileChannel.read`+`ofBuffer` I/O path under the parallel decode, not the access cost. The chunk-read heap `byte[]` is **not** a bottleneck (G1 collects it cheaply). So the heap path wins; the off-heap toggle stays **default-off** (kept only as the A/B mechanism). (Earlier sequential-laptop runs reported a bogus ~35% "regression" — pure thermal confound; the real effect is ~3–4%.) Lesson: settle perf on a quiet box with best-of-N, not laptop cross-run A/Bs. |
| **mmap chunks** | ❌ not pursued | mmap is off-heap, which just measured a ~3–4% net loss (above), and it adds page-fault latency on slow/cold storage (an mmap bench over the external volume stalled on faults). No path to a win. |
| **Per-body txid-hash copy** | floor, not worth removing | `decodeBody` hashes the body for its txid; on a heap segment the one `byte[]` already serves both the reader and the hash, so a `MemorySegment` overload trades it for an equal hash-time copy — no net win. The rest of the ~2.5 GB/pass is the irreducible decoded object graph (records + key/sig arrays + value amounts). |
| **Ed25519 batch via curve25519-dalek** | ✅ **landed** — 1.98–2.82×/chunk on the witness path | **Done, settled-history replay only.** dalek `verify_batch` bound over FFM (`Ed25519BatchNative`), injected per-replay-instance (`MultiEraReplay.BatchVerifier`/`DalekBatchVerifier`), installed by `GenesisReplayMain`; the live node keeps libsodium per-verify on its volatile window. Cofactored batch ≡ strict on torsion-free settled history (the ImmutableDB), so `witness=0` is preserved. Build: `make ed25519-batch-lib`. Full model + measurements: [ed25519-batch.md](ed25519-batch.md). |
| **Ed25519 batch via libsodium** | ❌ net loss | `crypto_scalarmult_ed25519_noclamp` ≈ per-verify; a composed batch is ~2× slower (no fused MSM). |

Net: the witness-heavy microbench is **~10× over the original baseline**, and the
**full from-genesis validation is 3.48× end-to-end** (2 h 10 m → 37.5 min; see the
headline). The decode allocation is now down to the irreducible object graph; the
off-heap/mmap direction was **settled on a quiet box as a ~3–4% net loss** (decode-neutral,
but the off-heap I/O path costs a few percent under the parallel decode) — heap + zero-copy
slices is the sweet spot. Further decode gains would need a **leaner replay-only decoder**
(skip the fields a value+witness replay ignores), not zero-copy plumbing. The biggest
untapped lever remains **more cores** (witness + decode are already parallel).

> **Measurement venue.** Perf A/Bs must run on a **dedicated quiet machine** with best-of-N,
> not the laptop: the laptop's whole-replay timing swings ~1.7× (23→39 s for the same 300
> chunks) from thermal throttling + GUI load, which manufactured a phantom "35% off-heap
> regression". On `aarch64-darwin-4` (97% idle) the same 300-chunk replay is a rock-steady
> **12.8 s / 201k tx/s** and the off-heap delta resolves to a clean, consistent ~3–4%.
> dalek batch reconfirmed there at **2.56×** (320k vs 125k verify/s, Babbage window).

## Provenance

Clean-sweep run 2026-06-19 (mainnet ImmutableDB on the external volume; 16 GB
heap). Profile from a JFR `settings=profile` capture of a representative Alonzo
window via the batched libsodium engine. Scalarmult benchmark via direct FFM load
of `libsodium-vrf`. Data: [genesis-sync-throughput.csv](genesis-sync-throughput.csv).
