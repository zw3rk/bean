# Bean Performance Summary & Optimization History (`PERF.md`)

This document has two parts:
1. **Part I — Implemented Performance Optimizations & Measured Results (`plutus-uplc` Waves 1–10 & Node Hot Paths)**: summarizes every optimization landed in `plutus-uplc`, `cbor`, `crypto-ffi-sodium`, and `storage`, together with before/after measurements on the 3,997-script NDC `uplc-turbo` suite and the 89-script `plutus-vm-benchmark` suite. (See [`TODO.PERF.md`](TODO.PERF.md) for the backlog of untried optimizations.)
2. **Part II — Node Source Review Findings (Outside `plutus-uplc`)**: static algorithmic/lock-contention audit findings across storage, consensus, Leios, ledger, and networking.

---

## Part I — Implemented Performance Optimizations (`plutus-uplc` Waves 1–10)

### 1. Headline Results (Calm Apple M1, `aarch64-darwin-4.lan`)

#### A. Node Diversity Conformance (`uplc-turbo` — 3,997 Mainnet V1/V2/V3 Scripts × 50 Runs)

Across Waves 1–10 (culminating in Wave 10 C2 inlining `86ddf6d8f`), Bean improved its `uplc-turbo` pass rate to **100.00% (`3,997 / 3,997`)** on both OpenJDK Temurin 25 and GraalVM 25 across both measurement modes (`current-thread` and `as-shipped`), with **100% (`3,997 / 3,997`) exact CPU and memory budget agreement** and `0.080×` median memory usage (`12.5×` below the reference budget):

| Implementation | Runtime / Language | Pass Rate (`3,997`) | `cek_us` p50 | `cek_us` geomean | `cek_us` mean | `flat_us` p50 | `(flat+cek)/budget` p50 | Mem Ratio p50 / max |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| **Bean (Wave 10, `current-thread`)** | **GraalVM 25 (Java)** | **100.00% (`3,997`)** | **40.5 µs** | **46.7 µs** | **112.8 µs** | **15.8 µs** | **0.268×** | **0.080× / 0.230×** |
| **Bean (Wave 10, `as-shipped`)** | **GraalVM 25 (Java)** | **100.00% (`3,997`)** | **41.0 µs** | **47.9 µs** | **115.1 µs** | **16.5 µs** | **0.275×** | **0.080× / 0.230×** |
| **Bean (Wave 10, `current-thread`, default)** | **Temurin 25 (Java)** | **100.00% (`3,997`)** | **43.9 µs** | **49.3 µs** | **122.2 µs** | **17.3 µs** | **0.289×** | **0.080× / 0.230×** |
| **Bean (Wave 10, `as-shipped`)** | **Temurin 25 (Java)** | **100.00% (`3,997`)** | **48.4 µs** | **54.7 µs** | **131.5 µs** | **17.5 µs** | **0.310×** | **0.080× / 0.230×** |
| **Bean (Wave 9 baseline, `current-thread`)** | Temurin 25 (Java) | 100.00% (`3,997`) | 51.0 µs | 56.8 µs | 139.2 µs | 17.6 µs | 0.323× | 0.080× / 0.230× |
| **Amaru** | Rust (`uplc`) | 99.95% (`3,995`) | 38.0 µs | 43.2 µs | 84.9 µs | 7.0 µs | 0.207× | — |
| **Dingo** | Go (`plutigo`) | 99.80% (`3,989`) | — | — | — | — | — | — |
| **Yano** | Rust | 99.67% (`3,984`) | — | — | — | — | — | — |
| **Cardano node (reference)** | Haskell (GHC) | 99.00% (`3,957`) | 43.9 µs | 62.6 µs | 95.4 µs | 15.6 µs | 0.284× | — |

- **Wave 10 speedup alone (`292a469d4` → `86ddf6d8f`)**: **1.16× faster (`-14%`)** across `cek_us` p50 (`51.0 → 43.9 µs`), geomean (`56.8 → 49.3 µs`), and mean (`139.2 → 122.2 µs`) on Temurin 25, and down to **`40.5 µs` p50 / `46.7 µs` geomean** on GraalVM 25 (within `6.5%` of `amaru`'s `38.0 µs` CEK p50, and **25% faster than `cardano-node` on CEK geomean** `46.7 µs` vs `62.6 µs`).

#### B. `plutus-vm-benchmark` (89 Benchmark Scripts — Knights, Queens, Prime,fib, DEX, Clausify, Kamino, etc.)

Measured on the same calm Apple M1 host (`aarch64-darwin-4.lan`, 89 scripts):

| Engine | Runtime / Approach | Total Time (89 scripts) | Geomean | Median (p50) | vs `haskell-plutus` |
|---|---|---:|---:|---:|---:|
| `scalus-jvm-jit` | Scala 3 / Ahead-of-time UPLC→JVM bytecode JIT (~500 ms compile/script) | 25.85 ms | 190.4 µs | 280.1 µs | 2.62× faster |
| **Bean (`plutus-uplc`, Wave 10)** | **Java 25 (GraalVM 25, pure CEK interpreter)** | **47.82 ms** | **316.9 µs** | **409.5 µs** | **1.41× faster** |
| **Bean (`plutus-uplc`, Wave 10)** | **Java 25 (Temurin 25, pure CEK interpreter)** | **58.65 ms** | **365.4 µs** | **512.0 µs** | **1.15× faster** |
| `haskell-plutus` | Haskell (`cardano-node` reference CEK) | 67.61 ms | 447.6 µs | 561.7 µs | 1.00× (baseline) |
| `Bean` (Wave 9 baseline) | Java 25 (Temurin 25) | 71.15 ms | 436.3 µs | 608.5 µs | 0.95× |
| `harmonic-c` | C | 79.48 ms | 476.3 µs | 575.5 µs | 0.85× |
| `plutuz-zig` | Zig | 80.72 ms | 506.9 µs | 665.2 µs | 0.84× |
| `scalus-cek` | Scala 3 (CEK interpreter, same architecture as Bean) | 115.65 ms | 685.3 µs | 917.2 µs | 0.58× |
| `uplc-rust` | Rust (`aiken` / `amaru` UPLC crate) | 127.08 ms | 817.4 µs | 970.5 µs | 0.53× |
| `blaze-js` | TypeScript / V8 | 707.17 ms | 2,869.0 µs | 3,900.2 µs | 0.10× |

- **Key takeaways on `plutus-vm-benchmark`**:
  - Bean's Wave 10 CEK interpreter on GraalVM 25 (`47.82 ms` total / `316.9 µs` geomean) is:
    - **2.66× faster than `uplc-rust` (`amaru`)** (`47.82 ms` vs `127.08 ms`, beating `uplc-rust` on **88 / 89** scripts),
    - **2.42× faster than `scalus-cek`** (`47.82 ms` vs `115.65 ms`, beating `scalus-cek` on **89 / 89** scripts),
    - **1.66×–1.69× faster than `harmonic-c` and `plutuz-zig`**, and
    - **1.41× faster than `haskell-plutus`** (`cardano-node`).

---

### 2. Summary of Optimizations Landed Across Waves 1–10

#### Wave 1–3: Flat Deserialization, Lock-Free Baton Handoff & Table-Driven Costing (`6007fef90`..`d70518ca5`)
- **Iterative Unboxed `UplcFlatDecoder` (`a809506ab`, `eb8cf9cec`, `790cf0958`)**:
  - Replaced recursive Java stack descent in `UplcFlatDecoder.decodeTerm` with an explicit primitive `int[]` frame stack and bounded hybrid recursion (`MAX_TERM_DEPTH = 100_000`), eliminating stack-overflow risk and allocation churn.
  - Added reusable `naturalChunks` and `typeTags` buffers on `FlatReader`, cached small `Variable(1..N)` and `Builtin(idx)` AST terms, and added lock-free `DataValue.fromOwnedBytes` / `ByteStringValue.fromOwnedBytes` adoption without defensive cloning.
- **Lock-Free `DeepStack` Baton Worker (`ea02bf8b6`, `eb8cf9cec`, `f95700111`)**:
  - Replaced per-evaluation thread creation / blocking locks with a pre-warmed `DeepStack.BatonWorker` pool using a brief spin-then-park (`LockSupport.parkNanos`) handoff so `as-shipped` phase-2 evaluation pays only ~`0.5–4.5 µs` cross-thread handoff overhead.
- **Table-Driven Step & Builtin Costing (`05893bc70`, `d70518ca5`)**:
  - Indexed `MachineCosts` by `STEP_*` integer constants (`0..9`) and `BuiltinCostModel` by `BuiltinFunction.ordinal()`, pre-allocated `INITIAL_BUILTINS`, `FORCED_1_BUILTINS`, `FORCED_2_BUILTINS`, and `REQUIRED_FORCES` lookup tables, eliminating per-step enum switches and `BuiltinApp` allocations on initial forces.

#### Wave 4–5: Unboxed Register CEK Loop, Monomorphic `BuiltinArgs` & Direct Spine Fusion (`e3bae852c`, `8859f4b4d`)
- **Unboxed Register Driver (`CekMachine.runCore`, `e3bae852c`)**:
  - Replaced immutable `CekState` and `CekFrame` record allocations on every CEK step with local registers (`computing`, `curTerm`, `curEnv`, `curVal`) and reusable thread-local parallel continuation arrays (`EvalScratch`: `byte[] fk`, `Object[] fa`, `Object[] fb`).
  - Kept the running CPU and memory totals in local 64-bit registers (`fCpu`, `fMem`, `fLimC`, `fLimM`) and flushed them back to `CostModel` only on builtin calls or exit.
- **Monomorphic `BuiltinArgs` & `SaturatedArgs` (`e3bae852c`, `8859f4b4d`)**:
  - Replaced `ArrayList<CekValue>` in partially applied `BuiltinApp` with a fixed-slot immutable `BuiltinArgs` (`a0..a5`) and a single per-evaluation `SaturatedArgs` view, eliminating 2 list allocations per saturated builtin call.
- **Stride-4 Unrolled `CekEnvironment` + `skip8` Pointer (`e3bae852c`)**:
  - Stored up to 4 bindings (`v0, v1, v2, v3`) per `CekEnvironment` node plus an 8-step skip pointer (`skip8`), turning de Bruijn lookups `1..8` into $O(1)$ field reads without loop iteration.
- **Left-Spine `Apply` Unrolling & Direct 1-Arg / 2-Arg Builtin Leaf Fusion (`8859f4b4d`)**:
  - Unrolled nested `Apply(Apply(f, a1), a2)` spines in place in `case Apply`.
  - Resolved leaf heads (`Variable`, `Builtin`, `Force(Builtin)`, `Force(Force(Builtin))`) and leaf arguments (`Variable`, `Constant`, `Delay`, `Lambda`, `Builtin`, `Force(Builtin)`) directly in `case Apply` without pushing/popping continuation frames (`applyHeadKind`, `leafStepKind`, `fusedApplyBuiltin2`).
  - Added `fusedChoice` for `ifThenElse` and `chooseList` to evaluate the condition/scrutinee, select the branch, and auto-force trailing `Force(IfThenElse(..., Delay(then), Delay(else)))` thunks in one fused step.
- **Constant Identity Cache (`CekValue.Con.CON_CACHE`, `8859f4b4d`)**:
  - Added a 4,096-slot direct-mapped identity cache for `CekValue.Con` plus `INT_CACHE` (`-1024..4096`), eliminating repeated `Con` wrapper allocations on AST constants and builtin results.
- **`DeferredBigInteger` Lazy Multiplication (`8859f4b4d`)**:
  - Bounded lazy multiplication representation for `multiplyInteger` chains while enforcing exact bit-length bounds.

#### Wave 6–7: Native `libsodium` Crypto in Standalone `:plutus-uplc`, Write-Through `BuiltinCbor` Cache & 64-Bit Integer Fast Paths (`8859f4b4d`)
- **Native `libsodium` `Ed25519` & `Blake2b` in `BuiltinCrypto`**:
  - Installed `SodiumEd25519` (`3.4×` faster, zero heap churn) and `SodiumBlake2b` (`1.7×` faster) in `BuiltinCrypto`'s static initializer when available, matching `:node-app` and `cardano-node`.
- **Write-Through Cache Seeding in `BuiltinCbor` & `BuiltinData`**:
  - Seeded `BuiltinCbor`'s thread-local `DECODE_CACHE`, `LEAF_CACHE`, and `SIZE_CACHE` during `constrData`, `listData`, `mapData`, `iData`, and `bData` encoding so subsequent `unConstrData` / `unListData` / `unIData` / `unBData` / `dataSize` calls on dynamically constructed `DataValue`s hit cache in $O(1)$ without re-parsing CBOR or slicing child `byte[]` arrays.
- **64-Bit Primitive `long` Fast Paths in `Builtins`**:
  - Added `bitLength() <= 62` primitive `long` fast paths for `addInteger`, `subtractInteger`, `divideInteger` (`Math.floorDiv`), `quotientInteger`, `remainderInteger`, and `modInteger` (`Math.floorMod`), routing directly to `IntegerValue.of(long)` and bypassing `BigInteger` allocation.
- **Tiered Compilation Infrastructure (`CompiledProgram`, `CompiledCek`, `CompiledRegion`, `8859f4b4d`)**:
  - Added optional Level 2a prefix evaluation (`evaluatePrefix` / `evaluateApplied`), Level 2b graph interpreter (`CompiledCek` with grouped step charging `chargeGroup`), and Level 3 async JDK 25 `ClassFile` hidden-class region compiler (`CompiledRegion`).

#### Wave 8: Unified 12-Slot Leaf Charging & Direct Continuation Fusions (`1ac0de394`)
- **12-Slot Unified Leaf Step Tables (`fStepCpu[0..11]`, `fStepMem[0..11]`)**:
  - Extended `CostModel.fusedStepCpu()` / `fusedStepMem()` from 10 slots to 12 slots where slot `10` precomputes `STEP_FORCE + STEP_BUILTIN` (`Force(Builtin)`) and slot `11` precomputes `2 * STEP_FORCE + STEP_BUILTIN` (`Force(Force(Builtin))`).
  - Allowed every leaf-charging site in `runCore` (`Apply-Lambda`, `Apply-Head`, `Lambda-FK_APPLY_FUN`, `FK_APPLY_FUN`, `Constr`, `FK_CONSTR_ARG`, `Case`) to charge `fStepCpu[lk]` with zero per-kind branching on the hot path while replaying exact partial-step exhaustion on the cold `handleLeafLimit` path.
- **Curried `Lambda` Spine Unrolling & `FK_CONSTR_ARG` Leaf Drain (`1ac0de394`)**:
  - Unrolled multi-parameter curried lambdas (`\x \y \z -> body`) against pending `FK_APPLY_FUN` leaf frames in a tight loop inside `case Lambda`, and drained consecutive leaf constructor fields in `FK_CONSTR_ARG` without bouncing through the main `switch (curTerm)`.

#### Wave 9: Default-Off `UplcProfile` Telemetry, Skew-Binary `CekEnvironment` Fix, Direct Unary Builtin Path & Cold Profiled Twins (`117e99510`..`292a469d4`)
- **Zero-Overhead Default-Off `UplcProfile` (`117e99510`)**:
  - Added comprehensive step, frame, builtin, environment-depth, cache-hit, and decode-phase counters gated behind `static final boolean PROFILE = Boolean.getBoolean("cardano.bean.uplc.profile")`.
- **Skew-Binary `CekEnvironment` Jump Fix (`6517f9613`)**:
  - Fixed `CekEnvironment` skew-binary jump pointer construction so deep lexical scopes jump logarithmically.
- **Direct Unary Builtin Path (`evalSaturated1`, `3619eb004`)**:
  - Added a dedicated 1-argument saturated builtin path (`evalSaturated1` / `SaturatedArgs.setChecked1`) that bypasses `BuiltinArgs` list unpacking for unary builtins (`unConstrData`, `unListData`, `unIData`, `unBData`, `headList`, `tailList`, `fstPair`, `sndPair`, `serialiseData`, etc.).
- **Cold Profiled Twins (`ba99de90e`, `292a469d4`)**:
  - Split `runCoreProfiled`, `decodeProgramProfiled`, `decodeTermProfiled`, and `decodeConstantProfiled` out of the hot unprofiled methods so C2 never pays bytecode budget for diagnostic counters when `PROFILE == false`.

#### Wave 10: HotSpot C2 Bytecode Budget & Inlining Tree Optimization (`86ddf6d8f`)
- **Root cause**:
  - Under `-XX:+PrintInlining`, `CekMachine.runCore` had grown to `4,784` bytes of bytecode with 16+ inline leaf calls, causing HotSpot C2 to bail out on inlining critical helpers (`evalSaturated1`, `resolveLeaf -> Con.of`, `SaturatedArgs.setChecked2`, `CostModel.chargeBuiltin`) due to `FreqInlineSize (325 B)`, `MaxInlineSize (35 B)` at cold call sites, and `NodeCountInliningCutoff`!
- **4-Commit Fix (`86ddf6d8f`)**:
  1. Shrunk `CekMachine.runCore` from `4,784 B` to **`3,759 B` (`-21.4%`)** by outlining cold error/rare-term helpers (`slowTermStep`, `errorTermStep`, `pushConstrArg`, `pushCaseFields`, `constrArgStep`, `resolveCaseTarget`, `forceBuiltinApp`, `evalForceImmediate`, `applyUnsaturatedBuiltin`).
  2. Shrunk `evalSaturated` (`344 B → 139 B`) and `evalSaturated1` (`264 B → 120 B`) well below C2's `FreqInlineSize (325 B)` by extracting cold trace/slow-cost helpers.
  3. Shrunk `SaturatedArgs.setChecked1` (`43 B → 22 B`) and `setChecked2` (`114 B → 59 B`) and outlined `CostModel.chargeBuiltin`'s slow paths so both inline cleanly into `evalSaturated*`.
  4. Split `CekValue.Con.of` (`199 B → 14 B`) and `Con.ofBuiltinResult` (`171 B → 14 B`) into tiny 14-byte fast identity-cache probes (`CON_CACHE[identityHashCode & 4095]`) with out-of-line miss helpers (`cacheConstMissUnprofiled`), allowing C2 to inline `resolveLeaf -> Con.of` at every leaf site in `runCore`.

---

### 3. Pre-Wave-1 Performance Optimizations (`perf1`–`perf15` & Architectural ADRs)

Before the dedicated `plutus-uplc` Waves 1–10 (`6007fef90`..`86ddf6d8f`), two major waves of performance engineering were carried out across the repository:

#### A. Initial `uplc-turbo` & Early `plutus-uplc` Fixes (`1ba501bb6`, `c4ecbba80`, `277fdc9d1`)
- **Initial `uplc-turbo` Baseline (`277fdc9d1`)**:
  - When `uplc-turbo` was first measured (`277fdc9d1`), Bean scored **51.37% (`5,137 / 10,000` weighted)** in `as-shipped` mode (because `DeepStack` spawned a brand-new OS thread `new Thread(...)` per evaluation!) and **99.33% (`9,933 / 10,000`)** in `current-thread` mode.
- **Early Targeted `plutus-uplc` Fixes**:
  - **`P-DATACOST` (`1ba501bb6`)**: Stopped traversing and measuring `Data` argument sizes (`ExMemory.dataSize`) when a builtin's cost function does not depend on that argument's size (e.g., constant-cost `iData`, `bData`, `unConstrData`, `unListData`, `unMapData`, `unIData`, `unBData`, `chooseData`).
  - **Linear `ConstrArg` List Handling (`c4ecbba80`)**: Replaced $O(N^2)$ head-drop list copying during constructor field evaluation in `CekMachine` with an $O(1)$ cursor (`RemainingTerms`).

#### B. 15 Node-Wide Performance Campaigns (`perf1`–`perf15`, `f4d895f49`..`6a5e3fd0c`)
Fifteen systematic allocation-, boxing-, and asymptotic-reduction campaigns (`perf1` through `perf15`) landed across all 18 Gradle modules prior to Wave 1:
- **`plutus-uplc` & `crypto-ffi-sodium` (`perf1`..`perf15`)**:
  - **Pooled `DeepStack` Worker (`5fb73916e`)**: Replaced per-evaluation OS thread creation (`new Thread(...)`) with a pooled `DeepStack` worker, lifting `as-shipped` `uplc-turbo` from `51.37%` to `>99%`.
  - **Persistent `ConsList` (`030f01864`)**: Replaced $O(N)$ `ArrayList` copying on `mkCons` prepend with an $O(1)$ persistent `ConsList` cell.
  - **Native `blst` & `secp256k1` Fast Paths (`030f01864`, `5e9b3c740`, `b996d5773`, `095c14d6f`, `7d5748bbb`, `7d40f3009`)**: Direct `blst` affine operations, fused BLS12-381 multi-pairing, hoisted MSM scratch buffers in confined FFM arenas, single-decode `Secp256k1` ECDSA & Schnorr point verification, and reusable `ThreadLocal` message digests.
  - **CBOR & `ValueValue` Fast Paths (`7d5748bbb`, `02fb7bdce`, `5e9b3c740`, `8de4b0cb6`, `df9e6206d`, `607a17cc1`)**: Single-pass `BuiltinCbor.canonicalizeData`, inline leaf/tag skipping in `skipCborValue`, unsigned-64 `iData` fast path, direct `valueData` / `unValueData` codecs without intermediate maps, and cached `ValueValue` metrics (`totalSize`, `maxInnerLength`, `negativeAmountCount`).
  - **Positional `Case` Dispatch & Unboxed `CostModel` Budgets (`f4d895f49`, `9ff1c97e0`, `df9e6206d`)**: $O(1)$ positional indexing (`PositionalBranches`) for `Case` branches and primitive `long` budget fields in `CostModel` instead of `ExBudget` record allocation per charge.
- **`cbor` (`perf1`..`perf15`)**:
  - Primitive int-stack in `PlutusDataValidator` (`c655fa392`), zero-copy UTF-8 & definite/indefinite byte-string skipping (`7d5748bbb`, `5fb73916e`), bitmask-tracked integer-keyed map decoding (`IntKeyedMapDecoder`, `02fb7bdce`), and pre-sized `CborWriter` / `TxEnvelope` buffers.
- **`storage` (`perf1`..`perf15`)**:
  - 5-word (`40-byte`) unboxed `UtxoRun.compareKey` (`664594c61`, `d02a4657b`, `cca194e9c`), thread-local `MemTable` probe keys (`ac9367202`), two-buffer `RunScanCursor` (`df9e6206d`), streaming settled memtable flushes (`af1ace798`, `c778018d2`), and zero-copy `RawEntry` LSM compaction (`ac9367202`).
- **`ledger-conway`, `ledger-dijkstra` & `ledger-byron` (`perf1`..`perf15`)**:
  - Replaced hex-`String` map/set keys and `TreeMap` comparators with zero-clone binary keys (`Credential`, `GovActionId`, `Voter`, `Input`, `HashKey`) across `LedgerState`, `GovState`, `StakeSnapshot`, and `RewardsCalculator` (`9ee5461c1`, `a35dcfa8f`, `289830c3c`, `79efeab6a`).
  - Cached `CostModelParts`, `LegacyContextCache`, `V4TxInfoBuilder.LevelCache`, and `ScriptPurposePlan` input resolution across redeemers (`c549ebd52`, `5a72d81c7`, `0c97d180e`, `c3120f230`, `8d9afaa7f`, `dd4fa02b6`).
  - Primitive `ExUnits` and `Coin` conservation arithmetic, single-pass `ConwayOutputCodec`, and primitive `minFee` / `minUtxo` fast paths (`5a67f7908`, `67feab9e5`, `a09a2100e`, `9b941ba41`).
- **`consensus`, `network-mux`, `network-protocols` & `node-app` (`perf1`..`perf15`)**:
  - Direct `SduHeader` framing, pooled mux ingress/egress segments, and single-allocation `ChainSync` / `BlockFetch` / `TxSubmission2` / `Leios` message framing (`d84c2c7f4`, `13e434e36`, `7f1afd755`, `82473249b`, `c9e080c84`).
  - Single-decode block/header validation, incremental `BlockPacker` body-size accounting (`M-PACKQ`, `4cc6efd94`), lock-free mempool `hasTx` probes (`M-HASTX`, `0473880de`), $O(1)$ Leios seat/committee/vote-tally lookups, and streaming in-place Mithril digest verification (`50177adde`, `e266082c0`, `7567fc5f2`, `e9d87605c`).

#### C. Foundational Architectural Performance ADRs (June–Sept 2026)
- **[ADR-0003](lode/decisions/0003-ffm-for-libsodium-vrf.md) & [ADR-0008](lode/decisions/0008-confine-native-access.md)**: JDK 25 Foreign Function & Memory (FFM) bindings to `libsodium` (VRF, Ed25519, Blake2b, SHA-256), `libblst` (BLS12-381), and `libsecp256k1` (ECDSA & Schnorr).
- **[ADR-0006](lode/decisions/0006-off-heap-storage.md), [ADR-0010](lode/decisions/0010-off-heap-ledger-storage.md), [ADR-0022](lode/decisions/0022-layered-utxo-storage-engine.md), [ADR-0024](lode/decisions/0024-growable-off-heap-maps.md) & [ADR-0034](lode/decisions/0034-coalesced-settlement-fsync.md)**: Off-heap `MemorySegment` mmap storage, layered LSM UTxO store with Bloom filters, growable off-heap Robin-Hood open-addressed hash maps, and coalesced settlement `fsync`.
- **[ADR-0023](lode/decisions/0023-l2-versioned-ledger-handles.md)**: Versioned copy-on-write L2 ledger handles for multi-fork chain selection without deep state copying.
- **[ADR-0029](lode/decisions/0029-parallel-phase2-soak-evaluation.md)**: Parallel Phase-2 Plutus script evaluation across transactions during historical chain sync.

---

## Part II — Node Source Review Findings (Outside `plutus-uplc`)

Source review of algorithms and data structures in the Bean node, outside `plutus-uplc`.
Each item was found by one `codex exec --yolo -m gpt-6-astra` session and confirmed by a second session that re-read the cited file and a caller.
A quote is included only when it matches the source on disk.
This is a source review, not a profile. Nothing here is a measured speedup.

Codex stopped this loop because the API reported that its credit or usage limit was reached. The findings below are the ones both readers had already confirmed.

Reviewed: storage, CBOR, cryptography, consensus, Leios, the Conway data plane, Conway governance plus Byron and Dijkstra, the multiplexer, chain-sync, block-fetch, tx-submission, peer selection, the node pipeline, forge, sync, replay, Mithril, diffusion, diagnostics, and the observability seam.

Left out: `plutus-uplc`, Dijkstra sources under a `plutus` directory, `benchmark`, `testkit`, and the node bench, deploy, egress, and perf tools.

## Counts

- Rounds finished: 7
- Confirmed, matched to source, and not a duplicate: 94
- Duplicates of an earlier site dropped: 0
- Sent to a second reader: 102
- Rejected or dropped by the second reader: 8
- Second reader confirmed, quote did not match the file, withheld: 0

## Rounds

- Round 1 (2026-11-05T05:35:57Z): sent 22, confirmed 18
- Round 2 (2026-11-05T05:44:40Z): sent 24, confirmed 23
- Round 3 (2026-11-05T05:54:17Z): sent 19, confirmed 18
- Round 4 (2026-11-05T06:01:50Z): sent 10, confirmed 10
- Round 5 (2026-11-05T06:09:55Z): sent 14, confirmed 13
- Round 6 (2026-11-05T06:19:01Z): sent 13, confirmed 12
- Round 7 (2026-11-05T06:23:06Z): sent 0, confirmed 0, unfinished 01, 02, 03, 04, 05, 06, 07, 08, 09, 10 — stopped on Codex credits

## Findings

### 01 Storage

#### r1-01-1 EB pruning blocks deposits while rewriting all surviving transaction bodies

- Round: 1
- Severity: high
- Cost: lock stall
- Grows with: retained history
- Location: `storage/src/main/java/com/zw3rk/bean/storage/EbTxStore.java:864-867`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/LeiosBootWiring.java`
- Hot path: Live EB deposits through put/putIfAbsent contend with pruneBelow/pruneUncertifiedBelow.
- Mechanism: Both pruning methods hold the same monitor as put and wait for their I/O task to finish. Removing even one record triggers a scan of all indexed EBs, sorting of survivors, reading/checksumming/rewriting every surviving body, fsync, and index reconstruction. With N records, S survivors and B surviving bytes, the locked work is O(N + S log S + B). Certified survivors accumulate with archival chain history, so recurring uncertified cleanup increasingly stalls live deposits.
- Why this runs: The class documents live adopted-block folding as a writer at lines 64–66 and uncertified pruning under every retention policy at lines 103–118. Internally, synchronized pruning calls retainAllOnIoThread, which waits in onStoreThread while retaining the monitor required by put/putIfAbsent. External node wiring is outside the permitted scope.
- Second read: Live EB observers call putIfAbsent at line 168. Both deposit methods share the monitor held by synchronized pruning while onStoreThread waits for completion. Pruning scans the entire index; any removal triggers survivor sorting, body reads, CRC checks, rewriting, fsync and index reconstruction. HistoryRetention invokes both pruning methods, and LocalServicesStage starts the uncertified collector even under archival retention, where certified history remains. The work scales with retained records and surviving bytes. Stall duration was not measured.

```java
for (Map.Entry<EbKey, long[]> survivor : survivors) {
          long from = survivor.getValue()[0];
          int byteLen = (int) survivor.getValue()[1];
          ByteBuffer record = readAt(current.channel(), from, byteLen);
```

#### r2-01-1 LSM compaction holds the store monitor while rebuilding an entire tier

- Round: 2
- Severity: high
- Cost: lock stall
- Grows with: UTxO set
- Location: `storage/src/main/java/com/zw3rk/bean/storage/LsmUtxoStore.java:907-913`
- Caller: `consensus/src/main/java/com/zw3rk/bean/consensus/utxo/SnapshotUtxoLsm.java`
- Hot path: SnapshotUtxoLsm.applyBlock → applyDiff → compactOnce → compactSegment; MultiForkUtxoSink.persistUpTo → checkpointResume → compactOnce.
- Mechanism: compactOnce is synchronized and retains its monitor throughout the merge, data/index/bloom writes, fsyncs, manifest publication, and old-run deletion. flush takes the same monitor. The selected tier's entries and bytes grow with the stored UTxO set; limiting the operation to one tier does not bound its size. Live callers also retain their application monitors, so large compactions stall block application and settlement.
- Why this runs: SnapshotUtxoLsm.java:1094 synchronizes applyDiff, whose periodic settlement branch calls compactOnce at 1174. The multi-fork path also reaches it through synchronized MultiForkUtxoSink.persistUpTo at 342-364 and synchronized SnapshotUtxoLsm.checkpointResume at 1449-1457. These are live settlement paths.
- Second read: compactOnce is synchronized and calls compactSegment without releasing the monitor. The builder drains the selected tier, writes data/index/bloom files, and forces them; manifest publication and old-run deletion also remain under that monitor. flush uses the same monitor. Tier entries and bytes can grow with the stored UTxO set; fanout does not cap their size. Block application reaches compactOnce through synchronized applyDiff at line 1174. BootServices also invokes MultiForkUtxoSink.persistUpTo periodically, reaching synchronized checkpointResume and compaction while holding the sink monitor shared with block application. Stall duration was not measured.

```java
UtxoRun merged =
        UtxoRun.buildSortedUpToRaw(
            providerDirectory,
            runName(nextRunSeq),
            mergeIterator(segment, dropTombstones, baseFloor),
            mergedUpperBound,
            bitsPerKey);
```

### 04 Leios

#### r6-04-1 Dropped subscriptions retain the growing notification log

- Round: 6
- Severity: high
- Cost: unbounded retention
- Grows with: retained history
- Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/demo/LeiosRelayStore.java:1661-1665`
- Caller: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/demo/DemoLeiosNotifyServer.java`
- Hot path: W41+ LeiosNotify peer serving and relay announcement/vote publication.
- Mechanism: scanLog stores complete NotificationNode objects in deferredVotes (1843-1844). Each node retains its successor through next (469, 1017-1018). If a subscriber stops RequestNext after receiving an EB-class message with votes still deferred, exceeding maxSubscriberLag calls drop(), which releases only cursor. The deferred node continues retaining every subsequently appended notification, including ranking-block headers. Memory grows with notification history despite subscriber eviction, until the peer resumes or its connection ends.
- Why this runs: LeiosBootWiring.java:495-501 attaches this store to inbound node serving. RelayServer.java:1734-1752 constructs DemoLeiosNotifyServer with notificationSource(leiosWire). Its W41 loop waits for RequestNext before invoking the subscription again (DemoLeiosNotifyServer.java:255-260,369-374). Regular KeepAlives preserve the bearer while this mini-protocol remains idle (RelayServer.java:1595-1597,1653-1659).
- Second read: scanLog stores complete NotificationNodes in deferredVotes (1843–1844) and can return an EB-class message while votes remain deferred. Each node strongly retains its successor through next (469, 1017–1018). Appending beyond maxSubscriberLag invokes drop() and removes the subscription from the registry (1028–1037), but leaves deferredVotes intact. The opened peer-serving caller waits without a timeout for RequestNext (255–260, 369–374), retaining its source without invoking scanLog's dropped-state cleanup. RelayServer wires this source into inbound serving (1734–1752) and independently answers KeepAlives (1653–1659). Thus an idle notify subscriber on a live bearer can retain all subsequently appended notification history despite eviction; retention is not bounded by one block or the lag limit.

```java
private void drop() {
      dropped = true; // before the release, so next() cannot re-pin the log unnoticed
      markReleased();
      cursor = null;
    }
```

### 05 Ledger data plane

#### r1-05-1 Block-adoption revalidation holds the admission monitor across the entire mempool

- Round: 1
- Severity: high
- Cost: lock stall
- Grows with: mempool
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:5936-5939`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/MempoolPruneBlockSink.java`
- Hot path: Block or adopted-batch reconciliation: pruneConfirmed -> revalidate -> revalidateIncremental.
- Mechanism: revalidate holds synchronized(this) while the incremental pass creates a fresh working overlay, checks every held transaction, and replays every survivor's UTxO delta. The critical section performs at least O(M) work for M held transactions and prevents concurrent admission from acquiring the same monitor.
- Why this runs: The documented block-adoption entry point pruneConfirmed calls revalidate at line 6571. revalidate invokes revalidateIncremental inside its monitor at lines 5793-5805. The no-op and confirmed-set shortcuts default off, so ordinary reconciliation reaches this pass. External adoption callers were outside the allowed file list.
- Second read: Block application and batch flushing call the three-argument pruneConfirmed at caller lines 509 and 832. Its fallback calls revalidate at Mempool line 6658. revalidate holds synchronized(this) while revalidateIncremental scans every accepted transaction and applies each survivor's delta. Admission acquires the same monitor at line 3695. Both reconciliation shortcuts default off, so ordinary full-validation reconciliation performs at least O(M) work under the admission monitor.

```java
for (Map.Entry<String, Tx> entry : accepted.entrySet()) {
        String idHex = entry.getKey();
        Tx tx = entry.getValue();
        String dropReason = incrementalDropReason(tx, now, accountsForPass);
```

#### r1-05-2 Stateful admission copies and replays the held mempool

- Round: 1
- Severity: high
- Cost: asymptotic
- Grows with: mempool
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:8487-8487`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/relay/MempoolTxConsumer.java`
- Hot path: Full-validation admission of transactions requiring account, registration, pool, committee, or governance state.
- Mechanism: Each qualifying candidate copies accepted.values() and builds an account/certificate pass over previously held transactions. beginAccountsPass scans that replay collection and folds its relevant effects. This adds O(M) work per admission and O(M^2) cumulative work over an accumulating burst of M qualifying transactions, even below capacity.
- Why this runs: admit enters synchronized(this) at line 3695 and reaches validate through admitInternal, rejectionOf, and validateForAdmission. The stateful/registration checks at lines 8462-8480 select this path whenever the candidate needs those views and no account pass is already open.
- Second read: Peer admission calls admitNodeWide at caller line 204, which calls mempool.admit at line 249. The below-capacity path reaches rejectionOf, validateForAdmission and validate under the monitor. Qualifying stateful or registration candidates without an accounts pass copy all accepted transactions; beginAccountsPass scans that replay collection and folds applicable account, certificate, DRep and governance effects. The copy alone costs O(M) per qualifying admission, yielding quadratic cumulative copying during an accumulating qualifying burst.

```java
beginAccountsPass(List.copyOf(accepted.values()), List.of(tx), stateful);
```

#### r2-05-1 Byte-cap admission replays the surviving mempool under the admission monitor

- Round: 2
- Severity: high
- Cost: lock stall
- Grows with: mempool
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:4191-4200`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/relay/MempoolTxConsumer.java`
- Hot path: LocalTxSubmission or TxSubmission2 -> Mempool.admit -> admitInternal -> admitWithEviction.
- Mechanism: When a new transaction exceeds the remaining byte budget, full-validation admission copies the held list and replays every survivor into a fresh overlay while holding the monitor acquired at line 3695. This entails O(M) work and allocation for M held transactions even when only one eviction is needed. Candidates that subsequently fail validation still pay the replay. Concurrent admissions and block-adoption pruneConfirmed calls need the same monitor.
- Why this runs: NodeToClientServer.admit and MempoolTxConsumer.admitNodeWide call this admission path. At lines 3911-3943, the incremental shedding policy applies only when the byte budget still fits; byte pressure reaches admitWithEviction even with that policy enabled. MempoolPruneBlockSink calls pruneConfirmed during block adoption, which acquires this monitor at line 6647.
- Second read: admitNodeWide calls mempool.admit. Admission holds synchronized(this), and byte pressure bypasses the pure-count-cap policy and reaches admitWithEviction. It copies accepted.values(), scans survivors and replays their input/output deltas before validating the candidate. Work scales with the held mempool, including when only one eviction is needed or subsequent validation rejects. Block-adoption pruneConfirmed acquires the same monitor.

```java
OverlayUtxoMap scratch = new OverlayUtxoMap(validationBase);
    List<Tx> kept = new ArrayList<>(byteSurvivors.size());
    for (Tx survivor : byteSurvivors) {
      if (countVictimIds.contains(HEX.formatHex(survivor.transaction().txId()))) {
        continue; // shed for the tx-count cap (a local one only beyond the I1 reserve — step 1b)
      }
      if (resolves(survivor, scratch)) {
        applyDeltaTo(scratch, survivor);
        kept.add(survivor);
      }
```

#### r5-05-1 Each pool-registration recheck copies the mempool-wide VRF maps

- Round: 5
- Severity: high
- Cost: allocation per item
- Grows with: mempool
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java:6142-6147`
- Caller: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java`
- Hot path: Block adoption → MempoolPruneBlockSink.applyBlock → Mempool.pruneConfirmed → incremental revalidation → requireParentStateRules → requireW42PoolVrfOccurrence.
- Mechanism: Every pool-registration transaction creates fresh HashMap tables and nodes for both VRF maps in the pass-wide certificate state. That state covers pool IDs referenced throughout the held mempool. With P distinct pools and R registration transactions, one revalidation allocates Θ(RP) map entries, potentially quadratic in mempool size, while holding the admission monitor. The pre-W42 branch performs equivalent copies at lines 6077-6082.
- Why this runs: MempoolPruneBlockSink.java:495-509 invokes pruning on ordinary per-block adoption. Mempool.beginAccountsPass collects pool IDs across accepted transactions at lines 3277-3287; incrementalDropReason calls requireParentStateRules at line 6117. StatefulValidationWiring.java:312-313 wires the VRF source. The check runs at protocol major 11 or later; W42 selects the cited branch.
- Second read: Block adoption calls pruneConfirmed, which reaches incremental revalidation under the admission monitor. Mempool.java:5934 seeds the certificate pass from all accepted transactions; lines 3277-3280 collect their pool-ID union. Each registration recheck reaches requireParentStateRules at line 6117 and copies both pass-wide VRF maps afresh. With the source wired, protocol major >=11 and W42 active, allocation scales with populated pass-wide pool entries per registration, permitting quadratic total growth.

```java
if (activeVrf == null) {
        activeVrf =
            certState == null ? new HashMap<>() : new HashMap<>(certState.poolVrfKeyHashes());
        futureVrf =
            certState == null ? new HashMap<>() : new HashMap<>(certState.poolFutureVrfKeyHashes());
      }
```

### 06 Ledger governance and other eras

#### r1-06-1 New voters traverse retained vote layers, producing quadratic accumulation

- Round: 1
- Severity: high
- Cost: asymptotic
- Grows with: retained history
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/GovState.java:662-672`
- Caller: `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java`
- Hot path: Dijkstra mempool phase-1 hierarchy validation and ordered-block governance application.
- Mechanism: Each added voter is looked up through the existing overlay chain to maintain its size. A previously unseen voter traverses all H retained layers: Θ(H) work for one vote. N successive layers introducing distinct voters therefore require Θ(N²) lookups between compactions. The growing input is governance history from earlier transactions and blocks.
- Why this runs: DijkstraTxAdmission.validatePhase1 installs govStatePass and invokes validator.validate at lines 418–438. DijkstraLedgerValidator reaches levelStates at line 1506, which applies W42+ subtransaction governance at lines 778–779. GovState.applyTx delegates to applyAll, whose lines 303–304 append the overlay. LedgerAccountingProvider also applies accumulated governance transaction by transaction through LedgerAccountingGovernanceState.apply.
- Second read: DijkstraTxAdmission installs govStatePass and calls validate at lines 418–438. The validator calls levelStates at 1506, which applies W42+ subtransaction governance at 778–779. GovState.applyTx reaches overlay insertion at 303–304. An unseen voter recursively searches all retained layers for that action, costing Θ(H); N successive layers introducing distinct voters cost Θ(N²). Layers persist across transactions and blocks. Compaction is explicit, and proposal removal limits retention.

```java
for (Voter voter : latest.keySet()) {
        if (base.get(voter) == null) {
          s++;
        }
      }
      this.size = s;
    }

    @Override
    public Vote get(Voter voter) {
      return latest.containsKey(voter) ? latest.get(voter) : base.get(voter);
```

### 09 Node pipeline

#### r2-09-1 Missing EB closures hold the common adoption lock through network retries

- Round: 2
- Severity: high
- Cost: lock stall
- Grows with: peer table
- Location: `node-app/src/main/java/com/zw3rk/bean/node/AdoptionSinkCoordinator.java:43-50`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/NodeFollower.java`
- Hot path: Network and local block adoption → AdoptionSinkCoordinator → composed state sink → EbFoldingBlockSink.obtainClosure.
- Mechanism: The shared adoption lock covers the entire delegate call. On a Leios certifying block with a missing closure, that call performs synchronous peer-source fetches, bounded awaits, and retry sleeps. The live configuration adds a 45-second retry phase after the initial attempts; source fetches occur inside that phase. Other network, reorg, and local-forge applications requiring this lock wait throughout. This reports network waiting under the lock, not the necessary serialization of ledger mutations.
- Why this runs: FollowSinkStage:147-167 composes the live folded sinks and :225-227 wraps them in this coordinator. FoldSinkStage:420-481 installs EbFoldingBlockSink and the live closure-stall budget. EbFoldingBlockSink:1116 calls obtainClosure during block application; :1490-1509 and :1544-1578 perform fetches, waits, and sleeps. FoldSinkStage:222-242 supplies the peer-fetch callback. adoptLocal at AdoptionSinkCoordinator:87-96 acquires the same lock.
- Second read: NodeFollower:2154 applies through the sink; FollowSinkStage:225-227 installs the shared coordinator. The folded sink calls obtainClosure during certifying-block application. FoldSinkStage supplies a synchronous closureSources.sweep callback, whose loop visits every configured source until success. Missing-closure fetch work therefore grows with the closure peer set while the adoption lock remains held. Retries, awaits, and the default 45,000 ms stall phase also run under that lock; synchronous sweeps can overrun the stall deadline.

```java
@Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    lock.lock();
    try {
      delegate.applyBlock(point, rawBlock);
    } finally {
      lock.unlock();
    }
```

#### r3-09-2 Epoch rollover replays the whole chain under the block-application monitor

- Round: 3
- Severity: high
- Cost: lock stall
- Grows with: chain length
- Location: `node-app/src/main/java/com/zw3rk/bean/node/FromGenesisEpochNonce.java:454-461`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/FollowSinkStage.java`
- Hot path: Live from-genesis producer adoption → synchronized applyBlock → maybeReconcileAtEpochRollover → refoldFromStore.
- Mechanism: Each epoch rollover performs O(N) stored-block reads, decodes, and nonce folds for the complete local chain while the outer applyBlock retains the instance monitor. This synchronously delays adoption and blocks other synchronized nonce operations. The recurring pause grows with chain length; it occurs at epoch boundaries rather than every ordinary block.
- Why this runs: BootServices.java:339-358 constructs this engine for producers booting from genesis. FollowSinkStage.java:210-211 installs it in the live adoption sink. Its synchronized applyBlock calls reconciliation at line 310; reconciliation defaults to enabled at line 536 and invokes refoldFromStore at line 543.
- Second read: FollowSinkStage:210-211 installs the nonce engine in the live adoption sink. Synchronized applyBlock calls epoch reconciliation at line 310; with a genesis-holding store, reconciliation defaults to enabled and calls refoldFromStore at line 543. The traversal reads, decodes, and folds the complete stored chain while retaining the outer instance monitor. bulkFolding prevents recursive reconciliation, not monitor retention. This recurs at epoch rollover.

```java
Optional<StoredBlock> cursor = readBlockOrRecordHole(() -> chainDbForRefold.next(null), 0L);
      first = cursor;
      while (cursor.isPresent()) {
        StoredBlock b = cursor.get();
        applyBlock(new LedgerPoint(b.slotNo(), b.hash()), b.body());
        final long next = b.blockNo() + 1;
        cursor = readBlockOrRecordHole(() -> chainDbForRefold.atNumber(next), next);
      }
```

### 01 Storage

#### r1-01-2 History pruning holds the chain lock across bulk removal and filesystem I/O

- Round: 1
- Severity: medium
- Cost: lock stall
- Grows with: retained history
- Location: `storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:2325-2327`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/HistoryRetention.java`
- Hot path: Block adoption and ChainSync/BlockFetch reads contend with background history pruning.
- Mechanism: The ChainDb monitor covers the entire immutable-store prune. That operation copies and scans retained segments, removes each discarded block from both indices, waits for in-flight reads, closes segment channels, unlinks files and forces the directory. Lock duration therefore includes O(retained segments + discarded blocks) work and filesystem latency. addBlock, get and header/successor reads require the same monitor, including reads of volatile blocks.
- Why this runs: Pruner.java:34–36 identifies chainDb::pruneBelow as the production callback; tick invokes it at line 103 when a non-archival retention horizon advances. ChainDb.addBlock at lines 638–640 and get at lines 1975–1977 acquire this same monitor. The internal pruning path reaches ImmutableDb.unhookSegment and unlinkLingering.
- Second read: HistoryRetention lines 128–136 wires and starts the production pruner; Pruner.tick invokes it when a non-archival horizon advances. ImmutableDb copies and scans retained segments, removes discarded blocks from both indices, waits for reads to drain, closes channels, deletes files and forces the directory while ChainDb retains its monitor. Opened NodeFollower confirms sync calls addBlock, and ChainDbChainReader confirms peer serving calls get; both require that monitor. Cost tracks retained segments and discarded blocks, plus filesystem latency. Archival history pruning is bypassed.

```java
synchronized (this) {
      return immutable.pruneBelow(horizonSlot);
    }
```

#### r1-01-3 Collateral-fee history accumulates permanently in the live heap

- Round: 1
- Severity: medium
- Cost: unbounded retention
- Grows with: retained history
- Location: `storage/src/main/java/com/zw3rk/bean/storage/CollateralFeeStore.java:220-220`
- Caller: `consensus/src/main/java/com/zw3rk/bean/consensus/utxo/CollateralFeeRecorder.java`
- Hot path: Recording collateral fees during block application.
- Mechanism: Each distinct fee-bearing block adds a permanent nested map of transaction IDs and fee values to byBlock. No eviction follows settlement, rollback or history pruning. Heap usage grows with all fee-bearing blocks and transactions ever recorded, including abandoned forks. Restart reloads the entire durable history into the same live map. Skipping empty records and deduplicating identical blocks reduce growth but do not bound it.
- Why this runs: The class documents the block-applying UTxO sink recording fees and the subsequent live fold reading them at lines 45–48. record inserts the history at line 220; open reconstructs it through scan/scanTail. External block-apply wiring is outside the permitted scope. This finding concerns retained identifiers and fee values.
- Second read: CollateralFeeRecorder's block-apply methods call afterApply, which records nonempty fees at line 234; NodeBootstrap wires this recorder into the live UTxO sink. Each distinct recorded block retains an immutable transaction-fee map. No eviction exists: rollback only delegates to the UTxO sink, and the sole byBlock.clear precedes rebuilding the complete disk index. Thus cumulative heap retention grows with recorded fee-bearing history, including subsequently abandoned forks. This confirms retained-memory growth, not a history-wide scan on each insertion.

```java
byBlock.put(key, Map.copyOf(entry));
```

#### r2-01-2 Address queries copy every live LSM value before filtering

- Round: 2
- Severity: medium
- Cost: allocation per item
- Grows with: UTxO set
- Location: `storage/src/main/java/com/zw3rk/bean/storage/UtxoRun.java:1150-1152`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/localclient/LocalStateQueryDispatcher.java`
- Hot path: N2C GetUTxOByAddress → SnapshotNodeQueryState.utxoByAddressCbor → SnapshotUtxoLsm.byAddress → LsmUtxoStore.scanLive → UtxoRun.valueAt.
- Mechanism: For each winning live entry in the settled LSM runs, scanLive materializes the complete value and a Present wrapper before invoking the address predicate. It also clones each emitted run key at LsmUtxoStore.java:590. An uncached query with no matches therefore allocates O(N) arrays and copies all N live values despite returning an empty result. The response-size limit bounds matches, not this allocation.
- Why this runs: LocalStateQueryDispatcher.java:598 dispatches the live address query through SnapshotNodeQueryState.java:211-212. SnapshotUtxoLsm.java:591-600 calls scanLive and filters inside its callback. Different address requests or a changed store generation miss the single-answer cache and repeat the scan.
- Second read: The live N2C dispatcher calls utxoByAddressCbor at line 598; SnapshotNodeQueryState forwards to SnapshotUtxoLsm.byAddress. On a cache miss with a nonempty address set, byAddress calls scanLive and filters addresses inside its callback. scanLive obtains each winning run value through valueAt and clones its key before invoking that callback. Thus an unmatched query still allocates and copies values across the settled live UTxO entries. The response-byte limit counts matches and does not bound this scan. N2cWiring connects these handlers to the live UTxO instance.

```java
byte[] out = new byte[len];
    MemorySegment.copy(data, ValueLayout.JAVA_BYTE, offset, out, 0, len);
    return new UtxoLookup.Present(out);
```

### 03 Consensus

#### r1-03-1 Address queries rescan the whole UTxO on cache misses

- Round: 1
- Severity: medium
- Cost: asymptotic
- Grows with: UTxO set
- Location: `consensus/src/main/java/com/zw3rk/bean/consensus/utxo/SnapshotUtxoLsm.java:2035-2041`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/localclient/SnapshotNodeQueryState.java`
- Hot path: Live N2C GetUTxOByAddress request → byAddress → scanTable, followed by overlay.scanLive.
- Mechanism: An uncached request traverses every snapshot entry and every settled overlay output, even when querying one address with no matches. The snapshot loop also materializes a key and Transaction.Input before filtering by address. The single-entry cache requires identical addresses and an unchanged generation; block application invalidates that generation. Response byte limits do not bound traversal for sparse or empty results.
- Why this runs: SnapshotUtxoView declares byAddress as the live N2C query surface, and LiveUtxo extends that interface. SnapshotUtxoLsm.byAddress calls scanTable at 533–555 and scans the overlay at 591–610. applyDiff invalidates the query cache at 1192, so a client polling after each applied block repeatedly reaches this traversal.
- Second read: Live N2C dispatch calls utxoByAddressCbor, which calls byAddress. For a nonempty address query missing the cache, byAddress scans the snapshot and settled overlay. The snapshot loop materializes each key and input before address filtering. Response limits count matches, so an unmatched address still requires full traversal. Cache reuse requires identical query bytes and generation; applyDiff invalidates the generation.

```java
long n = r.readMapHeader();
      boolean indef = n < 0;
      for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
        byte[] key = CborSegments.bytes(r.readByteString()); // MemPack TxIn
        MemorySegment value = r.readByteString(); // MemPack TxOut (mmap slice)
        visitor.visit(inputOf(key), value);
      }
```

#### r1-03-2 DRep unregistration allocates one rollback entry per existing delegator

- Round: 1
- Severity: medium
- Cost: allocation per item
- Grows with: stake set
- Location: `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/GovernanceTracker.java:1575-1577`
- Caller: `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/CompositeBlockSink.java`
- Hot path: Block application → GovernanceTracker.foldChecked → foldPending → recordPendingTouches → recordPendingDelTouches.
- Mechanism: One DRep unregistration traverses all D existing delegators and inserts a LinkedHashMap undo entry for each staker not already captured in the block. This costs O(D) work and allocations; D can encompass the entire delegated stake set and is independent of transaction size. The entries remain in the block checkpoint until bounded history eviction.
- Why this runs: CompositeBlockSink.applyBlock dispatches to applyDecoded or applyBlock. Both GovernanceTracker entry points reach foldChecked, which calls foldPending at 950. Its normal timer-disabled branch calls recordPendingTouches at 1144, which invokes recordPendingDelTouches for the block's delegation certificates at 1297–1298.
- Second read: CompositeBlockSink dispatches block application to applyDecoded or applyBlock, reaching foldChecked, foldPending, recordPendingTouches and this unregistration loop. delegatorsOf returns the existing state's DRep membership set. Each previously uncaptured staker adds a LinkedHashMap undo entry, so one certificate can cause stake-sized traversal and allocation independently of block size. Checkpoints retain these entries until bounded history eviction.

```java
for (Credential staker : delegationState.delegatorsOf(cred)) {
        pendingDelegations.computeIfAbsent(staker, delegationState::delegationOf);
      }
```

#### r2-03-1 Live chain selection copies and sorts the entire candidate-peer table

- Round: 2
- Severity: medium
- Cost: asymptotic
- Grows with: peer table
- Location: `consensus/src/main/java/com/zw3rk/bean/consensus/MultiPeerSelection.java:374-384`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java`
- Hot path: Steady-state ChainSync RollForward handling → MultiPeerFollower.flush → selectAndMaybeSwitch → bestPeer → strictBestCandidate.
- Mechanism: For P candidate peers, each selection allocates O(P) temporary reference storage, sorts all entries in O(P log P) worst-case time, then scans them. Sorting happens before eligibility filtering, including when no candidate beats the current chain. This work scales with the peer table and executes while the caller holds selectionMonitor.
- Why this runs: MultiPeerFollower.java:4681-4684 flushes whenever a received header reaches the peer's advertised tip. flush calls selection at 4860; selectionMonitor is acquired at 4904 and bestPeer is called at 4927. MultiPeerSelection.java:122-127 routes ordinary followers and relayed producers to this overload. Thus live tip messages reach the whole-table sort.
- Second read: For more than one candidate, this copies the entire supplied peer map, sorts it before eligibility filtering, and scans it: O(P) temporary storage and O(P log P) worst-case sorting. Opened caller lines 4681–4684, 4837–4860 and 4904–4927 establish live-tip RollForward → flush → selection.bestPeer under selectionMonitor. bestPeer routes ordinary selection to this overload.

```java
List<Map.Entry<String, SelectView>> ordered = new ArrayList<>(candidateTips.entrySet());
    ordered.sort(Map.Entry.comparingByKey());
    for (Map.Entry<String, SelectView> e : ordered) {
      if (!order.preferCandidate(ourTip, e.getValue())) {
        continue; // not eligible: our chain stays preferred over this candidate
      }
      if (bestView == null || UNRESTRICTED_ORDER.preferCandidate(bestView, e.getValue())) {
        bestView = e.getValue();
        best = e.getKey();
      }
    }
```

#### r2-03-2 Epoch-boundary enforcement holds the live ledger lock through a full transition and undo

- Round: 2
- Severity: medium
- Cost: lock stall
- Grows with: stake set
- Location: `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/LedgerStateTracker.java:1524-1527`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/BlockValidator.java`
- Hot path: Multi-peer branch admission with cardano.bean.multipeer.ledgerGate=enforce → BlockValidator.boundaryViews → LedgerStateTracker.tickedView at an epoch boundary.
- Mechanism: The enclosing method is synchronized at line 1475. It holds the tracker monitor throughout the dry-run epoch transition and undo, including reward computation and stake snapshot freezing/rotation in advanceEpochTo. applyBlock, certStateForValidation and reward-account lookup require the same monitor. Concurrent block application and mempool admission reads therefore wait for stake-sized work, even when they need only a few accounts. This occurs at epoch boundaries, not every ordinary block.
- Why this runs: In ENFORCE mode, ChainDbReorgExecutor.java:815-822 validates branches synchronously. MultiPeerBranchLedgerGate.java:943,959,1007 selects the live unpinned validator; BlockValidator.java:2237-2254 then calls tickedView across an epoch boundary. StatefulValidationWiring.java:273,276-279,332 wires this same tracker into mempool account/certificate reads and block validation. The default asynchronous MONITOR path skips the dry run; ENFORCE is operational branch admission, not a diagnostic.
- Second read: The enclosing tickedView is synchronized. advanceEpochTo computes rewards and ticks the epoch; RewardsCalculator scans the stake snapshot, and LedgerState.freezeLiveSnapshot copies all delegations. LedgerState.dryRun performs undo before returning, still under the tracker monitor shared by applyBlock, certStateForValidation and lookup. Opened ChainDbReorgExecutor and MultiPeerBranchLedgerGate establish synchronous ENFORCE forward-branch admission through judgeBranchFromLiveTip; BlockValidator.boundaryViews calls the wired tracker at epoch boundaries. StatefulValidationWiring connects that tracker to mempool reads. This applies when dryRun can open its journal frame; pinned MONITOR validation bypasses it. Actual contention duration was not measured.

```java
try {
      view =
          ledgerState.dryRun(
              () -> advanceEpochTo(request.slot(), request.dijkstraBlock()),
```

#### r3-03-1 Background fork validation reconstructs governance under the block-apply lock

- Round: 3
- Severity: medium
- Cost: lock stall
- Grows with: retained history
- Location: `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/GovernanceTracker.java:2038-2040`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/AnchoredBranchLedger.java`
- Hot path: MultiPeerBranchLedgerGate.judgeJob → validateNow → judgeFromAncestor → AnchoredBranchLedger.judge → GovernanceTracker.govStateAt.
- Mechanism: The synchronized govStateAt method walks checkpoints between the live tip and requested ancestor, merging their undo maps. When those overrides are nonempty, it also copies the active proposal, metadata and vote maps before releasing the monitor. Work grows with retained checkpoints and their governance changes, plus active governance state. Concurrent applyBlock and applyDecoded require the same monitor and must wait.
- Why this runs: MultiPeerBranchLedgerGate defaults to MONITOR and runs non-forward branch jobs on its multipeer-gate-monitor thread (lines 795, 834-841). AnchoredBranchLedger:234 requests governance at the ancestor while the follower can continue applying blocks through synchronized GovernanceTracker methods at lines 678 and 692.
- Second read: The synchronized govStateAt traverses retained checkpoints and merges their undo maps, then copies governance maps when overrides are nonempty. AnchoredBranchLedger calls it at line 234; the asynchronous MultiPeerBranchLedgerGate fork-validation path reaches that caller. applyBlock and applyDecoded require the same tracker monitor, so reconstruction can delay them. Retention limits and the tip fast path bound or avoid this work in some cases.

```java
tabledOverrides.putAll(checkpoint.priorTabled());
      metaOverrides.putAll(checkpoint.priorMeta());
      votesOverrides.putAll(checkpoint.priorVotes());
```

#### r3-03-2 Whole-UTxO requests rebuild an ordered map of settled outputs

- Round: 3
- Severity: medium
- Cost: asymptotic
- Grows with: UTxO set
- Location: `consensus/src/main/java/com/zw3rk/bean/consensus/utxo/SnapshotUtxoLsm.java:716-720`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/localclient/ChainNodeQueryState.java`
- Hot path: LocalStateQueryDispatcher GetUTxOWhole → ChainNodeQueryState/SnapshotNodeQueryState.utxoWholeCbor → SnapshotUtxoLsm.wholeCbor.
- Mechanism: Each request inserts settled post-snapshot outputs into a fresh TreeMap before streaming the base. For S eligible overlay outputs fitting the response budget, this adds O(S log S) work and O(S) auxiliary entries, including copied keys. S can approach the whole live UTxO on a long-running or from-genesis node. The byte limit bounds retained results, but exceeding it only returns from individual callbacks: the overlay scan continues before the request fails.
- Why this runs: LocalStateQueryDispatcher:591 handles live query tag 7 by calling utxoWholeCbor. ChainNodeQueryState:184 and SnapshotNodeQueryState:217 delegate directly to the live UTxO store. This allocation and ordering work occurs on every whole-UTxO request, rather than only during snapshot import.
- Second read: LocalStateQueryDispatcher handles GetUTxOWhole through utxoWholeCbor, which delegates to wholeCbor. Each request builds a fresh TreeMap of eligible settled overlay outputs, costing O(S log S) insertion work and O(S) entries within the byte budget. These outputs accumulate across blocks. On overflow the callback returns, but LsmUtxoStore.scanLive continues traversing the overlay before wholeCbor throws.

```java
UtxoKey k = new UtxoKey(Arrays.copyOf(key, 32), ixOf(key, 32));
            if (!(net.get(k) instanceof UtxoLookup.Tombstone)) {
              extraBytes[0] += 36L + value.length;
              if (extraBytes[0] <= maxBytes) {
                extra.put(k, value);
```

#### r5-03-1 UTxO checkpoint I/O holds the monitor needed by block application

- Round: 5
- Severity: medium
- Cost: lock stall
- Grows with: UTxO set
- Location: `consensus/src/main/java/com/zw3rk/bean/consensus/utxo/SnapshotUtxoLsm.java:1453-1462`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/MultiForkUtxoSink.java`
- Hot path: Periodic overlay checkpoint → MultiForkUtxoSink.persistUpTo → SnapshotUtxoLsm.checkpointResume; live block application publishes through synchronized adoptHandle.
- Mechanism: checkpointResume is synchronized and retains the live-view monitor across compaction of accumulated UTxO runs and checkpoint(), whose atomicPublish performs file and directory fsyncs. Block publication needs that same monitor, so maintenance I/O serializes live application. The direct single-peer persistUpTo path likewise holds the monitor shared with applyDiff throughout settlement, compaction and checkpointing. This is accumulated overlay maintenance, not work confined to one block.
- Why this runs: LocalServicesStage starts BootServices.startOverlayCheckpointLoop for a live overlay. Every 60 seconds it calls persistUpTo when running; MultiForkUtxoSink reaches checkpointResume(target, false) whenever the durable frontier advances. Its normal applyForwardDiff path calls publish(), which calls adoptHandle. Without the multi-fork sink, the loop invokes SnapshotUtxoLsm.persistUpTo directly.
- Second read: checkpointResume is synchronized and holds the same instance monitor required by adoptHandle across compaction and checkpoint file/directory force(true). LsmUtxoStore.compactOnce merges an entire eligible level segment; compactSegment streams its accumulated UTxO entries into a new run. One merge is bounded in count, not in entries or bytes, so its work can grow with the UTxO set. LocalServicesStage starts BootServices' 60-second loop, which invokes MultiForkUtxoSink.persistUpTo and then checkpointResume(target, false) when the durable frontier advances. Block application reaches applyForwardDiff → publish → adoptHandle. Additionally, synchronized persistUpTo holds the sink monitor also required by applyForwardDiff. The direct SnapshotUtxoLsm.persistUpTo path likewise holds the applyDiff monitor through folding, compaction and checkpointing. This confirms runtime serialization over accumulated state; stall duration is unmeasured.

```java
try {
      if (flushAll) {
        overlay.flush(settled.slot()); // flush all — resume from the live tip next start
      }
      overlay.compactOnce(); // bounded; a background compactor is a later refinement
    } catch (IOException e) {
      throw new UncheckedIOException("flushing/compacting the UTxO overlay failed", e);
    }
    this.settledPoint = settled;
    checkpoint(settledPoint);
```

#### r6-03-1 Live block adoption copies the entire retained candidate-header chain

- Round: 6
- Severity: medium
- Cost: allocation per item
- Grows with: retained history
- Location: `consensus/src/main/java/com/zw3rk/bean/consensus/CandidateFragment.java:350-355`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java`
- Hot path: MultiPeerFollower.handle → flush → selectAndMaybeSwitch → fragment.snapshot(), called at MultiPeerFollower.java:4972.
- Mechanism: For H retained headers, snapshot allocates an H-element ArrayList and copies every header reference. The Snapshot constructor copies the list again with List.copyOf at line 370. Each adoption therefore incurs O(H) traversal and temporary reference storage even when adding one block. H normally reaches the network's k; catch-up retention permits up to 64*k. Header objects themselves are not cloned.
- Why this runs: MultiPeerFollower.java:4681-4684 immediately flushes an accepted header that reaches the peer's reported tip, producing block-by-block selection during live following. flush calls selectAndMaybeSwitch at line 4860, which snapshots the winning fragment before fetching/adopting its suffix. Production constructs that fragment with securityParamK and the committed-chain oracle at lines 4384-4390.
- Second read: Live-tip headers trigger flush at lines 4681–4684; flush calls selection at 4860, which snapshots the winning fragment at 4972 before executeReport. The loop copies all H retained header references, and Snapshot copies the list again at 370. Retention normally holds k headers and permits up to 64*k during catch-up. This is O(H) work and allocation even for a single-block adoption.

```java
public synchronized Snapshot snapshot() {
    List<BlockHeader> out = new ArrayList<>(entries.size());
    for (Entry e : entries) {
      out.add(e.header());
    }
    return new Snapshot(anchorParent.hash(), out); // the record defensively copies both
```

#### r6-03-2 Default block monitoring scans pending pool updates under the block-apply lock

- Round: 6
- Severity: medium
- Cost: lock stall
- Grows with: stake set
- Location: `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/LedgerStateTracker.java:1610-1618`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/BlockValidator.java`
- Hot path: ChainDbReorgExecutor.executeReport → MultiPeerBranchLedgerGate.captureForMonitor → BlockValidator.captureParentFork → LedgerStateTracker.poolsChangedAtBoundary.
- Mechanism: The synchronized method traverses all R pending pool retirements and F staged pool re-registrations and builds a fresh set while holding the same tracker monitor used by applyBlock and reward-account admission lookups. Its O(R+F) critical section repeats for forward monitoring captures, including blocks within an unchanged epoch. These tables accumulate updates across blocks; their size is not bounded by the incoming block.
- Why this runs: MONITOR is the default mode in MultiPeerBranchLedgerGate.java:130-138. ChainDbReorgExecutor.java:815-817 captures state synchronously before adoption. Forward captures call captureParentFork at MultiPeerBranchLedgerGate.java:686, and BlockValidator.java:1687-1690 requests the pending-pool set without checking whether the chunk crosses an epoch. StatefulValidationWiring.java:332 installs the live tracker as this source.
- Second read: Default MONITOR adoption synchronously reaches captureForMonitor → captureParentFork → poolsChangedAtBoundary at BlockValidator:1690, without requiring an epoch crossing. The pending retirement and re-registration maps accumulate pool updates across blocks; their getters also copy both maps. Thus each capture performs O(R+F) work under the tracker monitor shared with applyBlock and reward lookup. This tracks pending stake-pool state, not one block; actual contention duration is unmeasured.

```java
public synchronized java.util.Set<String> poolsChangedAtBoundary(long epoch) {
    java.util.Set<String> changed = new java.util.LinkedHashSet<>();
    for (Map.Entry<String, Long> retiring : ledgerState.pendingRetirements().entrySet()) {
      if (retiring.getValue() <= epoch) {
        changed.add(retiring.getKey());
      }
    }
    changed.addAll(ledgerState.futureStakePools().keySet());
    return changed;
```

### 04 Leios

#### r1-04-1 EB selection allocates across the skipped mempool tail

- Round: 1
- Severity: medium
- Cost: allocation per item
- Grows with: mempool
- Location: `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosProducerNotifier.java:498-505`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosProducerService.java`
- Hot path: Leader block construction: reserveOverflowAnnouncement → prepareOverflowTimed → forgeUnpublished → select.
- Mechanism: Every visited overflow transaction creates a Key and clones its transaction ID through Key.of. Rejected candidates remain in skippedTxIds. Once the declared execution-unit budget prevents further acceptance, selection can traverse and materialize the entire remaining mempool overflow: O(M) temporary keys, byte arrays and set entries for M candidates, even when the resulting EB is small. MAX_TXS_PER_EB bounds accepted entries, not visited or rejected entries.
- Why this runs: LeiosProducerService.reserveOverflowAnnouncement is the live forge source. Its prepareOverflowTimed passes mempool overflow to notifier.forgeUnpublished at lines 4696–4705 whenever preparation is absent or misses. The ahead-of-slot preparation also invokes the same select implementation through prepareUnreserved.
- Second read: Key.of clones each visited transaction ID (107–109). Over-budget candidates enter skippedTxIds and continue (518–522); only accepted-count saturation breaks the loop (527–530). ProducerWiring wires leadership to reserveOverflowAnnouncement (5184–5192), and the service passes overflow to forgeUnpublished (4696–4705), which reaches select. Overflow comes from the mempool snapshot; optional upstream count/byte caps default off, and reference-script limits need not reduce it. Thus skipped-tail allocations can grow with the mempool despite a small resulting EB.

```java
Set<Key> skippedTxIds = new HashSet<>();
    List<Mempool.Tx> snapshot = new ArrayList<>(Math.min(candidates.size(), MAX_TXS_PER_EB));
    for (Mempool.Tx tx : candidates) {
      Key id = Key.of(tx.transaction().txId());
      if (reserved.test(id) || dependsOnSkipped(tx, skippedTxIds)) {
        skippedTxIds.add(id);
        continue;
      }
```

#### r1-04-2 Every relay publication scans all peer subscriptions

- Round: 1
- Severity: medium
- Cost: asymptotic
- Grows with: peer table
- Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/demo/LeiosRelayStore.java:1028-1039`
- Caller: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/demo/LeiosEbFollower.java`
- Hot path: Peer vote intake and forged EB publication → relay notification append → dropLaggingSubscriptions.
- Mechanism: appendNode unconditionally traverses the complete subscription queue for every notification. With P live peer subscriptions, each publication incurs O(P) lag-maintenance work even when every peer is current. M publications therefore incur O(MP) maintenance. This traversal also occurs inside the store monitor for EB offers and votePublication monitor for vote batches.
- Why this runs: LeiosEbFollower forwards admitted peer votes to store.putVotes at 2206–2208 and creates a notification subscription per connection at 999. LeiosProducerService's forge commit calls mirrorForgedEbToDemo at 4803, which publishes through ds.putEb and ds.putTxs at 5991 and 6000. These paths append notifications; appendNode invokes the scan at 1019.
- Second read: appendNode unconditionally invokes this complete subscription scan (1016–1019), including when all subscribers are current. LeiosEbFollower opens a subscription per serving connection (999) and forwards admitted peer votes through putVotes (2206–2208). putVotes reaches append under votePublication (349–356). Forged-EB mirroring also reaches append through putEb and putTxs under the store monitor. Each appended notification therefore incurs O(P) maintenance for P subscriptions, independent of its block or vote-batch size.

```java
private void dropLaggingSubscriptions(long appended) {
    java.util.Iterator<java.lang.ref.WeakReference<Subscription>> it = subscriptions.iterator();
    while (it.hasNext()) {
      Subscription sub = it.next().get();
      if (sub == null || sub.finished()) {
        it.remove();
      } else if (appended - sub.consumedUpTo() > maxSubscriberLag) {
        sub.drop();
        it.remove();
      }
    }
  }
```

#### r2-04-1 Forward validation copies the entire retained transaction-reuse window

- Round: 2
- Severity: medium
- Cost: allocation per item
- Grows with: retained history
- Location: `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosEbReuseSet.java:216-227`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/MultiPeerBranchLedgerGate.java`
- Hot path: MultiPeerBranchLedgerGate forward validation -> BranchClosures.forward -> EbFoldingBlockSink.reuseAsOf -> copyAtOrBelow.
- Mechanism: Each forward chunk containing a held certified closure copies every eligible historical bucket and rebuilds activeCounts. This allocates HashSet and HashMap entries across R retained transaction references, costing O(R) time and allocation even for a one-block chunk. R covers the 4,320-slot reuse window. Hash bytes are shared. The copy also holds the reuse monitor needed by block-fold updates.
- Why this runs: MultiPeerBranchLedgerGate calls leios.forward from ordinary forward judging at lines 882 and 989; its default mode is MONITOR. BranchClosures.forward:307-308 requests this copy once per chunk containing a held closure. BranchClosures.of wires utxoFold::reuseAsOf, whose implementation holds synchronized(reuse) around the copy.
- Second read: Forward judging calls BranchClosures.forward at lines 882 and 989. Its first held certified closure requests reuseAsOf(anchor.slot()), wired to EbFoldingBlockSink, which holds synchronized(reuse) during this copy. Every eligible retained bucket is copied and every reference contributes to rebuilding activeCounts. Work and allocation therefore scale with retained references across the 4,320-slot window, even for a one-block chunk. MONITOR is the default mode.

```java
public LeiosEbReuseSet copyAtOrBelow(long slot) {
    LeiosEbReuseSet copy = new LeiosEbReuseSet();
    byCertRbSlot
        .headMap(slot, true)
        .forEach(
            (certRbSlot, bucket) -> {
              copy.byCertRbSlot.put(certRbSlot, new HashSet<>(bucket));
              for (Key key : bucket) {
                copy.activeCounts.merge(key, 1, Integer::sum);
              }
            });
    return copy;
```

#### r2-04-2 Evidence reconstruction holds the monitor needed by certificate block application

- Round: 2
- Severity: medium
- Cost: lock stall
- Grows with: retained history
- Location: `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosSeatEvidenceBook.java:159-170`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosProducerService.java`
- Hot path: Producer vote/quorum processing -> evidenceFor; concurrent certified-block application -> LeiosLedgerCertVerifier.check -> record.
- Mechanism: The synchronized evidenceFor method scans retained certificate history and rebuilds evidence from every eligible certificate. Each with call allocates four committee-sized arrays and scans the seats, yielding O(C*S) work and allocation for C eligible historical certificates and S seats while holding the book monitor. Block application needs the same monitor in record. An advancing immutable tip misses the cache; newly recorded nonimmutable certificates also invalidate it.
- Why this runs: ProductionStage:254-255 installs the evidence source, passing the current immutable tip at lines 587-592. LeiosProducerService.finalizeIfQuorum:1884-1888 queries it during vote processing. EbFoldingBlockSink:1023-1031 verifies certificates during block observation; LeiosLedgerCertVerifier:220-229 then calls synchronized record on the shared book.
- Second read: finalizeIfQuorum queries evidenceFor through the source installed by ProductionStage, using the current immutable tip. On cache misses, synchronized evidenceFor scans all retained entries and reconstructs evidence from eligible certificates. Each LeiosSeatEvidence.with allocates four arrays proportional to committee size and scans the seats. FoldSinkStage shares this book with LeiosLedgerCertVerifier, whose block-application path calls synchronized record. Reconstruction can therefore block certificate application. Advancing the immutable slot or recording a nonimmutable certificate invalidates the fast path.

```java
LeiosSeatEvidence evidence = LeiosSeatEvidence.none(committeeKeys, fingerprint);
    List<Entry> usable = new ArrayList<>();
    for (Entry e : entries.values()) {
      if (e.epoch() == epoch
          && e.certifyingSlot() <= immutableSlot
          && Arrays.equals(e.fingerprint(), fingerprint)) {
        usable.add(e);
      }
    }
    for (Entry e : usable) {
      evidence = evidence.with(e.signers());
    }
```

#### r2-04-3 Vote-accounting file writes block announcement intake

- Round: 2
- Severity: medium
- Cost: lock stall
- Grows with: retained history
- Location: `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosVoteLedger.java:948-953`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/LeiosAnnouncementBlockSink.java`
- Hot path: Vote pulse -> onSlot -> finalizeRow -> appendToFile, sharing a monitor with block application -> onRbAnnouncement -> onAnnouncement.
- Mechanism: onSlot holds lock while scanning pending rows and synchronously finalizing every expired row. Finalization performs filesystem metadata checks and Files.writeString before releasing the monitor. onAnnouncement takes the same lock synchronously before the announcement decorator delegates block application. Thus an expiration batch or slow filesystem stalls block processing; the pending-row caps bound batch size, not I/O wait.
- Why this runs: ProductionStage:329-336 creates and attaches this ledger whenever Leios production is enabled. Its constructor selects appendToFile as the normal row sink. LeiosProducerService.onVoteTick calls onSlot; onSlot:494-538 retains the monitor through finalizeRow. LeiosAnnouncementBlockSink.applyDecoded:82-84 observes announcements before delegate application, reaching LeiosProducerService.onRbAnnouncement and synchronized LeiosVoteLedger.onAnnouncement.
- Second read: ProductionStage attaches the file-backed ledger whenever the Leios producer exists. onVoteTick calls onSlot, which holds lock while scanning retained pending announcements and synchronously writing each eligible finalized row through finalizeRow and rowSink. applyDecoded observes announcements before delegating block application; this reaches onRbAnnouncement and onAnnouncement, which acquires the same lock. Batch work tracks retained pending rows, capped at 1,024 plus 256 unknown-RB rows; it does not scan the historical CSV. Synchronous filesystem waits under that lock can stall announcement intake.

```java
private void appendToFile(String row) {
    try {
      if (!Files.exists(csvPath) || Files.size(csvPath) == 0) {
        Files.writeString(csvPath, CSV_HEADER, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
      }
      Files.writeString(csvPath, row, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
```

#### r3-04-1 Unbounded observer queue retains complete forged EB closures

- Round: 3
- Severity: medium
- Cost: unbounded retention
- Grows with: retained history
- Location: `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosProducerService.java:378-384`
- Caller: `consensus/src/main/java/com/zw3rk/bean/consensus/ForgeLoop.java`
- Hot path: Successful announcing-block append → announcement publish callback → mirrorForgedEbToDemo → LeiosRelayStore.putTxs/depositTxs → demoObserverRunner.
- Mechanism: newSingleThreadExecutor uses an unbounded work queue. Each queued observation captures the stored list of complete transaction bodies. If persistence remains slower than own-EB production, queued closure bytes grow without a count or byte ceiling. demoObserverPending only logs backlog; eviction from the bounded relay store cannot release bodies still held by queued tasks.
- Why this runs: ProductionStage enables this store for a producer using the demo wire. LeiosProducerService:4803 mirrors each appended EB, and :5995-6000 submits its nonempty closure through demoObserverRunner. LeiosRelayStore:695-699 captures the bodies in the submitted lambda. LeiosBootWiring:161-168,200-214 installs the persistence observer.
- Second read: ForgeLoop:1804 commits the announcement after successful append. Its publication callback reaches mirrorForgedEbToDemo, which passes demoObserverRunner to putTxs. LeiosRelayStore:695-699 queues a lambda capturing the complete stored transaction-body list. The single-thread executor has an unbounded queue; pending counts only log backlog. With demo wire enabled and persistence slower than production, queued historical closures accumulate independently of relay-store eviction.

```java
private final java.util.concurrent.ExecutorService demoObserverExecutor =
      java.util.concurrent.Executors.newSingleThreadExecutor(
          Thread.ofPlatform()
              .name("leios-demo-mirror-observer")
              .daemon(true)
              .uncaughtExceptionHandler(com.zw3rk.bean.network.mux.NodeFatal.HANDLER)
              .factory());
```

#### r3-04-2 Every reservation update reallocates the retained transaction union

- Round: 3
- Severity: medium
- Cost: allocation per item
- Grows with: retained history
- Location: `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosProducerNotifier.java:942-953`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosProducerService.java`
- Hot path: ForgeLoop transactional announcement source → LeiosProducerService.reserveOverflowAnnouncement → reservePrepared/forgeUnpublished → reserve; the append callback also calls commit.
- Mechanism: Each publication creates HashSet nodes for every transaction ID across all retained EB reservations, then constructs another union representation with Set.copyOf. Reserve and commit both perform this work; expiry repeats it after each released reservation. Allocation is O(T) per publication for T retained transaction IDs, spanning up to 64 EBs rather than one block. Transaction bodies and keys themselves are not cloned here.
- Why this runs: ProducerWiring:5184-5192 installs the live transactional announcement source. LeiosProducerService:4663-4672 and :4696-4705 reach reservation creation; its append callback calls notifier.commit at :4206. Notifier reserve:927, commit:836, and release:938 all invoke this method.
- Second read: Live forge wiring invokes reserveOverflowAnnouncement. The service calls reservePrepared or forgeUnpublished, and its post-append callback calls commit. Reserve, commit, and each successful release rebuild the HashSet union and immutable snapshot across all retained reservations. Work scales with their total transaction IDs, including earlier EBs, subject to the 64-reservation cap; it is not confined to the current block.

```java
private void publishReservations() {
    Set<Key> all = new HashSet<>();
    long min = Long.MAX_VALUE;
    List<Reservation> snap = new ArrayList<>(reservations.size());
    for (Reservation reservation : reservations.values()) {
      snap.add(reservation);
      all.addAll(reservation.txIds());
      if (reservation.deadlineSlot() < min) {
        min = reservation.deadlineSlot();
      }
    }
    publishedReservations = new PublishedReservations(Set.copyOf(all), min, List.copyOf(snap));
```

#### r4-04-1 Missing certified closures synchronously sweep every configured peer

- Round: 4
- Severity: medium
- Cost: asymptotic
- Grows with: peer table
- Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/demo/LeiosClosureSources.java:224-232`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/FoldSinkStage.java`
- Hot path: Certified block application → EbFoldingBlockSink.obtainClosure → LeiosSharedClosureBudget.fetch → FoldSinkStage targetDial → LeiosClosureSources.sweep.
- Mechanism: With P configured closure sources, an all-miss sweep performs P sequential connection/handshake/fetch attempts while block application waits. Each source receives the full per-reply timeout; there is no aggregate sweep deadline. The shared budget limits rounds, not peers or time within a round. LeiosClosureSourceResolver includes all configured peer roots and extra sources without a count cap. Consequently, worst-case work is O(P) per missing certified closure, with cumulative network waits growing with P.
- Why this runs: FoldSinkStage.java:222-290 wires this sweep into the live certified-block fetcher. When the closure is absent locally and no active prefetch is joined, EbFoldingBlockSink.java:1490-1507 invokes that fetcher inline during application. LeiosSharedClosureBudget.java:147-153 calls the delegate synchronously. This path runs during normal following, not only startup or CLI execution.
- Second read: The loop synchronously visits every distinct configured source on an all-miss sweep, passing the unchanged per-reply timeout to each; it exits early only on a held outcome. FoldSinkStage:222-290 wires this sweep through the prefetch-aware wrapper and shared budget into the live fold sink. EbFoldingBlockSink:1105-1116 and 1486-1507 reach it inline during certified block application when the closure is missing and no active prefetch is joined. LeiosSharedClosureBudget:142-153 limits rounds but synchronously invokes the delegate without an aggregate sweep deadline. LeiosBootWiring:256-272 reaches LeiosEbFollower's connection, handshake, and fetch sequence. LeiosClosureSourceResolver:82-124 includes parsed peer roots and extras without a count cap. Thus an all-miss round performs O(P) sequential peer attempts, with potentially cumulative waits as P grows. This confirms static complexity, not measured latency.

```java
for (LeiosClosureSource source : sources) {
      long startNanos = System.nanoTime();
      ClosurePullTimers.Pull pull =
          ClosurePullTimers.begin(
              ClosurePullTimers.PATH_SWEEP, ClosurePullTimers.NO_RUNG, source, point);
      ClosureFetchOutcome outcome;
      try {
        outcome =
            ClosurePullTimers.within(pull, () -> fetcher.fetch(source, point, replyTimeoutNanos));
```

### 05 Ledger data plane

#### r1-05-3 Speculative certificate folds can make mempool revalidation quadratic

- Round: 1
- Severity: medium
- Cost: asymptotic
- Grows with: mempool
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/CertState.java:164-171`
- Caller: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java`
- Hot path: Adopted-block revalidation of held transactions combining governance proposals with state-changing certificates.
- Mechanism: The revalidation pass builds a live certificate projection covering the held set. Each speculative post-certificate fold creates a fresh Builder, copies its modified map, and constructs an immutable CertState that copies the remaining live maps. With M qualifying held transactions and C projected entries, this costs O(M*C) copying and allocation per pass, potentially O(M^2) as C grows with the mempool.
- Why this runs: Mempool.revalidateIncremental prepares the held-set pass at line 5934 and visits every transaction. incrementalDropReason calls LedgerValidator.requireParentStateRules at line 6117. For proposal-bearing transactions, requireGovernanceProposals calls certStateAfterCertificates at line 4421, which invokes CertState.applyCertificates. That method creates a fresh Builder at line 408; a delegation change copies the complete delegation map at line 815.
- Second read: The opened block-adoption caller MempoolPruneBlockSink reaches incremental revalidation. That pass projects certificate state for the held set, exposes it through an accumulator's live maps, and calls requireParentStateRules for each transaction. Proposal validation calls certStateAfterCertificates, then applyCertificates, creating a fresh Builder. A delegation write copies its whole map; build then snapshots the remaining live maps through this constructor. For M qualifying transactions and C projected entries, copying can cost O(M*C), becoming quadratic when C grows with the held set. Ordinary accumulator replay avoids this cost; the speculative proposal-plus-certificate fold does not.

```java
if (!live) {
      stakeDeposits = Map.copyOf(stakeDeposits);
      delegations = Map.copyOf(delegations);
      poolDeposits = Map.copyOf(poolDeposits);
      drepDeposits = Map.copyOf(drepDeposits);
      voteDelegations = Map.copyOf(voteDelegations);
      poolVrfKeyHashes = Map.copyOf(poolVrfKeyHashes);
      poolFutureVrfKeyHashes = Map.copyOf(poolFutureVrfKeyHashes);
```

#### r1-05-4 Every local admission recopies all held local-origin IDs

- Round: 1
- Severity: medium
- Cost: allocation per item
- Grows with: mempool
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:7630-7632`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/localclient/NodeToClientServer.java`
- Hot path: Local transaction admission: admit(raw, true) -> store -> refreshForgeSnapshot.
- Mechanism: Each newly accepted local transaction changes localOriginIds and its version. Publication then allocates a new immutable set and copies all L held local-origin IDs while holding the mempool monitor. This produces O(L) copying per local admission and quadratic cumulative copying during an accumulating all-local burst.
- Why this runs: The local-submission overload passes localOrigin=true. store adds the ID at line 9107, and VersionedIdSet increments its version on insertion. The admission finally block calls refreshForgeSnapshot at line 3719. This path also applies to stateless local transactions and relaxed validation mode.
- Second read: Local submission calls admitNodeWide(mempool, standaloneTx, true) at caller line 489. Each newly accepted local transaction reaches store, which changes both accepted content and the versioned local-origin set. Admission's finally block calls refreshForgeSnapshot while holding the monitor, so both guards permit Set.copyOf over all L held local-origin IDs. This costs O(L) per new local admission and quadratic cumulative copying for an accumulating all-local burst.

```java
if (cachedLocalOriginVersion != localOriginIds.version) {
      cachedLocalOriginIds = Set.copyOf(localOriginIds);
      cachedLocalOriginVersion = localOriginIds.version;
```

#### r2-05-2 LocalTxMonitor acquisition rebuilds the mempool overlay while blocking admission

- Round: 2
- Severity: medium
- Cost: lock stall
- Grows with: mempool
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:7505-7512`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/localclient/MempoolTxMonitor.java`
- Hot path: LocalTxMonitorServer Acquire -> MempoolTxMonitor.snapshotFrom -> Mempool.measures.
- Mechanism: measures is synchronized at line 7459. Its outer loop visits the complete held snapshot, resolves reference inputs, and replays each transaction into a fresh overlay. Thus a monitor acquisition holds the admission monitor for O(M) transaction work and overlay allocation. Admission and block-adoption pruning wait for this work, even when the client never requests GetMeasures.
- Why this runs: NodeToClientServer installs MempoolTxMonitor on the live N2C server. LocalTxMonitorServer handles Acquire by obtaining a snapshot; MempoolTxMonitor.snapshotFrom unconditionally calls mempool.measures at line 150. The overlay replay runs when full validation supplies a validator. This is serving-node protocol work, not a default-off diagnostic probe.
- Second read: LocalTxMonitorServer handles Acquire through snapshot(), and the live NodeToClientServer installs MempoolTxMonitor. snapshotFrom unconditionally calls measures over the captured held transactions. measures is synchronized and loops through the whole snapshot, building and replaying a fresh overlay when a validator exists. This holds the admission/pruning monitor even without a GetMeasures request.

```java
if (measureValidator != null) {
        for (TxLevelProjection.TxLevel level : tx.levels()) {
          refScriptBytes += measureValidator.referenceScriptsSize(level.conway());
        }
        for (TxLevelProjection.TxLevel level : tx.levels()) {
          applyDeltaTo(measureUtxo, level.conway());
        }
      }
```

#### r2-05-3 DRep deregistration copies its entire delegator population

- Round: 2
- Severity: medium
- Cost: allocation per item
- Grows with: stake set
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java:806-809`
- Caller: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java`
- Hot path: LedgerValidator.applyTransaction -> recordCertificateEffects -> recordDRepDelegationEffects -> clearDelegatorsOf -> LedgerState.delegatorsOf.
- Mechanism: One UnRegDRep certificate copies all D ledger delegators through Set.copyOf. LedgerValidator.clearDelegatorsOf then copies them into a LinkedHashSet and materializes entries in two pass-local maps. These allocations are O(D), where D can grow with the stake population independently of transaction size. The first copy also executes under the ledger tracker monitor.
- Why this runs: StatefulValidationWiring installs the live delegator index on mempool and block validators. Mempool validation calls applyTransaction at line 8597; accepted certificate effects dispatch UnRegDRep to clearDelegatorsOf. LedgerStateTracker.drepDelegatorsOf calls this accessor under synchronization. The cost applies when the deregistered DRep has a populated delegator set.
- Second read: Mempool admission calls applyTransaction, whose accepted certificate effects dispatch UnRegDRep to clearDelegatorsOf. StatefulValidationWiring connects its index to synchronized LedgerStateTracker.drepDelegatorsOf. The accessor copies the ledger's mutable delegator set; clearDelegatorsOf then adds it to a LinkedHashSet and records remaining members in two maps. A single certificate can therefore allocate and process entries proportional to its DRep's ledger delegator population.

```java
public Set<Credential> delegatorsOf(Credential drep) {
    Set<Credential> members = drepDelegators.get(drep);
    return members == null || members.isEmpty() ? Set.of() : Set.copyOf(members);
  }
```

#### r2-05-4 Pool-registration checks clone pending pool VRF hashes across the stake state

- Round: 2
- Severity: medium
- Cost: allocation per item
- Grows with: stake set
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java:2684-2689`
- Caller: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java`
- Hot path: LedgerValidator.applyTransaction -> requireW42PoolVrfOccurrence -> w42VrfOccurrences -> live poolVrfKeyHashOccurrences.
- Mechanism: Each qualifying pool-registration check scans active and pending pools. For every non-excluded registered pending pool, FutureStakePool.vrfKeyHash clones its hash array. With P active pools and F pending re-registrations, the lookup performs O(P + F) work and up to O(F) short-lived array allocations per certificate, under the ledger tracker monitor.
- Why this runs: StatefulValidationWiring installs LedgerStateTracker.poolVrfKeyHashSource on the mempool. With the W42 occurrence rule active and protocol major at least 11, each PoolRegister reaches occurrencesExcluding at LedgerValidator line 6187. The source delegates to the synchronized tracker lookup and this ledger scan. Pending re-registrations are live stake state, not bounded by the candidate transaction.
- Second read: With W42 active, protocol major at least 11 and the live source installed, pool-registration validation calls w42VrfOccurrences and occurrencesExcluding. StatefulValidationWiring connects this to the synchronized tracker lookup. LedgerState scans all active and pending pool entries; each non-excluded registered pending pool invokes FutureStakePool.vrfKeyHash(), which returns vrfKeyHash.clone(). The scan scales with ledger pool state; allocations depend on how many pending entries survive the exclusion checks.

```java
for (Map.Entry<String, FutureStakePool> e : futureStakePools.entrySet()) {
      if (excluded.contains(e.getKey()) || !registeredPools.containsKey(e.getKey())) {
        continue;
      }
      byte[] active = registeredPools.get(e.getKey());
      byte[] future = e.getValue().vrfKeyHash();
```

#### r3-05-1 Confirmed-transaction removal rebuilds the surviving mempool before revalidation rebuilds it again

- Round: 3
- Severity: medium
- Cost: asymptotic
- Grows with: mempool
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:6469-6473`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/NodeFollower.java`
- Hot path: Single-peer block follow → NodeFollower.pruneMempool → Mempool.remove → rebuildWorkingOverlay → Mempool.revalidate.
- Mechanism: Removing even one confirmed transaction in full-validation mode reconstructs the working overlay from every surviving mempool transaction. This adds O(M) work for M survivors, including replaying their inputs and outputs, while synchronized remove holds the admission monitor. The single-peer follower then calls revalidate, which replaces this freshly reconstructed overlay.
- Why this runs: NodeFollower.java:1654-1659 calls pruneMempool followed by revalidate for a followed block. Its pruneMempool method calls remove at line 1738. Mempool.java:6494-6525 holds the monitor and invokes rebuildWorkingOverlay whenever at least one held transaction was removed.
- Second read: The synchronized remove method calls rebuildWorkingOverlay when at least one held transaction was removed. In full-validation mode with a validation base, this replays every surviving transaction's inputs and outputs. NodeFollower's live block-adoption path calls pruneMempool, which invokes remove, then calls revalidate; its incremental branch creates another fresh overlay and scans the surviving mempool again. The replay cost tracks the entire surviving mempool, not merely the confirming block.

```java
this.working = new OverlayUtxoMap(validationBase);
    this.validator = newValidator(working, pparams);
    for (Tx tx : accepted.values()) {
      applyDeltaTo(working, tx);
    }
```

#### r3-05-2 Stake-snapshot queries reaggregate all three frozen stake populations

- Round: 3
- Severity: medium
- Cost: asymptotic
- Grows with: stake set
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/StakeSnapshot.java:78-87`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/localclient/SnapshotNodeQueryState.java`
- Hot path: N2C GetStakeSnapshots message → LocalStateQueryDispatcher → SnapshotNodeQueryState.stakeSnapshotsCbor → stakeByPool for mark, set, and go.
- Mechanism: Each request scans every credential in all three snapshots and rebuilds their pool aggregates, costing O(Smark + Sset + Sgo). The pool filter is applied afterward, so requesting one pool still performs the complete scans. These scans execute while holding the ledger tracker's block-apply monitor.
- Why this runs: LocalStateQueryDispatcher.java:775 dispatches the live query. SnapshotNodeQueryState.java:550 enters gate.read, then lines 607-609 call stakeByPool on all three snapshots before filtering. GovernanceBoot.java:2094-2095 binds that gate to the LedgerStateTracker monitor; LedgerReadGate.java:113-115 holds it during the projection.
- Second read: LocalStateQueryDispatcher dispatches GetStakeSnapshots to stakeSnapshotsCbor. With seeded snapshots, its gate.read projection unconditionally calls stakeByPool for mark, set, and go before applying the pool filter. Each call scans the complete snapshot stake map and rebuilds pool aggregates. GovernanceBoot binds the gate to the LedgerStateTracker monitor, and LedgerReadGate holds that monitor throughout the projection.

```java
public Map<String, Long> stakeByPool() {
    Map<BytesKey, long[]> byPoolBytes = new HashMap<>();
    for (Map.Entry<Credential, Long> entry : stake.entrySet()) {
      byte[] pool = delegations.get(entry.getKey());
      if (pool != null) {
        byPoolBytes.computeIfAbsent(BytesKey.of(pool), k -> new long[1])[0] += entry.getValue();
      }
    }
    Map<String, Long> byPool = HashMap.newHashMap(byPoolBytes.size());
    byPoolBytes.forEach((pool, total) -> byPool.put(pool.toHex(), total[0]));
```

#### r3-05-3 Live stake-distribution queries scan every delegator under the block-apply monitor

- Round: 3
- Severity: medium
- Cost: asymptotic
- Grows with: stake set
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java:4636-4647`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/localclient/SnapshotNodeQueryState.java`
- Hot path: N2C GetStakeDistribution2 message → SnapshotNodeQueryState.stakeDistributionCbor → LedgerStakeQueries.stakeDistribution → LedgerState.totalStakeFractionDistribution.
- Mechanism: Every request rebuilds pool totals by walking the complete live delegation map and reading each credential's incremental stake and reward balance. Work is O(S + P), where S is the number of delegating credentials and P the registered pool count, although the response contains pool-level aggregates. The computation holds the same monitor used by block application.
- Why this runs: LocalStateQueryDispatcher.java:618 dispatches query tag 37. SnapshotNodeQueryState.java:653 executes LedgerStakeQueries.stakeDistribution inside gate.read; LedgerStakeQueries.java:172 directly calls this method. The production gate uses the LedgerStateTracker monitor, whose applyBlock methods are synchronized.
- Second read: LocalStateQueryDispatcher routes tag 37 to stakeDistributionCbor, which invokes LedgerStakeQueries.stakeDistribution inside gate.read. With a bound ledger and seeded circulation, that helper directly calls totalStakeFractionDistribution. The method rebuilds registered-pool membership and scans every live delegation, reading stake and rewards for registered pools. This aggregation costs O(S + P) and holds the same tracker monitor used by synchronized applyBlock.

```java
for (Map.Entry<Credential, byte[]> e : delegations.entrySet()) {
      BytesKey pool = BytesKey.of(e.getValue());
      long[] acc = perPool.get(pool);
      if (acc == null) {
        if (!registered.contains(pool)) {
          continue; // delegated to an unregistered pool → not in the distribution
        }
        acc = new long[1];
        perPool.put(pool, acc);
      }
      acc[0] += stake.stakeOf(e.getKey()) + rewardBalances.getOrDefault(e.getKey(), 0L);
    }
```

#### r4-05-1 Single-pool count queries scan the entire delegation population

- Round: 4
- Severity: medium
- Cost: asymptotic
- Grows with: stake set
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java:2449-2459`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/localclient/W42LedgerQueries.java`
- Hot path: N2C GetStakePoolState (tag 40) → SnapshotNodeQueryState/ChainNodeQueryState.stakePoolStateCbor → LedgerReadGate.read → W42LedgerQueries.stakePoolRows → stakeDelegatorCountsByPool.
- Mechanism: With S live delegations, even a request for one pool's count traverses all S entries and constructs a BytesKey before applying the filter. Each request therefore costs O(S), independently of response size. The scan holds the LedgerStateTracker monitor also used by block apply.
- Why this runs: LocalStateQueryDispatcher:636 serves this request under W42. W42LedgerQueries:83-88 forwards the requested pool filter and invokes this method when includeDelegators is false. GovernanceBoot:2094-2095 binds the query gate to the live tracker; LedgerReadGate:113-114 holds its monitor during the projection.
- Second read: The loop scans all live delegations and constructs a BytesKey before filtering, so a single-pool count costs O(S). Opened W42LedgerQueries:83-88 confirms this call when includeDelegators is false. LocalStateQueryDispatcher:636 reaches it through SnapshotNodeQueryState:501-509 or ChainNodeQueryState:227-235. GovernanceBoot binds the live tracker as the LedgerReadGate monitor; read holds that monitor throughout the projection, and tracker block application is synchronized.

```java
for (Map.Entry<Credential, byte[]> entry : delegations.entrySet()) {
      byte[] pool = entry.getValue();
      if (pool == null || entry.getKey() == null) {
        continue;
      }
      BytesKey key = BytesKey.of(pool);
      if (wanted != null && !wanted.contains(key)) {
        continue;
      }
      counts.computeIfAbsent(key, k -> new int[1])[0]++;
    }
```

#### r4-05-2 Filtered pool-state requests copy every pending pool registration

- Round: 4
- Severity: medium
- Cost: allocation per item
- Grows with: stake set
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java:2611-2613`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/localclient/LedgerStakeQueries.java`
- Hot path: N2C GetCBOR/GetPoolState (tag 19) → SnapshotNodeQueryState.poolStateCbor → LedgerReadGate.read → LedgerStakeQueries.collectFutureStakePoolParams → futureStakePools.
- Mechanism: The getter copies the complete pending re-registration map before the caller selects requested pool IDs. A single-pool request allocates HashMap entries for all F pending registrations. The same request copies all R pending retirements through pendingRetirements(), producing O(F + R) traversal and temporary allocation under the block-apply monitor.
- Why this runs: LocalStateQueryDispatcher:774 dispatches tag 19 to poolStateCbor. SnapshotNodeQueryState:449-452 decodes the filter and enters the ledger gate. LedgerStakeQueries:145 copies the full future map before its selected-ID loop at 146; SnapshotNodeQueryState:485 similarly obtains the complete retirement map.
- Second read: The getter copies every pending registration entry. Opened LedgerStakeQueries:142-154 confirms the copy precedes selection by requested pool IDs. LocalStateQueryDispatcher:774 reaches SnapshotNodeQueryState:443-495, which also copies all pending retirements through LedgerState:2598-2600 before filtering. These maps accumulate pool state across transactions, yielding O(F + R) traversal and temporary map-entry allocation even for one pool. Both copies execute inside the live tracker monitor through LedgerReadGate.

```java
public java.util.Map<String, FutureStakePool> futureStakePools() {
    return new java.util.HashMap<>(futureStakePools);
  }
```

#### r5-05-2 Count-cap victim searches allocate IDs across the protected mempool prefix

- Round: 5
- Severity: medium
- Cost: allocation per item
- Grows with: mempool
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/CapacityPolicy.java:578-586`
- Caller: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java`
- Hot path: LocalTxSubmission → MempoolTxConsumer.admitNodeWide → Mempool.admit → relaxed count-cap eviction → CapacityPolicy.selectVictims.
- Mechanism: Victim selection formats a fresh hexadecimal string for every visited held transaction. A protected local prefix of N entries before an eligible victim therefore causes Θ(N) temporary strings and backing storage to admit one transaction. The relaxed caller also copies the entire accepted list. Both operations occur under the admission monitor.
- Why this runs: NodeToClientServer.java:472-489 reaches mempool.admit through MempoolTxConsumer.java:247-249. Mempool.java:3695-3711 holds the monitor around admitInternal; lines 3984-3993 supply the entire held pool to victim selection. This requires a configured transaction-count cap and legacy shedding; the alternative reject/incremental policies default off. The no-victim shortcut does not help when a non-local victim follows a large local prefix.
- Second read: LocalTxSubmission reaches mempool admission through MempoolTxConsumer.admitNodeWide. Under the admission monitor, relaxed legacy count-cap shedding copies accepted.values() and calls selectVictims at Mempool.java:3992-3993. The loop formats every visited ID before checking local origin. A protected prefix of N held transactions therefore causes O(N) temporary hexadecimal allocations; a later eligible victim prevents the no-victim shortcut.

```java
for (Mempool.Tx candidate : candidates) {
        if (victims.size() >= needed) {
          break;
        }
        String idHex = HEX.formatHex(candidate.transaction().txId());
        if (!pool.localOrigin(idHex)) {
          victims.add(idHex);
        }
      }
```

#### r5-05-3 All-account deposit queries allocate an intermediate copy of the stake set

- Round: 5
- Severity: medium
- Cost: allocation per item
- Grows with: stake set
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java:2520-2522`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/localclient/SnapshotNodeQueryState.java`
- Hot path: N2C GetStakeDelegDeposits with an empty credential set → SnapshotNodeQueryState.stakeDelegDepositsCbor → LedgerReadGate.read → registeredStakeCredentials.
- Mechanism: Each request allocates a HashSet table and an entry for every registered stake credential before the caller builds the complete deposit map. This adds Θ(S) intermediate allocation and traversal for S registered credentials under the same tracker monitor used by block application.
- Why this runs: LocalStateQueryDispatcher.java:610 dispatches query tag 22. SnapshotNodeQueryState.java:376 runs the projection through ledgerGate.read, and lines 409-413 request the full credential copy before constructing the deposit map. GovernanceBoot.java:2086-2095 binds the gate to the live LedgerStateTracker; LedgerReadGate.java:113-115 holds its monitor, also used by synchronized applyBlock.
- Second read: LocalStateQueryDispatcher dispatches tag 22 to stakeDelegDepositsCbor. SnapshotNodeQueryState.java:376 runs the projection through LedgerReadGate; line 409 requests this full copy for an empty credential set before building the deposit map. GovernanceBoot binds the gate to the live tracker monitor, also held by synchronized applyBlock. Each such served query therefore adds O(S) intermediate allocation and traversal over all registered stake credentials.

```java
public Set<Credential> registeredStakeCredentials() {
    return new HashSet<>(registeredStake);
  }
```

#### r6-05-1 Dependent eviction allocates the full reader set before enforcing its limit

- Round: 6
- Severity: medium
- Cost: allocation per item
- Grows with: mempool
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:4701-4709`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/relay/MempoolTxConsumer.java`
- Hot path: Mempool.admit → admitInternal → admitAtCapShedOldest → selectShedRoots → collectDependentClosure, under the admission monitor.
- Mechanism: A held output can be referenced by N other mempool transactions. Expanding its reader set inserts all N IDs into a LinkedHashSet and ArrayDeque. MAX_EVICTIONS (4096) is checked before expansion and only checked again on the next dequeued transaction. Thus an oversized closure incurs O(N) work and temporary storage before rejection, potentially on every at-cap admission. The root-probe budget does not bound this expansion.
- Why this runs: The production admission path selects this branch when cardano.bean.mempool.atCapShedOldest is enabled and the count cap is reached while bytes still fit. The policy defaults off. MempoolTxConsumer.admitNodeWide calls admit; relayed traffic can reach the full-pool branch with ingest.shedThrough enabled. indexHeld indexes reference inputs as well as spends, permitting mempool-wide reader fanout.
- Second read: admitNodeWide calls admit, which reaches collectDependentClosure under the admission monitor through enabled at-cap incremental shedding. MAX_EVICTIONS is checked before reader expansion, with no check inside it. Reference inputs are indexed, so one output's readers can span the mempool, causing O(N) traversal and temporary storage before the next limit check. The policy defaults off; shedThrough permits relayed admission past the ingest cap.

```java
Set<String> readers = watchedInputRefs.get(new Transaction.Input(memberId, i));
          if (readers == null) {
            continue;
          }
          for (String reader : readers) {
            if (into.add(reader)) {
              frontier.add(reader);
            }
          }
```

#### r6-05-2 Incremental shedding repeatedly scans the protected mempool prefix

- Round: 6
- Severity: medium
- Cost: asymptotic
- Grows with: mempool
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:4635-4646`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/relay/MempoolTxConsumer.java`
- Hot path: Mempool.admit → admitInternal → admitAtCapShedOldest/admitAtCapShedRelaxed → selectShedRoots.
- Mechanism: Each at-cap admission starts a fresh iterator at the oldest held transaction. Protected local transactions and, in full mode, transactions touching account/certificate/governance state are skipped without leaving the prefix. With P such entries before an eligible victim, successive admissions each pay O(P), potentially O(mempool), while holding the admission monitor. The anySheddable precheck succeeds when an eligible-origin transaction exists anywhere in the pool.
- Why this runs: Occurs with atCapShedOldest enabled and shedRootProbeBudget left at its default zero. CapacityPolicy dispatches both full and relaxed admission to incremental shedding. The policy is optional production behavior, not diagnostic instrumentation; a positive probe budget limits this cost.
- Second read: Admission reaches selectShedRoots through both full and relaxed incremental shedding under the monitor. Each call creates a fresh accepted.entrySet iterator, repeatedly traversing any protected prefix that remains held. This prefix can approach the whole mempool. The optional shedding policy defaults off; its root probe budget defaults to zero, which leaves this traversal unbounded by a probe limit.

```java
Map.Entry<String, Tx> entry = arrival.next();
          probes++;
          String idHex = entry.getKey();
          if (removal.contains(idHex)) {
            continue; // already swept in as a dependent of an earlier root
          }
          if (withDependentClosure && touchesPassState(entry.getValue())) {
            continue; // never a shed root: its removal could flip verdicts the indices cannot see
          }
          if (localOriginIds.contains(idHex)) {
            if (localRootBudget <= 0) {
              continue; // protected local (I1 reserve floor; or the reserve is disarmed)
```

#### r6-05-3 Local-reserve eviction materializes every local candidate before choosing one victim

- Round: 6
- Severity: medium
- Cost: allocation per item
- Grows with: mempool
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/CapacityPolicy.java:516-523`
- Caller: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java`
- Hot path: Mempool.admit → admitInternal/admitWithEviction → selectVictims → CapacityPolicy.ShedOrder.selectVictims.
- Mechanism: When non-local victims are insufficient and the local reserve is enabled, selection scans all N candidates, allocates a hexadecimal ID string for each, and retains every local ID in two temporary tier lists. It only applies the requested victim count afterward. Consequently, choosing one local victim still incurs O(N) traversal and allocation under the admission monitor.
- Why this runs: The relaxed count-cap branch supplies all accepted transactions at Mempool.java:3992–3993; full-validation eviction supplies the byte-surviving mempool at 4176. This phase runs when localShedReserve is positive and legacy victim selection reaches the local tier. The reserve defaults to zero.
- Second read: Mempool admission passes all accepted transactions at lines 3992–3993 or the byte-surviving pool at line 4176 through selectVictims to this policy. With a positive local reserve and insufficient non-local victims, the loop formats every candidate ID and retains every local ID before applying the victim count. Thus even one requested local victim incurs O(N) traversal and allocation under the admission monitor. The reserve defaults to zero.

```java
List<String> diffusedLocal = new ArrayList<>();
      List<String> undiffusedLocal = new ArrayList<>();
      for (Mempool.Tx candidate : candidates) {
        String idHex = HEX.formatHex(candidate.transaction().txId());
        if (pool.localOrigin(idHex)) {
          (pool.diffused(idHex) ? diffusedLocal : undiffusedLocal).add(idHex);
        }
      }
```

### 06 Ledger governance and other eras

#### r1-06-2 Every accounting transaction revalidates all frozen DRep expiries

- Round: 1
- Severity: medium
- Cost: asymptotic
- Grows with: stake set
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerAccountingGovernanceState.java:1517-1520`
- Caller: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerAccountingProvider.java`
- Hot path: LedgerAccountingProvider.apply → per-transaction governance apply → constructor → validate.
- Mechanism: validateEpochs traverses every map entry. With supplemental governance available, each valid Conway transaction rechecks the frozen registered-DRep population and all pending proposal expiries, even when the transaction has no governance effects. For D frozen DReps and P pending proposals, this introduces Θ(D+P) validation work per transaction. The same construction also copies the proposal-expiry map.
- Why this runs: The accounting provider's ordered-block apply loop invokes governanceState.apply for every valid Conway transaction at lines 838–875. That method constructs a new state at lines 704–716 without an empty-effects shortcut. The constructor calls validate at line 240; validateEpochs at lines 1591–1598 iterates the maps. freeze captures the complete DRep expiry map at line 1219. Impact is established for accounting-provider block application; serving-node wiring is outside the reviewed evidence.
- Second read: The ordered-block loop calls governanceState.apply for each valid Conway transaction at 838–875. With supplemental state available, apply copies proposalExpiry and constructs a new state at 699–716 without an empty-effects shortcut. Construction calls validate at 240; validateEpochs iterates every entry at 1591–1598. freeze captures the full DRep expiry map at 1219. Thus each transaction rechecks Θ(D+P) frozen DRep and pending-proposal entries. This confirms the accounting-provider block-application scope.

```java
validateMembers(committeeMembers);
    validateMembers(pulser.committee());
    validateEpochs(pulser.drepExpiry(), "pulser DRep expiry");
    validateEpochs(proposalExpiry, "proposal expiry");
```

#### r1-06-3 Every accounting block copies lifetime pool counters into undo and output

- Round: 1
- Severity: medium
- Cost: allocation per item
- Grows with: retained history
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerAccountingProvider.java:1374-1380`
- Caller: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerAccountingProvider.java`
- Hot path: LedgerAccountingProvider.apply → snapshotLocal, followed by state → StateView.
- Mechanism: The mutable lifetime maps accumulate counters for historical pools. Every new block copies both complete maps into LocalUndo, including blocks where those counters have not changed. Successful application copies them again into StateView. For H historical pool entries, this creates Θ(H) copying and allocation per block; retaining K rollback snapshots stores Θ(KH) counter entries.
- Why this runs: The ordered-block accounting API calls snapshotLocal unconditionally at line 643. Epoch transitions accumulate lifetime counters at lines 680–684. Successful apply returns state() at line 924, whose StateView constructor copies the lifetime maps again at lines 2695–2696. This finding is confined to accounting-provider block application.
- Second read: The same file's ordered-block apply method calls snapshotLocal at 643 for each newly applied block. Both lifetime maps are mutable HashMaps, accumulated across epochs at 680–684, so the quoted operations copy all historical pool entries. Successful application calls state at 924; state passes those maps to StateView, which copies them again at 2695–2696. Cost is Θ(H) copying per block, with up to Θ(KH) entries in K retained undo snapshots. Journal eviction bounds K at 916–918.

```java
return new LocalUndo(
        appliedFrontier,
        era,
        frontier,
        txThisEpoch,
        Map.copyOf(lifetimeBlocks),
        Map.copyOf(lifetimePoolRewards),
```

#### r2-06-1 Forge recheck allocates an ID index for the entire held mempool

- Round: 2
- Severity: medium
- Cost: allocation per item
- Grows with: mempool
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ForgeRetention.java:131-137`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java`
- Hot path: Production forge body construction: ProducerWiring body builder -> packForForgeRecheckedReporting -> Mempool.retainForgeable -> ForgeRetention.retainForgeable.
- Mechanism: Every recheck formats fresh hexadecimal strings and builds a new HashSet for all held transactions and their levels. Allocation scales with the whole mempool, even when the packed block contains only a small subset. The temporary index is rebuilt on subsequent body computations.
- Why this runs: ProducerWiring obtains heldSnapshot from mempool.forgeSnapshot() at line 2506, passes it separately from bodyCandidates at lines 2822-2830, and calls retainForgeable with packed.selected() at lines 886-887. Mempool delegates directly to this implementation.
- Second read: The live body builder obtains the full held snapshot at line 2506 and passes it separately from bodyCandidates at lines 2822-2830. The recheck passes that snapshot and packed.selected() to Mempool.retainForgeable at line 887; Mempool delegates directly to ForgeRetention. Each invocation reaching this loop allocates a new set and hexadecimal strings for all held transactions and their levels, independently of the packed block size.

```java
Set<String> mempoolIds = new java.util.HashSet<>();
    for (Tx tx : heldSnapshot) {
      mempoolIds.add(HEX.formatHex(tx.transaction().txId()));
      for (TxLevelProjection.TxLevel level : tx.levels()) {
        mempoolIds.add(HEX.formatHex(level.txId()));
      }
    }
```

#### r2-06-2 DRep unregistration rebuilds affected proposals' entire voter tables

- Round: 2
- Severity: medium
- Cost: allocation per item
- Grows with: retained history
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/GovState.java:465-474`
- Caller: `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/GovernanceTracker.java`
- Hot path: Live block governance fold: GovernanceTracker.applyBlock -> foldChecked -> foldPending -> foldGovernance -> dropDRepVotes -> GovState.withoutDRepVotes.
- Mechanism: Removing one DRep's vote materializes every accumulated vote on each affected proposal, then VoteTable.flat copies all surviving entries into another LinkedHashMap. Allocation is proportional to the accumulated voter tables, including unrelated voters. Successive unregistering transactions repeat these copies; their size is not bounded by the current transaction or block.
- Why this runs: FoldSinkStage installs GovernanceTracker as the governance block sink, and FollowSinkStage includes it in the live follow sink. GovernanceTracker.foldGovernance calls dropDRepVotes for each unregistering transaction at lines 1267-1275; dropDRepVotes invokes this method at line 1288.
- Second read: For each affected proposal, toMap materializes its accumulated voter table, and VoteTable.flat copies all surviving entries into another LinkedHashMap. These votes persist across blocks until proposal removal. GovernanceTracker.applyBlock reaches foldGovernance through foldChecked and foldPending; each unregistering transaction triggers dropDRepVotes and withoutDRepVotes. FoldSinkStage and FollowSinkStage wire this tracker into live block application. The copied collection therefore grows with retained governance votes, beyond the current transaction or block.

```java
Map<Voter, Vote> left = table.toMap();
      voters.forEach(left::remove);
      if (newVotes == null) {
        newVotes = new LinkedHashMap<>(votes);
      }
      if (left.isEmpty()) {
        newVotes.remove(entry.getKey());
      } else {
        newVotes.put(entry.getKey(), VoteTable.flat(left));
      }
```

#### r3-06-1 Each proposal-bearing batch copies all retained proposals

- Round: 3
- Severity: medium
- Cost: allocation per item
- Grows with: retained history
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/GovState.java:248-253`
- Caller: `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/GovernanceTracker.java`
- Hot path: Block sync → GovernanceTracker.foldPending → foldGovernance → GovState.applyAll; transaction validation also reaches applyTx through BlockHierarchyJudge.record.
- Mechanism: The first new proposal in each batch clones the entire cross-block proposal map, allocating a new entry for every retained proposal. With P retained proposals this costs O(P) work and allocation even when the batch adds one proposal. P successive one-proposal batches before removal incur O(P²) cumulative copying. Metadata receives another full-map copy at lines 259-261.
- Why this runs: NodeBootstrap.java:301-308 installs the governance block sink. GovernanceTracker.java:950 folds each block's collected governance, and lines 1267-1275 call applyAll. BlockHierarchyJudge.java:568-575 also invokes applyTx for accepted transactions with governance effects; GovState.java:190-191 delegates that to applyAll.
- Second read: The first proposal in each applyAll invocation shallow-copies every retained proposal entry, costing O(P) work and allocation across proposals accumulated in earlier blocks. Metadata is also copied when supplied. GovernanceTracker's block fold calls foldPending at line 950, which reaches foldGovernance and applyAll at lines 1271–1275. NodeBootstrap installs this governance sink in the live follow path. Successive one-proposal batches without removals therefore incur quadratic cumulative copying.

```java
for (int i = 0; i < gov.proposals().size(); i++) {
        GovActionId id = new GovActionId(t.txId(), i);
        if (newTabled == null) {
          newTabled = new LinkedHashMap<>(tabled);
        }
        newTabled.put(id, gov.proposals().get(i));
```

#### r5-06-1 One DRep unregistration walks its entire retained delegator set

- Round: 5
- Severity: medium
- Cost: asymptotic
- Grows with: stake set
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/VoteDelegationState.java:245-253`
- Caller: `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/GovernanceTracker.java`
- Hot path: Live block follow → GovernanceTracker.applyBlock → foldChecked → foldPending → VoteDelegationState.applyAll → Fold.apply.
- Mechanism: One unregistration certificate visits all D retained delegators and performs a forward-map removal for each. These accounts accumulate across blocks; D can equal the entire delegated stake-account population. A fixed-size transaction can therefore trigger Θ(D) account visits during block application, independently of its own size.
- Why this runs: FoldSinkStage:318 installs the governance tracker, and FollowSinkStage:147-156 includes it in the live follow sink. GovernanceTracker:950 folds each block's governance; its normal path at 1146 calls applyAll. VoteDelegationState:216-218 dispatches certificates into this loop whenever a DRep unregisters.
- Second read: The loop visits every retained member of the unregistered DRep and attempts one forward-map removal per member. applyAll seeds Fold from the existing drepDelegs index, and applyVote adds members across blocks, so these Θ(D) visits depend on accumulated stake credentials rather than transaction size. GovernanceTracker.applyBlock reaches fold → foldChecked → foldPending → delegationState.applyAll at line 1146. Opened FoldSinkStage and FollowSinkStage confirm the tracker is wired into live block following; NodeBootstrap includes it in the composed follow sink. This cost occurs when a block unregisters a DRep with retained delegators.

```java
case CertificateStep.UnregisterDRep unreg -> {
          registered = registered.without(unreg.drep());
          PersistentSet<Credential> members = reverse.get(unreg.drep());
          if (members != null) {
            reverse = reverse.without(unreg.drep());
            for (Credential staker : members) {
              forward = forward.without(staker);
            }
          }
```

#### r6-06-1 Every vote-bearing batch copies the index of all retained voted proposals

- Round: 6
- Severity: medium
- Cost: allocation per item
- Grows with: retained history
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/GovState.java:300-304`
- Caller: `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/GovernanceTracker.java`
- Hot path: Block application: PreFoldGovernanceSink.applyBlock/applyDecoded → GovernanceTracker.foldPending → foldGovernance → GovState.applyAll.
- Mechanism: For P retained proposals with votes, updating even one known proposal copies the entire action-to-vote-table index, allocating P LinkedHashMap entries and doing O(P) work per vote-bearing batch. P accumulates across preceding blocks; it is not the current block's proposal count. Individual voter tables remain shared.
- Why this runs: NodeBootstrap.java:301-308 installs the governance sink in the block pipeline. PreFoldGovernanceSink.java:63-81 forwards block applications to the tracker. GovernanceTracker.java:1144-1145 invokes foldGovernance with timers disabled, and 1267-1275 calls GovState.applyAll on the block's governance batch.
- Second read: The first vote update for a known action in applyAll shallow-copies the entire retained votes index, doing O(P) work and allocating entries for P retained action tables. Those tables persist across blocks; their contents remain structurally shared. Opened NodeBootstrap and PreFoldGovernanceSink confirm installation and forwarding on block application. GovernanceTracker reaches applyAll through applyBlock → fold → foldChecked → foldPending → foldGovernance (line 1275). P excludes proposals removed by enactment/expiry cleanup; batches containing only unknown-action votes skip the copy.

```java
if (newVotes == null) {
          newVotes = new LinkedHashMap<>(votes);
        }
        VoteTable existing = newVotes.get(id);
        newVotes.put(id, (existing == null ? VoteTable.empty() : existing).with(e.getValue()));
```

### 07 Mux, chain-sync, and block-fetch

#### r3-07-1 Shared relay IPs multiply block-fetch grant work under the global egress lock

- Round: 3
- Severity: medium
- Cost: lock stall
- Grows with: stake set
- Location: `network-mux/src/main/java/com/zw3rk/bean/network/mux/EgressCredit.java:272-283`
- Caller: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/blockfetch/BlockFetchServer.java`
- Hot path: BlockFetchServer.serveRange → MuxChannel.send → Mux.writeChunksYielding → EgressBudget.acquireScheduled → EgressCredit.Rule.charge.
- Mechanism: For a peer charged through pool buckets, each SDU grant traverses all K selected pools associated with its IP, including exhausted buckets. This O(K) work holds both the credit monitor and the node-wide EgressBudget lock, delaying other peers' block-fetch grants. indexOf retains every distinct matching pool without a per-IP fan-out cap. K can grow with the selected stake-pool roster; an ordinary single-pool address remains constant-cost. No runtime stall duration was measured.
- Why this runs: RelayServer attaches the egress policy at line 1513 and starts BlockFetchServer at 1641-1651. With scheduled egress enabled, each response chunk obtains a grant at Mux.java:1600-1611. EgressBudget holds its global lock through both immediate and queued charge calls. BlockFetch is not exempt from credit charging. The production caller EgressWiring builds the address index from selected ledger pools at 212-229.
- Second read: BlockFetchServer.serveRange sends blocks at line 366. MuxChannel.send reaches Mux.writeChunksYielding, which requests a scheduled grant per SDU. EgressBudget holds its shared lock through both immediate and queued Rule.charge calls. The quoted loop visits all K pools indexed for the peer IP, including exhausted buckets; caching does not eliminate this traversal. EgressCredit.indexOf retains every distinct matching pool without a per-IP cap. FullNodeMain supplies ledger pools to EgressWiring, which indexes the selected big-ledger pools. Thus per-grant work is O(K), potentially growing with the stake-pool roster independently of block size. This applies when scheduled egress is enabled and the rule uses pool buckets; runtime stall duration was not measured.

```java
synchronized (EgressCredit.this) {
        long f = fresh.getAsLong();
        long max = freshMax.getAsLong();
        int[] ps = pools();
        if (asPartner || ps.length == 0) {
          if (ownAt(now, f)) {
            own = EgressCredit.charge(max, f, bytes, own);
          }
        } else {
          for (int i : ps) {
            if (i < cachedCharged.length) {
              cachedCharged[i] = EgressCredit.charge(max, f, bytes, cachedCharged[i]);
```

### 08 Tx-submission and peer selection

#### r1-08-2 Local monitor acquisitions rebuild an index over the entire mempool

- Round: 1
- Severity: medium
- Cost: asymptotic
- Grows with: mempool
- Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/localtxmonitor/LocalTxMonitorServer.java:152-158`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/localclient/NodeToClientServer.java`
- Hot path: Node-side LocalTxMonitor serving of Acquire and completed AwaitAcquire requests.
- Mechanism: For M mempool transactions, every acquisition performs M normalization calls and hash insertions and allocates O(M) index storage. Each client rebuilds its own index, including clients that only request GetSizes or GetMeasures. Acquire/Release cycles repeat the full scan even when the mempool is unchanged.
- Why this runs: LocalTxMonitorServer.run enters serve, which receives client messages and unconditionally calls indexTxIds in the Acquire branch at lines 74–82. LocalTxMonitorClient.acquire and getSizes expose the ordinary acquisition-and-count-query path.
- Second read: NodeToClientServer starts this server with MempoolTxMonitor for accepted client connections. Every successful Acquire or completed AwaitAcquire calls indexTxIds before replying, normalizing and inserting every snapshot transaction ID. This costs O(M) work and index storage, including for clients requesting only sizes or measures. Release discards the index, so subsequent acquisitions rebuild it.

```java
private static Set<ByteBuffer> indexTxIds(
      LocalTxMonitorHandler.Snapshot snapshot, LocalTxMonitorHandler handler) {
    Set<ByteBuffer> index = new HashSet<>(Math.max(16, snapshot.txIds().size() * 2));
    for (byte[] txId : snapshot.txIds()) {
      index.add(handler.normalizeTxId(txId));
    }
    return index;
```

#### r2-08-1 Failure metrics retain departed peers without an eviction bound

- Round: 2
- Severity: medium
- Cost: unbounded retention
- Grows with: peer table
- Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/peerselection/MutablePeerMetrics.java:81-88`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java`
- Hot path: PeerSelectionLoop.tick → reapDeadConnections → recordFailure; MultiPeerFollower also records health evictions and fetch failures.
- Mechanism: The failures map has no capacity limit or expiry. Dead peers removed from known and later evicted from the bounded cool-off tables remain here unless individually cleared. Memory therefore grows with distinct historical failed peers, independently of the live peer target.
- Why this runs: PeerSelectionLoop.java:489 records dropped connections before removing non-local peers at 498-499; cool-off eviction at 514-517 leaves failure metrics untouched. MultiPeerFollower.java:1632 owns a lifetime metrics instance and records failures at 2206 and 5079 while its dynamic follow loop rotates peers.
- Second read: The follower owns a lifetime metrics instance and records failures during ongoing health eviction and failed block fetching. Its peer teardown removes other bookkeeping but never clears these failures. PeerSelectionLoop also records dropped peers before forgetting them, without clearing failures when cool-off entries are evicted. The failure map has neither expiry nor a capacity bound, retaining O(distinct failed peer addresses) entries across churn.

```java
private final Map<PeerAddress, Integer> failures = new ConcurrentHashMap<>();
  private final Set<PeerAddress> tepid = ConcurrentHashMap.newKeySet();
  private final Map<PeerAddress, Long> lastServedNanos = new ConcurrentHashMap<>();
  private final Map<PeerAddress, Long> lastFetchedNanos = new ConcurrentHashMap<>();

  public void recordFailure(PeerAddress peer) {
    failures.merge(peer, 1, Integer::sum);
  }
```

#### r2-08-2 RTT readings accumulate across outbound peer churn

- Round: 2
- Severity: medium
- Cost: unbounded retention
- Grows with: peer table
- Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/keepalive/RttTracker.java:95-104`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/OutboundPeerSessions.java`
- Hot path: OutboundPeerSessions initial and periodic KeepAlive probes → KeepAliveRtt.probeAndRecord → RttTracker.record.
- Mechanism: Every newly probed address adds a reading to a shared ConcurrentHashMap without capacity eviction or expiry. The explicit forget method is unused by the production connection lifecycle, so the tracker retains O(distinct historical peers) entries after connections close.
- Why this runs: MultiPeerFollower.tcpFactory shares the tracker across connections. OutboundPeerSessions.java:199 and 213 record successful initial and periodic probes unconditionally. Its Connection.close at 106-112 unregisters the consumer and closes the mux without removing the RTT reading.
- Second read: Outbound sync connections invoke probeAndRecord initially and periodically; that helper calls tracker.record. MultiPeerFollower's factory shares the tracker across connections. Connection closure and probe-failure cleanup close the mux without forgetting readings, and no production RTT forget call was found. The map has no automatic eviction, retaining O(distinct successfully probed peer addresses) entries across churn.

```java
public void record(String peer, Duration rtt) {
    long sampleNanos = rtt.toNanos();
    readings.compute(
        peer,
        (k, prev) ->
            prev == null
                ? new Reading(sampleNanos, sampleNanos)
                : new Reading(
                    sampleNanos, alpha * sampleNanos + (1.0 - alpha) * prev.smoothedNanos()));
  }
```

#### r5-08-1 V2 retention sweeps hold the shared lock required before mempool admission

- Round: 5
- Severity: medium
- Cost: lock stall
- Grows with: retained history
- Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxInboundV2Registry.java:779-788`
- Caller: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2InboundV2.java`
- Hot path: V2 peer ReplyTxIds -> TxSubmission2InboundV2.collect -> registry.advertise -> sweep; concurrent submitReady calls require the same registry lock before consumer.admit.
- Mechanism: advertise holds the process-wide registry lock while each due sweep traverses the entire retained transaction-ID map. Other V2 peers must acquire that lock through orphaned and markSubmitting before entering mempool admission. The critical-section work therefore grows with transaction IDs retained across all peers, rather than the current request. Defaults retain IDs for two seconds and permit a sweep every 500 ms; expiry bounds retention duration but does not bound the work of an individual sweep.
- Why this runs: BootConfigStage:378-379 installs the configured logic through TxSubmissionLogicSelection:237-240. TxInboundLogic creates one shared V2 registry. N2nResponders:321-337 starts live transaction responders, and TxSubmission2Server:546-549 selects the V2 loop. Its collect method calls advertise for received ID replies at TxSubmission2InboundV2:373-380. This applies when V2 is configured; V1 remains the default.
- Second read: With V2 configured, live TxSubmission2Server responders enter this inbound loop. collect calls registry.advertise at line 380; advertise holds the shared registry lock while calling sweep at lines 430–433. Each due sweep traverses the entire retained map across peers and requests. submitReady calls orphaned and markSubmitting, which acquire that same lock, before consumer.admit at line 223. Thus a concurrent sweep can delay entry into admission, although admission itself runs outside the lock. Default retention is two seconds and sweep cadence is 500 ms; neither caps retained-map cardinality. This confirms the structural contention mechanism, not a measured stall duration.

```java
// a quarter of the retention lifetime, between 100 ms and 1 s (Registry.hs:331-340)
    long interval =
        Math.min(1_000_000_000L, Math.max(100_000_000L, policy.bufferedTxsMinLifetimeNanos() / 4));
    nextSweepNanos = now + interval;
    Iterator<Map.Entry<Key, Long>> it = retained.entrySet().iterator();
    while (it.hasNext()) {
      if (now - it.next().getValue() > 0) {
        it.remove();
      }
    }
```

### 09 Node pipeline

#### r1-09-3 Forge dependency filtering repeatedly scans whole-mempool candidates

- Round: 1
- Severity: medium
- Cost: asymptotic
- Grows with: mempool
- Location: `node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java:1062-1073`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/forge/ForgeService.java`
- Hot path: Production block-body construction before block packing.
- Mechanism: When a pre-pack filter withholds a transaction, withholdDescendantsOfWithheld builds identifiers from all M held transactions and subtracts all candidates. It then allocates dependency-key lists for every candidate and scans them to a fixed point. This establishes O(M) work and temporary storage even for one withheld transaction. A dependency chain ordered child-before-parent can require O(M²) candidate-position visits because each pass discovers only one more descendant.
- Why this runs: productionForgeBody constructs forgeBodyBuilder at 2224-2234; its live supplier calls builder.build at 2308-2318 when prebuilding is disabled or misses. The builder takes mempool.forgeSnapshot at 2506, applies validity filtering at 2607, then calls withholdDescendantsOfWithheld at 2612 before packing. The input is the held mempool, not one block's selected transactions.
- Second read: ForgeService.tick passes the live body supplier to forgeSlot at line 133. ProducerWiring connects that supplier to builder.build, which reads mempool.forgeSnapshot and invokes this filtering before packing. The snapshot covers the held mempool. When filtering withholds transactions, lines 1019-1030 traverse held transactions and candidates, and lines 1056-1059 allocate candidate dependency lists. Each newly dropped descendant sets changed=true. A child-before-parent dependency chain can therefore require quadratic candidate-position visits. This is a static worst case, not a measured runtime.

```java
while (changed) {
      changed = false;
      for (int i = 0, n = candidates.size(); i < n; i++) {
        if (dropped[i]) {
          continue;
        }
        Mempool.Tx tx = candidates.get(i);
        BytesKey parent = firstWithheldProducer(producers.get(i), withheld);
        if (parent == null) {
          continue;
        }
        dropped[i] = true;
```

#### r2-09-3 Certifying forge filtering allocates transaction-ID strings across the mempool

- Round: 2
- Severity: medium
- Cost: allocation per item
- Grows with: mempool
- Location: `node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java:2565-2574`
- Caller: `consensus/src/main/java/com/zw3rk/bean/consensus/ForgeLoop.java`
- Hot path: Leios certifying announcement → reserveCertifyingWithPrebuild → CertifyingEb.share → certifyingEbShare → forgeBodyBuilder.
- Mechanism: Each certifying build formats a fresh hexadecimal transaction-ID string for every item in heldSnapshot, and again for every item remaining in forgeSnapshot. Both streams also materialize filtered lists. These inputs come from the mempool snapshot before packing, so allocation scales with the held transaction population rather than the transactions selected for one block. The reported cost is confined to these local filters, not the neighbouring rebase implementation.
- Why this runs: ProducerWiring:5184-5204 installs the production certifying-announcement callback. A prebuild miss reaches CertifyingEb.share at :2080-2085, which calls certifyingEbShare at :2365-2366. That creates a live certifying context whose certifiedClosure is set at :1755. forgeBodyBuilder obtains mempool.forgeSnapshot at :2506; :2561-2563 enables these filters for the certified closure independently of speculative diagnostics.
- Second read: ForgeLoop:1544 invokes the certifying reservation installed by ProducerWiring:5184-5204. A prebuild miss reaches certifyingEbShare and builder.build with certifiedClosure populated. heldSnapshot comes from the entire published mempool forge view; forgeSnapshot is its reservation-filtered subset. Both predicates format transaction IDs into strings and materialize filtered lists before packing, so allocation scales with mempool population.

```java
if (spec != null) {
        final HexFormat hex = HexFormat.of();
        forgeSnapshot =
            forgeSnapshot.stream()
                .filter(tx -> !spec.excluded().contains(hex.formatHex(tx.transaction().txId())))
                .toList();
        withholdBase =
            heldSnapshot.stream()
                .filter(tx -> !spec.included().contains(hex.formatHex(tx.transaction().txId())))
                .toList();
```

#### r3-09-3 Reference-script budgeting scans the whole mempool before block packing

- Round: 3
- Severity: medium
- Cost: asymptotic
- Grows with: mempool
- Location: `node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java:1287-1291`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/forge/ForgeService.java`
- Hot path: Production forge body supplier → forgeBodyBuilder → retainWithinRefScriptBudget → block packing.
- Mechanism: The reference-script budget pass traverses the filtered mempool candidates before applying the block body-size limit. For transactions without reference scripts, that budget never terminates the loop. A block selecting only a small prefix therefore still incurs O(M) budgeting work across M mempool transactions.
- Why this runs: The production supplier wired at lines 4969-5013 reads mempool.forgeSnapshot at line 2506. Normal body construction passes forgeSnapshot to this method at lines 2798-2802. The block packer applies its limits afterward at lines 2822-2830.
- Second read: ForgeService:133 supplies pendingTxs lazily to forgeSlot; ProducerWiring connects that supplier to forgeBodyBuilder. The builder takes mempool.forgeSnapshot at line 2506 and passes its filtered candidates to this loop at lines 2798-2802, before packing limits at lines 2822-2830. With a parent UTxO available and no reference-script cap exceedance, every candidate is measured and tallied, including transactions that cannot fit in the eventual block.

```java
for (int i = 0; i < candidates.size(); i++) {
      Mempool.Tx tx = candidates.get(i);
      ph.walkTx("rb");
      long size = measureRefScripts(tally, tx, parentOnlyMemo, facts);
      if (tally.total() + size > cap) {
```

#### r3-09-4 Forge body builds copy the full mempool overflow before applying EB caps

- Round: 3
- Severity: medium
- Cost: allocation per item
- Grows with: mempool
- Location: `node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java:387-393`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/forge/ForgeService.java`
- Hot path: Production forgeBodyBuilder → ebOverflowShare → EB reference-script and capacity limits.
- Mechanism: When the ranking-block body selects any transactions, this split scans the complete filtered mempool and materializes every unselected transaction in a growing ArrayList. With M candidates and B selected transactions, it performs O(M) membership checks and copies O(M-B) references before subsequent EB caps can truncate the result.
- Why this runs: The common production body builder calls ebOverflowShare at lines 2837-2839 with the filtered forgeSnapshot and packed.selected(). EB reference-script limiting follows at lines 2851-2862, and capEbOverflow follows at line 2868. The split itself is not guarded by the presence of an EB cap supplier.
- Second read: The production forge supplier reached through ForgeService:133 calls ebOverflowShare at ProducerWiring:2837-2839 with the filtered mempool candidates and packed selection. For a nonempty selection, this scans every candidate and materializes all unselected references. EB reference-script limiting follows at lines 2851-2862 and capEbOverflow at line 2868. Thus the scan and overflow allocation grow with the mempool candidates before EB capacity truncation.

```java
List<Mempool.Tx> overflow = new java.util.ArrayList<>();
    for (Mempool.Tx tx : snapshot) {
      if (!taken.contains(BytesKey.of(tx.transaction().txId()))) {
        overflow.add(tx);
      }
    }
    return overflow;
```

#### r4-09-1 Forge validity filtering scans the entire mempool before packing

- Round: 4
- Severity: medium
- Cost: asymptotic
- Grows with: mempool
- Location: `node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java:956-963`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/forge/ProducerService.java`
- Hot path: Production producer wiring calls productionForgeBody at line 4970. Its body builder obtains mempool.forgeSnapshot at line 2506 and invokes retainValidAtForgeSlot at line 2607, before packForForgeRecheckedReporting at line 2823.
- Mechanism: Each body computation walks every candidate surviving earlier filters and its transaction levels, while allocating a candidate-sized array. With no reserved or withheld transactions, this is the whole mempool, including when every interval passes. Work is O(M + total transaction levels), with O(M) temporary references; the eventual block-size cap does not bound this scan.
- Why this runs: The filter runs on nonempty, validation-backed production forge body builds. Prebuilding can move the computation earlier and reuse a prepared body, but new body computations still perform the scan.
- Second read: Production wiring passes the forge-body supplier to ProducerService and ForgeService. New body builds obtain the held mempool snapshot at line 2506 and filter it at line 2607 before packing at line 2823. This visits every surviving candidate and its levels, allocating candidate-sized reference storage. With no earlier exclusions, candidates comprise the whole mempool; block-size limits do not bound this scan. Prepared-body reuse can bypass a fresh build.

```java
List<Mempool.Tx> kept = new java.util.ArrayList<>(candidates.size());
    for (Mempool.Tx tx : candidates) {
      Transaction.ValidityInterval violated = null;
      boolean expired = false;
      for (TxLevelProjection.TxLevel level : tx.levels()) {
        Transaction.ValidityInterval interval = level.conway().validityInterval();
        boolean levelTooEarly = interval.start().isPresent() && slot < interval.start().getAsLong();
        boolean levelExpired = interval.end().isPresent() && slot >= interval.end().getAsLong();
```

#### r5-09-2 Periodic UTxO persistence holds the block-application monitor

- Round: 5
- Severity: medium
- Cost: lock stall
- Grows with: retained history
- Location: `node-app/src/main/java/com/zw3rk/bean/node/MultiForkUtxoSink.java:342-351`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/BootServices.java`
- Hot path: Live overlay-checkpoint loop → persistUpTo, contending with adopted-block applyBlock/applyForwardDiff.
- Mechanism: persistUpTo holds the same instance monitor used by block application while settling accumulated block diffs, removing retained points and handles, and calling snapshotUtxo.checkpointResume at line 364. Consequently block application waits for the entire settlement and persistence operation, including storage latency. Pending work grows with the retained history awaiting settlement.
- Why this runs: FoldSinkStage lines 135-141 installs this sink for block application and publishes the identical instance to the checkpoint service. LocalServicesStage starts that service at lines 188-194. BootServices lines 261-285 invoke persistUpTo every 60 seconds while the node runs. applyBlock at lines 159 and 170 and applyForwardDiff at line 185 synchronize on the same sink.
- Second read: BootServices invokes persistUpTo every 60 seconds on the same sink installed for block application by FoldSinkStage. Its instance monitor also guards applyBlock and applyForwardDiff. Settlement traverses retained overlay layers, merges their diffs and flushes storage; retained-point removal and checkpointResume also remain inside the monitor. Work therefore grows with retained history and can block live block application.

```java
public synchronized void persistUpTo(long durableSlot) {
    if (currentPoint == null || snapshotUtxo == null) {
      return;
    }
    long bound = Math.min(currentPoint.slot(), durableSlot);
    LedgerPoint target = highestVolatileAtOrBelow(bound);
    if (target == null || target.slot() <= snapshotUtxo.highestFlushedSlot()) {
      return; // nothing new to durably settle at or below the chain store's durable tip
    }
    forks.foldThrough(target.slot()); // settle the ≥k-deep prefix into the shared overlay runs
```

#### r5-09-3 Preferred fork validation allocates a copy of every pool issuer counter

- Round: 5
- Severity: medium
- Cost: allocation per item
- Grows with: stake set
- Location: `node-app/src/main/java/com/zw3rk/bean/node/HeaderMonitor.java:545-552`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/SinglePeerValidationWindow.java`
- Hot path: Single-peer producer receives a competing block → SinglePeerForkReorg.offer/decide → SinglePeerValidationWindow.prepare → HeaderMonitor.validateCandidate.
- Mechanism: Each preferred-branch preparation constructs an isolated HeaderMonitor and unconditionally copies all P tracked pool-issuer counters into a new HashMap, allocating O(P) entries even for a one-header branch. The map is seeded with all initial counters and accumulates newly observed issuers. cachedOcertSnapshot shares the immutable snapshot but does not avoid this mutable copy. Repeated preferred-branch attempts repeat the allocation.
- Why this runs: FollowSinkStage lines 303-317 installs this validation window for single-peer producers. NodeFollower calls forkReorg.offer for competing fetched headers at line 1385. SinglePeerForkReorg calls prepare when the branch becomes preferred at line 399; SinglePeerValidationWindow calls validateCandidate at line 116, which constructs the copying monitor at HeaderMonitor line 1350. This affects preferred competing branches, not ordinary forward extensions.
- Second read: NodeFollower offers competing blocks to SinglePeerForkReorg, which prepares preferred branches through the production-wired SinglePeerValidationWindow. Its validateCandidate call constructs this monitor when the anchor checkpoint exists. The HashMap constructor copies every tracked issuer counter, including initial counters and subsequently observed issuers, regardless of candidate header count. Sharing cachedOcertSnapshot does not eliminate this O(P) mutable-map allocation.

```java
this.leiosParams = source.leiosParams;
    this.nonces = state.nonces();
    this.currentEpoch = state.currentEpoch();
    this.lastFoldedSlot = state.lastFoldedSlot();
    this.ocertCounters = new HashMap<>(state.ocertCounters());
    // The fork starts from the anchor's exact snapshot; the state's map is immutable (built by
    // validationState), so it doubles as this fork's cache until its first real advance.
    this.cachedOcertSnapshot = state.ocertCounters();
```

#### r6-09-2 EB reference budgeting scans the mempool remainder before EB size caps

- Round: 6
- Severity: medium
- Cost: asymptotic
- Grows with: mempool
- Location: `node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java:1388-1393`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/forge/ForgeService.java`
- Hot path: Production forge body build → uncapped mempool overflow → retainWithinEbRefScriptBudget → capEbOverflow.
- Mechanism: With a finite governed EB reference-script cap, candidates with zero or sufficiently small reference-script sizes cause this loop to traverse the entire mempool remainder. EB count/byte caps apply afterward, so each build performs O(M) traversal and tally updates even when only a small prefix fits the EB. Sharing reference-script measurements with the RB pass does not eliminate this traversal.
- Why this runs: ProductionStage.java:226–229 installs the governed EB cap source. ProducerWiring.java:4969–4984 passes it into productionForgeBody. The build derives overflow at 2837–2842, runs this budget pass at 2853, and only then applies capEbOverflow at 2868.
- Second read: ForgeService invokes the wired body supplier on leadership. The builder takes mempool.forgeSnapshot(), derives the overflow, calls this helper at line 2853, and applies capEbOverflow only at line 2868. With a finite reference-script cap and valid parent state, zero-size reference-script measurements allow the entire mempool remainder to be traversed and added to the tally. Memoization does not remove that O(M) traversal. ProductionStage installs the governed cap source.

```java
long used = 0;
    for (int i = 0; i < overflow.size(); i++) {
      Mempool.Tx tx = overflow.get(i);
      ph.walkTx("eb");
      long size = measureRefScripts(tally, tx, parentOnlyMemo, facts);
      if (used + size > cap) {
```

### 10 Forge, sync, replay, and diffusion

#### r1-10-1 LocalTxMonitor acquisitions re-encode the entire mempool

- Round: 1
- Severity: medium
- Cost: allocation per item
- Grows with: mempool
- Location: `node-app/src/main/java/com/zw3rk/bean/node/localclient/MempoolTxMonitor.java:116-127`
- Caller: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/localtxmonitor/LocalTxMonitorServer.java`
- Hot path: LocalTxMonitor acquisition requests → snapshot()/awaitSnapshot() → snapshotFrom().
- Mechanism: For N held transactions containing B total bytes, each materialization allocates new encoded transaction bodies and IDs, costing O(N + B) work and allocation. This happens before the client requests individual bodies, including acquisitions used only for size or membership queries. snapshot() rebuilds unconditionally; awaitSnapshot() rebuilds on entry and after slot changes even when the transaction-list reference is unchanged.
- Why this runs: NodeToClientServer.java:390–418 starts a LocalTxMonitorServer backed by a new MempoolTxMonitor for each accepted local connection. Its snapshot methods call this loop over captured.txs(). GenTx.java:71–88 constructs fresh CborWriter instances and encoded byte arrays for each body and ID.
- Second read: LocalTxMonitorServer lines 74–82 calls snapshot()/awaitSnapshot() on acquisition before any size, membership, or body query. NodeToClientServer lines 411–418 wires this server to MempoolTxMonitor for accepted connections. snapshotFrom traverses the whole captured mempool, allocating fresh GenTx and GenTxId encodings through GenTx lines 71–88: O(N + B) work and allocation for N transactions and B encoded bytes. snapshot() rebuilds unconditionally; awaitSnapshot() rebuilds on entry and after list or slot changes, while skipping unchanged-list/unchanged-slot polls. Transactions without standalone CBOR are visited but not encoded.

```java
for (Mempool.Tx tx : txs) {
      tx.standaloneCbor()
          .ifPresent(
              cbor -> {
                // The era arm of THIS transaction, from the shape the mempool stored (Conway's
                // 4-element form vs Dijkstra's 3-element one) — the GenTx and its GenTxId must
                // carry
                // the same index or HasTx cannot byte-match the client's id.
                int eraIndex = GenTx.eraIndexOf(cbor);
                genTxs.add(GenTx.wrapInCbor(eraIndex, cbor));
                genTxIds.add(GenTx.genTxId(eraIndex, tx.transaction().txId()));
              });
```

#### r2-10-1 Forge descendant pruning can perform quadratic work over the mempool

- Round: 2
- Severity: medium
- Cost: asymptotic
- Grows with: mempool
- Location: `node-app/src/main/java/com/zw3rk/bean/node/forge/OptimisticSet.java:199-210`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java`
- Hot path: Live Leios certifying-block construction → body builder → OptimisticSet.rebaseOnto → compute.
- Mechanism: rest is an ArrayList populated from the full held mempool. Removing many conflicting descendants near its front repeatedly shifts the remaining suffix, producing O(M²) reference-copy work even when dependency order permits one pass. Unfavorable dependency order can additionally require repeated scans. This runs before bounded body selection.
- Why this runs: ProducerWiring.java:2506 obtains heldSnapshot from mempool.forgeSnapshot(); lines 2562-2563 pass it directly to rebaseOnto. The live forge announcement source is wired at lines 5186-5204 through reserveCertifyingWithPrebuild. OptimisticSet.java:127-132 routes rebaseOnto to compute.
- Second read: rest is an ArrayList populated from held at lines 174-193. Repeated descendant removals can shift quadratically many references; reverse dependency order can also require repeated scans. ProducerWiring obtains the full forgeSnapshot at line 2506 and passes it to rebaseOnto at lines 2562-2563. The live certifying announcement wiring reaches this builder before bounded body selection; the budget check after rebasing does not interrupt the loop.

```java
while (changed) {
      changed = false;
      for (int i = 0; i < rest.size(); i++) {
        Mempool.Tx tx = rest.get(i);
        if (dependsOn(tx, removedIds)) {
          Set<String> ids = new HashSet<>();
          addIds(tx, ids);
          excluded.add(hex(tx.transaction().txId()));
          removedIds.addAll(ids);
          rest.remove(i--);
          changed = true;
        }
```

#### r2-10-2 Unfiltered stake-deposit queries block ledger apply while copying all stake credentials

- Round: 2
- Severity: medium
- Cost: lock stall
- Grows with: stake set
- Location: `node-app/src/main/java/com/zw3rk/bean/node/localclient/SnapshotNodeQueryState.java:409-415`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/localclient/LocalStateQueryDispatcher.java`
- Hot path: LocalStateQuery GetStakeDelegDeposits → stakeDelegDepositsCbor → LedgerReadGate.read → deposits.
- Mechanism: An empty filter selects every registered stake credential. The traversal and LinkedHashMap entry allocation run while holding the live LedgerStateTracker monitor, which also guards block application. Each such query therefore blocks apply for O(S) work and O(S) temporary allocation. CBOR encoding occurs after releasing the monitor.
- Why this runs: NodeToClientServer.java:403-410 serves local queries; LocalStateQueryDispatcher.java:610 dispatches tag 22. SnapshotNodeQueryState.java:376 calls deposits inside gate.read, whose projection executes under synchronized(monitor) at LedgerReadGate.java:113-115. GovernanceBoot.java:2094-2095 binds that monitor to the production tracker; LedgerStateTracker.applyBlock is synchronized on the same instance.
- Second read: Dispatcher tag 22 calls stakeDelegDepositsCbor, including through the acquired-session wrapper that delegates to live state. Line 376 executes deposits inside LedgerReadGate.read. GovernanceBoot binds that gate to the LedgerStateTracker monitor, also held by synchronized applyBlock. An empty filter copies all registered credentials into a HashSet and constructs the full deposit map under that monitor: O(S) work and allocation blocking concurrent apply. Encoding occurs afterward.

```java
Set<Credential> selected = queried.isEmpty() ? ls.registeredStakeCredentials() : queried;
    Map<Credential, Long> deposits = new LinkedHashMap<>();
    for (Credential c : selected) {
      if (ls.isRegistered(c)) {
        deposits.put(c, ls.stakeDepositOf(c).orElse(keyDeposit));
      }
    }
```

#### r2-10-3 Each peer rebuilds keys for the entire surviving mempool after a drain

- Round: 2
- Severity: medium
- Cost: allocation per item
- Grows with: mempool
- Location: `node-app/src/main/java/com/zw3rk/bean/node/relay/MempoolTxProvider.java:275-281`
- Caller: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2Client.java`
- Hot path: N2N TxSubmission2 RequestTxIds → MempoolTxProvider.entriesFrom after a mempool drain.
- Mechanism: For a peer that has announced the whole mempool, a shrinking drain triggers a new HashSet, TxKey wrapper and hash-set entry for every surviving transaction, followed by retainAll. The request quota does not bound this pass. With P caught-up peers and M surviving transactions, an affected drain causes O(P×M) work and temporary allocations.
- Why this runs: OutboundPeerSessions.java:183-188 creates a separate provider per duplex peer. TxSubmission2Client.java:320-321 calls entriesFrom for positive-quota requests and line 342 repeats it after changes. MempoolTxProvider.java:211-219 obtains the full published mempool snapshot before this pruning pass.
- Second read: RequestTxIds calls entriesFrom at lines 320-321 and 342. Its snapshot contains the full published accepted mempool. When a drain makes announced larger than that snapshot, this quota-independent loop allocates a TxKey and hash-set entry for every survivor, then traverses announced in retainAll. OutboundPeerSessions creates a separate provider per duplex peer, so P affected peers rebuild O(P*M) survivor keys. Unchanged-version and shedding guards can skip requests; the claim's shrinking-drain condition reaches this work.

```java
if (announced.size() > snapshot.size()) {
      Set<TxKey> live = new HashSet<>(Math.max(16, (snapshot.size() * 4) / 3 + 1));
      for (Mempool.Tx tx : snapshot) {
        live.add(new TxKey(tx.transaction().txId()));
      }
      announced.retainAll(live);
    }
```

#### r3-10-1 Stake-distribution replies sort and encode every pool under the block-apply lock

- Round: 3
- Severity: medium
- Cost: lock stall
- Grows with: stake set
- Location: `node-app/src/main/java/com/zw3rk/bean/node/localclient/ChainNodeQueryState.java:217-224`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/localclient/LocalStateQueryDispatcher.java`
- Hot path: N2C GetStakeDistribution2 request → LocalStateQueryDispatcher → stakeDistributionCbor → LedgerReadGate → LedgerStakeQueries.stakeDistribution → StakingQueryCodec.encodePoolDistr.
- Mechanism: The locked callback returns fully encoded bytes. LedgerStakeQueries:176-182 allocates a row for every active pool; StakingQueryCodec:621-660 copies the complete list, sorts it, and serializes every row before releasing the monitor. For P pools, this holds the block-apply lock through O(P) allocation and serialization plus up to O(P log P) sorting. Concurrent ledger application waits for the entire reply construction. This finding excludes aggregation costs inside the neighboring ledger package.
- Why this runs: LocalStateQueryDispatcher:618 serves ordinary tag-37 requests on the running node. GovernanceBoot:2094-2109 binds both snapshot-backed and from-genesis query states to the live LedgerStateTracker monitor. LedgerReadGate:113-114 holds that monitor throughout the callback, serializing this query with ledger mutations. SnapshotNodeQueryState:644-653 has the same behavior.
- Second read: Dispatcher line 618 reaches this method for tag-37 requests. GovernanceBoot lines 2105–2109 bind the gate to the live LedgerStateTracker monitor; LedgerReadGate lines 113–115 hold it throughout the callback, and LedgerStateTracker.applyBlock is synchronized. LedgerStakeQueries lines 176–182 allocate a row for every pool in the live distribution and call encodePoolDistr before returning. StakingQueryCodec lines 621–660 copy, sort, and serialize the entire pool list while that monitor remains held. This adds O(P) allocation/encoding and O(P log P) worst-case sorting for the active pool population, independently of aggregation costs. The gate's comment claiming encoding happens outside the lock contradicts the executable code.

```java
public byte[] stakeDistributionCbor(boolean dijkstra) {
    LedgerReadGate gate = ledgerGate;
    if (gate == null) {
      return null;
    }
    long supply = maxLovelaceSupply;
    return gate.read(ls -> LedgerStakeQueries.stakeDistribution(ls, supply, dijkstra));
  }
```

#### r4-10-1 Tip-driven Mithril signing rereads the complete range file for historical roots

- Round: 4
- Severity: medium
- Cost: asymptotic
- Grows with: retained history
- Location: `node-app/src/main/java/com/zw3rk/bean/node/mithril/TxRangeRootStoreFile.java:802-810`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/mithril/CtxMessageBuilder.java`
- Hot path: BootServices starts MithrilSignerService with the live ChainDb. MithrilEntityRuntime connects CtxArm's tip-change notifications to signing, which calls CtxMessageBuilder.entityParts → rootFor → rebuildPeaksAt when beacon block number + 1 < settledEnd.
- Mechanism: Every historical-root reconstruction allocates and reads the entire committed ctx-ranges.bin payload, then rebuilds the MMR from record zero through the requested prefix. I/O and transient memory grow linearly with total retained range history; processing grows with the prefix. Even a beacon only slightly behind the settled frontier requires this historical scan.
- Why this runs: On a serving node with CardanoTransactions signing enabled, block advancement produces new signing beacons at the configured step. Eligible beacons below the settled frontier take this branch. Terminal-beacon deduplication prevents scanning on every tip notification, but each new qualifying beacon incurs the scan. This is ongoing signing work, not bootstrap or a CLI.
- Second read: length spans the entire retained record payload, and readFully allocates and fills that buffer. Reconstruction starts at record zero and stops at prefixEnd. CtxMessageBuilder reaches this branch when bn + 1 < settled. Opened BootServices, MithrilSignerService, MithrilEntityWiring, MithrilSignerLoop, CtxArm, and MithrilEntityRuntime confirm live tip-driven signing reaches entityParts after eligibility and admission checks. The cost recurs for qualifying historical beacons; terminal-beacon deduplication limits frequency.

```java
byte[] buf;
    try {
      buf = readFully(data, HEADER_SIZE, (int) length);
    } catch (IOException e) {
      throw new UncheckedIOException("rebuildPeaksAt: failed to re-read ctx-ranges.bin", e);
    }
    List<MithrilMmr.Peak> rebuilt = List.of();
    int pos = 0;
    for (long i = 0; i < snapshotRecordCount; i++) {
```

#### r4-10-2 Filtered stake-snapshot queries scan all pools under the block-apply lock

- Round: 4
- Severity: medium
- Cost: lock stall
- Grows with: stake set
- Location: `node-app/src/main/java/com/zw3rk/bean/node/localclient/SnapshotNodeQueryState.java:632-635`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/localclient/LocalStateQueryDispatcher.java`
- Hot path: NodeToClientServer → LocalStateQueryDispatcher tag 20 → SnapshotNodeQueryState.stakeSnapshotsCbor → LedgerReadGate.read. GovernanceBoot binds this gate to the LedgerStateTracker monitor used by block application.
- Mechanism: Every request sums all three stake-by-pool maps while holding the ledger writer's monitor, costing O(P_mark + P_set + P_go) even when the filter requests one pool. Concurrent block application waits for these complete scans. Unfiltered requests also construct the pool union and per-pool results during the same hold.
- Why this runs: This is the live GetStakeSnapshots N2C handler on snapshot-backed nodes after bootstrap. Its work grows with the pool population independently of the requested filter size; it is not an off-by-default diagnostic.
- Second read: The three unconditional sums iterate every entry in the mark/set/go stake-by-pool maps, including for a single-pool filter. stakeSnapshotsCbor performs this projection inside LedgerReadGate.read. Opened GovernanceBoot and LedgerReadGate confirm the production gate holds the LedgerStateTracker monitor; opened LedgerStateTracker confirms block application synchronizes on that same monitor. N2cWiring, FullNodeMain, NodeToClientServer, and dispatcher tag 20 establish live query reachability. Encoding occurs after releasing the lock.

```java
long markTotal = sum(mark.values());
    long setTotal = sum(set.values());
    long goTotal = sum(go.values());
    return new StakeSnapshotsView(perPool, markTotal, setTotal, goTotal);
```

#### r5-10-1 Non-FIFO EB selection allocates dependency containers for every mempool candidate

- Round: 5
- Severity: medium
- Cost: allocation per item
- Grows with: mempool
- Location: `node-app/src/main/java/com/zw3rk/bean/node/forge/ForgeEbComposition.java:663-666`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java`
- Hot path: Forge body construction → ProducerWiring.capEbOverflow → ForgeEbComposition.select when mixed selection chooses a size policy or joint composition is enabled.
- Mechanism: Before applying the EB transaction, byte or reference limits, selection allocates one HashSet per overflow candidate, alongside full candidate indexes and arrays. For M surviving mempool transactions, each composition attempt creates O(M) transient containers even when the selected EB is small. Default FIFO bypasses this allocation.
- Why this runs: ProducerWiring obtains the mempool forge snapshot at line 2506, derives overflow at 2837-2868, and passes it directly to select at 3054-3066. The preceding reference-script filter can retain every ordinary transaction; it does not impose the EB transaction-count or total-byte limit. This serves actual forged EBs with cardano.bean.forge.ebSelection=mixed or cardano.bean.forge.ebComposition=joint.
- Second read: n is candidates.size(); FIFO returns before this allocation. Other policies allocate one HashSet per candidate before applying transaction, byte, or reference limits. ProducerWiring reads forgeSnapshot(), derives the unselected overflow, and passes it to select at lines 3054–3066. The preceding reference-script budget does not bound ordinary transaction count. Thus allocation grows with surviving mempool overflow, even when the resulting EB is small.

```java
List<Set<Integer>> parentSets = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      parentSets.add(new HashSet<>());
    }
```

#### r5-10-2 Unfiltered GetStakePoolState builds every pool record under the block-apply lock

- Round: 5
- Severity: medium
- Cost: lock stall
- Grows with: stake set
- Location: `node-app/src/main/java/com/zw3rk/bean/node/localclient/SnapshotNodeQueryState.java:507-510`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/localclient/LocalStateQueryDispatcher.java`
- Hot path: NodeToClientServer local-state-query serving → LocalStateQueryDispatcher tag 40 → SnapshotNodeQueryState.stakePoolStateCbor → LedgerReadGate.read.
- Mechanism: An unfiltered request makes W42LedgerQueries.stakePoolRows visit all registered pools while holding the ledger writer's monitor. Each pool produces row/state objects and copied VRF, owner and relay data. This is O(P) lock-held projection and allocation for P registered pools, even with includeDelegators=false, serializing block application for the entire projection.
- Why this runs: LocalStateQueryDispatcher serves tag 40 on W42-or-later nodes. GovernanceBoot.bindLiveLedgerIntoQueries binds this gate to the live LedgerStateTracker monitor at 2094-2095. W42LedgerQueries selects registeredPoolIds for an unfiltered request at line 84 and constructs records inside the loop at 92-135; W42StakingQueries constructors copy their fields at 193-205.
- Second read: The dispatcher invokes this method for tag 40 on W42-or-later nodes; NodeToClientServer runs the query server for connected clients. Without a filter, stakePoolRows iterates registeredPoolIds and constructs pool rows and states, whose constructors copy VRF, owner, and relay data even when includeDelegators is false. GovernanceBoot binds the gate to the LedgerStateTracker monitor, and LedgerReadGate holds that monitor throughout the projection. applyBlock uses the same monitor. The pool-wide projection therefore excludes block application; CBOR encoding occurs after release.

```java
List<W42StakingQueries.StakePoolRow> rows =
        gate.read(
            ls -> W42LedgerQueries.stakePoolRows(ls, maybePoolIdSetCbor, includeDelegators, net));
    return rows == null ? null : W42StakingQueries.encodeStakePoolState(rows);
```

#### r6-10-1 GetStakePools sorts and encodes every pool under the block-apply lock

- Round: 6
- Severity: medium
- Cost: lock stall
- Grows with: stake set
- Location: `node-app/src/main/java/com/zw3rk/bean/node/localclient/LedgerStakeQueries.java:68-72`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/localclient/LocalStateQueryDispatcher.java`
- Hot path: LocalStateQuery tag 16 → SnapshotNodeQueryState.stakePoolsCbor → LedgerReadGate.read → LedgerStakeQueries.stakePools.
- Mechanism: Each request decodes every registered pool hash, then copies, sorts and CBOR-encodes the complete set while holding the live LedgerStateTracker monitor. For P pools, this puts O(P log P) work and O(P) temporary storage inside the critical section that excludes block application.
- Why this runs: LocalStateQueryDispatcher:606 serves the request. SnapshotNodeQueryState:352-355 runs the complete helper inside gate.read; LedgerReadGate:113-115 holds its monitor until the helper returns. GovernanceBoot:2094-2095 binds that monitor to the live tracker, whose applyBlock/applyDecoded methods are synchronized. StakingQueryCodec:234-239 performs the copy, sort and encoding.
- Second read: Dispatcher tag 16 calls stakePoolsCbor at line 606. SnapshotNodeQueryState:352-355 executes this helper inside LedgerReadGate.read, whose synchronized block covers the entire projection. GovernanceBoot:2094-2095 binds that monitor to the live LedgerStateTracker, whose applyBlock methods are synchronized. registeredPoolIds copies all registered pool IDs; StakingQueryCodec:234-239 copies, sorts and encodes their hashes before releasing the monitor. Thus each request performs O(P log P) sorting and O(P) temporary allocation over the registered pool set while excluding block application.

```java
Set<byte[]> poolKeyHashes = new LinkedHashSet<>();
    for (String poolIdHex : ls.registeredPoolIds()) {
      poolKeyHashes.add(HEX.parseHex(poolIdHex));
    }
    return StakingQueryCodec.encodePoolKeyHashSet(poolKeyHashes);
```

#### r6-10-2 Joint EB selection orders the whole mempool overflow before applying limits

- Round: 6
- Severity: medium
- Cost: asymptotic
- Grows with: mempool
- Location: `node-app/src/main/java/com/zw3rk/bean/node/forge/ForgeEbComposition.java:800-808`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java`
- Hot path: With cardano.bean.forge.ebComposition=joint: live forge/prebuild → ProducerWiring.forgeBodyBuilder → capEbOverflow → ForgeEbComposition.select → joint.
- Mechanism: Every selection rebuilds an ordered TreeSet containing all dependency-ready overflow candidates before checking the EB output limits. With M independent mempool transactions, initialization costs O(M log M) time and O(M) tree nodes even when the selected EB is small. The transaction, byte and reference caps constrain the output, not this initialization.
- Why this runs: ProducerWiring builds from mempool.forgeSnapshot and defines overflow as every snapshot transaction not selected for the body (378-393). The body builder passes that overflow through capEbOverflow at 2868, which invokes select at 3055. With the opt-in joint policy, select:710-711 invokes this method on each body build.
- Second read: Production wiring constructs the forge/prebuild body builder, which reads mempool.forgeSnapshot at line 2506, derives overflow from unselected snapshot transactions at 2837-2839, and calls capEbOverflow at 2868. That method passes overflow to select at 3055; JOINT dispatches to joint at 710-711. All initially ready candidates enter the TreeSet before output-limit checks begin at 814. Independent eligible transactions without reference-script costs can preserve mempool-sized overflow through preceding filters, yielding O(M log M) tree construction and O(M) tree storage regardless of a small selected output. This applies to opt-in joint composition.

```java
final int n = candidates.size();
    final long maxTxs = targetTxs > 0 ? targetTxs : Long.MAX_VALUE;
    final long maxBytes = targetBytes > 0 ? targetBytes : Long.MAX_VALUE;
    TreeSet<Long> ready = new TreeSet<>();
    for (int i = 0; i < n; i++) {
      if (pending[i] == 0) {
        ready.add(readyKey(sizes[i], i));
      }
    }
```

### 01 Storage

#### r3-01-1 Each settlement flush scans every retained immutable segment

- Round: 3
- Severity: low
- Cost: asymptotic
- Grows with: retained history
- Location: `storage/src/main/java/com/zw3rk/bean/storage/ImmutableDb.java:427-435`
- Caller: `storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java`
- Hot path: ChainDb.settleOldestBeyondK → pendingSync → ChainDb.syncLoop → ChainDb.sync → ImmutableDb.sync
- Mechanism: Every nonempty flush visits all S retained segments, including clean sealed segments. With the production default of archival retention and 512 MiB/epoch segment boundaries, S grows with retained chain history. This costs O(S) per settled block when blocks arrive farther apart than the sync cadence, or O(S) per batch during catch-up. The traversal also holds the monitor required by immutable append.
- Why this runs: FullNodeMain.openChainDb wires this ImmutableDb into the serving node. ChainDb appends settled blocks with fsync=false at lines 589-592, marks pendingSync at 1111-1115, and invokes the wired sync through its regular durability daemon at 1249-1271. HistoryRetention defaults to archival retention and bounded segments.
- Second read: Each flush traverses all retained segments under the same monitor used by append: O(S) traversal per flush. Segment.sync returns early for clean segments, so historical files are visited but not all fsynced. NodeFollower.persistFollowedBlock calls ChainDb.addBlock; background settlement appends with fsync=false and sets pendingSync. ChainDb's running sync daemon invokes durabilitySync.sync(), wired to immutable::sync, on a 1000 ms cadence. FullNodeMain.openChainDb uses HistoryRetention's default 512 MiB/epoch sealing policy; default archival retention preserves old segments, so S grows with retained history. This confirms the traversal cost, without establishing its measured runtime impact.

```java
public synchronized void sync() {
    requireWritable("sync");
    for (Segment segment : segments.values()) {
      if (segment.sync()) {
        fsyncs.incrementAndGet();
      }
    }
    durableTip = tip;
  }
```

#### r5-01-1 Compaction allocates a temporary transaction ID and record for every emitted UTxO

- Round: 5
- Severity: low
- Cost: allocation per item
- Grows with: UTxO set
- Location: `storage/src/main/java/com/zw3rk/bean/storage/LsmRunMerge.java:104-109`
- Caller: `consensus/src/main/java/com/zw3rk/bean/consensus/utxo/SnapshotUtxoLsm.java`
- Hot path: Block application → SnapshotUtxoLsm.applyDiff → periodic compactOnce → LsmRunMerge.mergeIterator.
- Mechanism: Each emitted merge entry copies 32 bytes through UtxoRun.txIdOf and constructs a RawEntry. The run builder then copies that transaction ID back into a reusable packed-key buffer. A bottom-tier merge can traverse the accumulated UTxO set, creating O(N) temporary arrays and records during block application. Streaming bounds retained memory but does not eliminate this allocation volume.
- Why this runs: SnapshotUtxoLsm.applyDiff calls overlay.compactOnce at its normal settlement cadence (1152–1174). LsmUtxoStore selects an overfull tier and drains this iterator into the sorted run builder; the input contains historical run entries, not just the triggering block.
- Second read: Block application reaches applyDiff, which calls overlay.compactOnce at settlement (1152–1174). LsmUtxoStore merges accumulated runs through this iterator. UtxoRun.txIdOf copies 32 bytes (1301–1302), and the builder repacks the ID (663). Each emitted entry constructs a RawEntry; allocation volume scales with merged UTxO entries, potentially the accumulated live set, rather than one block.

```java
byte[] txId = UtxoRun.txIdOf(key);
          long ix = UtxoRun.ixOf(key);
          nextEntry =
              winner instanceof UtxoLookup.Present p
                  ? new UtxoRun.RawEntry(txId, ix, p.value(), false)
                  : new UtxoRun.RawEntry(txId, ix, EMPTY_TOMBSTONE_VALUE, true);
```

#### r5-01-2 Raw-base address queries copy every stored output before filtering

- Round: 5
- Severity: low
- Cost: allocation per item
- Grows with: UTxO set
- Location: `storage/src/main/java/com/zw3rk/bean/storage/RawUtxoStore.java:295-297`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/localclient/LocalStateQueryDispatcher.java`
- Hot path: GetUTxOByAddress → LocalStateQueryDispatcher → ChainNodeQueryState → SnapshotUtxoLsm.byAddress → RawUtxoStore.forEach.
- Mechanism: The full-base iterator allocates a transaction-ID array and copies the complete output value for every record before the callback tests its address. An uncached query therefore creates O(N) arrays and copies all base value bytes even when no output matches. The response-size limit counts matches, so it does not bound these temporary copies.
- Why this runs: LocalStateQueryDispatcher.java:598 dispatches address requests through ChainNodeQueryState.java:178–179. SnapshotUtxoLsm.java:556–583 invokes base.forEach when using a raw base without snapshot tables, and filters inside the callback. This structure remains live during query serving.
- Second read: Dispatcher tag 6 (598) reaches ChainNodeQueryState.byAddress delegation (178–179), then SnapshotUtxoLsm's raw-base scan (556–583). RawUtxoStore loops over every base record, allocating its transaction ID and copying its value before callback address filtering. A nonempty uncached query with no matches scans the entire base without reaching the response limit. Cost tracks the bootstrap base UTxO count, which remains fixed after bootstrap, rather than subsequent overlay growth.

```java
byte[] value = new byte[len];
      MemorySegment.copy(data, ValueLayout.JAVA_BYTE, offset, value, 0, len);
      visitor.visit(txId, ix, value);
```

### 03 Consensus

#### r3-03-3 Block packing traverses the eligible mempool after size rejections

- Round: 3
- Severity: low
- Cost: asymptotic
- Grows with: mempool
- Location: `consensus/src/main/java/com/zw3rk/bean/consensus/BlockPacker.java:166-167`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java`
- Hot path: ProducerWiring.productionForgeBody → packForForgeRecheckedReporting → packMempoolSnapshotForForge → BlockPacker.pack.
- Mechanism: Packing visits every eligible candidate, giving O(M) work per forged-body build for eligible mempool size M. The block-size limit bounds selected transactions, but rejection continues the loop rather than bounding traversal. Each remaining candidate still passes through rawTx.apply and the minimum-size check.
- Why this runs: ProducerWiring:2506 obtains the mempool forge snapshot and passes bodyCandidates into packing at 2823-2830. The reference-script filter at 1271-1308 can preserve the entire candidate list, including ordinary independent transfers without reference scripts. The wrapper reaches BlockPacker at 776-777.
- Second read: Production body construction passes eligible mempool candidates through packForForgeRecheckedReporting and packMempoolSnapshotForForge to BlockPacker.pack. The reference-script filter can retain the entire eligible list. Size rejection uses continue, so packing still visits every remaining candidate and performs conversion and the minimum-size check. The block-size limit bounds selection, not this O(M) traversal.

```java
for (T candidate : candidates) {
      RawTx tx = rawTx.apply(candidate);
```

### 04 Leios

#### r3-04-3 Closure fetch selection copies all offerers before limiting the wave

- Round: 3
- Severity: low
- Cost: asymptotic
- Grows with: peer table
- Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/demo/LeiosOfferBook.java:179-188`
- Caller: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/demo/LeiosClosureSources.java`
- Hot path: LeiosEbFollower.follow → in-window LeiosClosurePuller rung → LeiosClosureSources.claimWave → closureOfferers/bodyOfferers.
- Mechanism: Each fetch rung materializes complete offering-peer lists before claimOfferers applies the wave-width limit, normally eight. This requires O(P) traversal and temporary reference storage for P offering peers, even when a small prefix fills the wave. Unless offerExclusive returns early, the body-offerer snapshot is also made after closure offerers fill it. The book caps retained EB points, not peers per point.
- Why this runs: With the operational cardano.bean.leios.offer.intake=true feature enabled, LeiosBootWiring:323-333 creates the book and :415-440 passes it into the running follower. The follower wires racingDialer at :597-605. LeiosClosureSources:654,666 requests these snapshots before its width-limited iteration at :718-723. Offer intake defaults off; it is not a diagnostic feature.
- Second read: claimWave:654,666 obtains complete snapshots of the offering-peer sets before claimOfferers applies its width limit. Unless offerExclusive returns early, the body snapshot is copied even when closure offerers filled the wave. Boot wiring supplies the book when offer intake is enabled, and the follower's in-window racing dialer reaches claimWave. Copying scales with offering peers, independently of block transaction count; the book bounds points, not peers per point.

```java
public synchronized List<LeiosClosureSource> closureOfferers(DemoPoint point) {
    Offerers offerers = point == null ? null : byPoint.get(point);
    return offerers == null ? List.of() : List.copyOf(offerers.closure);
  }

  /** Peers that offered the body of {@code point}, earliest offer first. */
  public synchronized List<LeiosClosureSource> bodyOfferers(DemoPoint point) {
    Offerers offerers = point == null ? null : byPoint.get(point);
    return offerers == null ? List.of() : List.copyOf(offerers.body);
  }
```

### 05 Ledger data plane

#### r6-05-4 Block confirmation scans the entire drained-transaction history under the admission monitor

- Round: 6
- Severity: low
- Cost: lock stall
- Grows with: retained history
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:7377-7380`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/MempoolPruneBlockSink.java`
- Hot path: MempoolPruneBlockSink.apply → Mempool.pruneConfirmed → drainConfirmed → evictSettledDrained.
- Mechanism: Housekeeping uses removeIf across every retained drained transaction, including recent entries that cannot expire. drainConfirmed invokes it for any nonempty confirmed-ID list, even when no ID was held. This adds O(R) work under the monitor shared with admission on each ordinary block confirmation, where R spans transactions retained from earlier blocks.
- Why this runs: MempoolPruneBlockSink.java:509 calls pruneConfirmed on per-block forward application; batched adoption calls it at chunk completion. Mempool.java:6647–6649 holds the monitor across drainConfirmed. The default-disabled no-op detector does not bypass this path.
- Second read: The block sink calls pruneConfirmed at line 509 and at batch completion at line 832. Its normal drainConfirmed path holds the admission monitor and invokes this housekeeping for any nonempty confirmed-ID collection, even when no held transaction matches. removeIf scans all retained drained entries, including recent entries from earlier blocks. The cost is O(R); housekeeping trims retention to 16,384 entries after the scan.

```java
long now = effectiveSlot();
    drainedAtTip
        .entrySet()
        .removeIf(e -> now - e.getValue().confirmingSlot() > DRAINED_HORIZON_SLOTS);
```

### 06 Ledger governance and other eras

#### r3-06-2 The first proposal after dormancy scans every registered DRep

- Round: 3
- Severity: low
- Cost: asymptotic
- Grows with: stake set
- Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/DRepActivity.java:214-222`
- Caller: `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/GovernanceTracker.java`
- Hot path: Governance block application → GovernanceTracker.foldPending → foldDRepActivity → DRepActivity.applyTx.
- Mechanism: A single proposal transaction after a dormant epoch traverses the complete registered-DRep expiry map and performs persistent updates for qualifying entries. This imposes at least Ω(D) synchronous work for D registered DReps, independently of the transaction's size. Resetting dormant limits the scan to the first proposal after each dormant stretch.
- Why this runs: GovernanceBoot.java:400-404 wires live activity parameters and the dormant-epoch callback. GovernanceTracker.java:1220-1225 increments the tracked state's dormant count, and lines 1190-1191 call applyTx for transaction activities during block folding. This is normal tracked-state processing, not snapshot import or a diagnostic fallback.
- Second read: For tracked activity, a proposal with nonzero dormancy traverses the entire registered-DRep expiry map and persistently updates qualifying entries: at least Ω(D) work independent of transaction size. GovernanceTracker's live block fold reaches foldDRepActivity through foldPending and calls applyTx at line 1191. GovernanceBoot wires the live activity parameter and dormant-epoch callback at lines 400–404. Resetting dormant limits this scan to the first proposal after each dormant stretch.

```java
if (tx.tablesProposal() && dormant != 0) {
      // updateDormantDRepExpiry: bump every DRep that the bump keeps unexpired, reset the counter.
      for (Map.Entry<Credential, Long> e : expiry.entrySet()) {
        long bumped = Math.addExact(e.getValue(), dormant);
        if (bumped >= currentEpoch) {
          next = next.with(e.getKey(), bumped);
        }
      }
      dormant = 0;
```

### 07 Mux, chain-sync, and block-fetch

#### r2-07-1 Pool-index refresh holds the monitor needed by all scheduled block-fetch grants

- Round: 2
- Severity: low
- Cost: lock stall
- Grows with: peer table
- Location: `network-mux/src/main/java/com/zw3rk/bean/network/mux/EgressCredit.java:118-129`
- Caller: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/blockfetch/BlockFetchServer.java`
- Hot path: BlockFetchServer.serveRange -> MuxChannel.send -> Mux.writeChunksYielding -> EgressBudget.acquireScheduled -> EgressCredit.Rule.tierAt.
- Mechanism: Refreshing R resolved relay addresses copies the entire index under the EgressCredit monitor; rebuilding also allocates and fills one counter per selected pool. A scheduled fetch sender acquires the node-wide EgressBudget lock before entering this monitor. If it meets a refresh, it retains the budget lock while waiting, preventing unrelated peers from receiving grants until the size-dependent copy completes.
- Why this runs: RelayServer attaches the installed egress policy and starts BlockFetchServer on that mux. With scheduled egress enabled, each response chunk requests a budget grant. EgressWiring.startPoolRelays refreshes the same credit object's index normally every 1871 seconds. This is an occasional shared egress stall, not a demonstrated continuous throughput bottleneck.
- Second read: Both methods copy the entire resolved relay-address index under the credit monitor; rebuild also allocates and fills one counter per selected pool. EgressWiring supplies a mutable HashMap and repeats refreshes normally every 1871 seconds. RelayServer attaches the shared policy and runs BlockFetchServer, whose serveRange sends blocks through MuxChannel and Mux.writeChunksYielding to awaitScheduled. EgressBudget.acquireScheduled holds its shared lock while serveOrQueue calls Rule.tierAt, which takes the same credit monitor even for local roots. A sender encountering refresh therefore blocks other budget grants while waiting. Cost scales with the relay peer index and selected pool count, not one block. The contention mechanism is confirmed; its duration and throughput impact were not measured.

```java
public synchronized void rebuild(int n, Map<InetAddress, int[]> index) {
    long f = fresh.getAsLong();
    long[] charged = new long[n];
    java.util.Arrays.fill(charged, lockedCharged(f, 0));
    Pools p = pools;
    pools = new Pools(p.generation() + 1, p.indexGeneration() + 1, charged, Map.copyOf(index));
  }

  /** Swap the address index alone: the same pools, relays resolved anew; buckets untouched. */
  public synchronized void reindex(Map<InetAddress, int[]> index) {
    Pools p = pools;
    pools = new Pools(p.generation(), p.indexGeneration() + 1, p.charged(), Map.copyOf(index));
```

#### r4-07-1 Peer teardown scans all queued writers under the block-fetch grant lock

- Round: 4
- Severity: low
- Cost: lock stall
- Grows with: peer table
- Location: `network-mux/src/main/java/com/zw3rk/bean/network/mux/EgressBudget.java:465-476`
- Caller: `network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java`
- Hot path: Peer disconnect → Mux.closeEgressConnection → EgressBudget.Connection.close; contends with BlockFetchServer sends → Mux.writeChunksYielding → awaitScheduled → acquireScheduled.
- Mechanism: Closing one connection traverses both node-wide waiter collections while holding the lock required for every scheduled block-fetch SDU grant. Each close therefore performs O(Qscheduled + Qslice) work that stalls unrelated peers' grants. There is no already-closed early return, so responder and mux cleanup paths repeat the scan even after this connection has no waiters. The cost grows with queued writers across peers during connection churn.
- Why this runs: FullNodeMain installs EgressWiring, whose default positive bandwidth budget enables scheduling. RelayServer attaches that policy at line 1513 and starts BlockFetchServer at lines 1641-1651. Ordinary disconnect reaches the scan through Mux.ingressLoop cleanup and Mux.close; RelayServer responder and connection finally blocks also call Mux.close.
- Second read: Connection.close scans both node-wide waiter collections under the same lock acquired by acquireScheduled at line 530, costing O(Qscheduled + Qslice) across queued peer writers. Neither Connection.close nor Mux.closeEgressConnection skips repeated closes. Opened Mux confirms ingress cleanup and close reach this scan, while scheduled responder writes reach awaitScheduled through writeChunksYielding. Opened RelayServer confirms policy attachment, BlockFetchServer startup, and repeated responder/connection cleanup calls to mux.close. FullNodeMain and EgressWiring install the shared budget, enabled by default. This establishes the peer-scaled lock contention mechanism; runtime impact was not measured.

```java
lock.lock();
      try {
        for (Waiter w : waiters.values()) {
          if (w.conn == this) {
            w.cond.signal();
          }
        }
        for (Waiter w : sliceWaiters) {
          if (w.conn == this) {
            w.cond.signal();
          }
        }
```

#### r5-07-1 Default egress statistics scan queued writers under the block-fetch grant lock

- Round: 5
- Severity: low
- Cost: lock stall
- Grows with: peer table
- Location: `network-mux/src/main/java/com/zw3rk/bean/network/mux/EgressBudget.java:906-913`
- Caller: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/blockfetch/BlockFetchServer.java`
- Hot path: BlockFetchServer.serveRange → MuxChannel.send → Mux.writeSdu/writeChunksYielding → EgressBudget.Connection.awaitScheduled → acquireScheduled. Each outgoing block chunk acquires the same lock at EgressBudget.java:530.
- Mechanism: stats() traverses all Q queued scheduled writers across peer connections while holding the shared egress lock, delaying concurrent block-fetch grants for O(Q) work. Counter-array copies are fixed-size; the waiter traversal supplies the peer-dependent cost. Severity is low because default sampling occurs once per minute; latency impact was not measured.
- Why this runs: EgressSettings defaults scheduling to 250 Mb/s. EgressWiring.java:168-169 starts budget logging whenever scheduling is enabled, and :395-423 calls budget.stats() every 60 seconds even when the optional meter is disabled. This therefore runs on the serving node by default.
- Second read: stats() traverses all queued scheduled writers under the same lock acquired by acquireScheduled at line 530: O(Q) work across peer connections. BlockFetchServer.serveRange sends blocks through MuxChannel.send → Mux.writeSdu → writeChunksYielding → awaitScheduled, reaching that lock for each scheduled chunk. EgressPolicy attaches connections to the shared budget. FullNodeMain starts EgressWiring, whose logger calls budget.stats() every 60 seconds with the optional meter disabled; EgressSettings defaults to 250 Mb/s. The scan scales with queued peer writers, not block size. Actual latency impact is unmeasured.

```java
public Stats stats() {
    lock.lock();
    try {
      long now = clock.getAsLong();
      int[] queued = new int[SLOTS];
      for (Waiter w : waiters.values()) {
        queued[EgressMeter.tierSlot(w.tier)]++;
      }
```

### 08 Tx-submission and peer selection

#### r2-08-3 AwaitAcquire compares the entire unchanged mempool

- Round: 2
- Severity: low
- Cost: asymptotic
- Grows with: mempool
- Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/localtxmonitor/LocalTxMonitorHandler.java:100-105`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/localclient/MempoolTxMonitor.java`
- Hot path: LocalTxMonitorServer receives MsgAwaitAcquire → MempoolTxMonitor.awaitSnapshot → Snapshot.isSameSnapshot → sameByteList.
- Mechanism: For unchanged snapshots at the same slot, isSameSnapshot compares every transaction ID and then every transaction body. The production caller supplies fresh lists and encoded arrays, so identity checks do not avoid the traversal. Each such request incurs O(M + B) comparison work for M transactions containing B encoded bytes.
- Why this runs: NodeToClientServer.java:416-418 installs the monitor on the serving node. LocalTxMonitorServer.java:74-78 dispatches acquired-state Acquire messages to awaitSnapshot. MempoolTxMonitor.java:77-80 constructs a fresh candidate and invokes this equality check before waiting.
- Second read: NodeToClientServer installs this handler, and LocalTxMonitorServer dispatches acquired-state Acquire requests to awaitSnapshot. The handler initially constructs fresh lists and encoded arrays, then compares snapshots. For unchanged content at the same slot, both ID and transaction-body lists are fully compared, costing O(M + B) over the monitored mempool. Unchanged 10 ms polls skip this scan; the initial comparison occurs per AwaitAcquire.

```java
for (int i = 0; i < a.size(); i++) {
        if (!java.util.Arrays.equals(a.get(i), b.get(i))) {
          return false;
        }
      }
      return true;
```

#### r3-08-1 V2 peer joins re-sort all live non-root peers

- Round: 3
- Severity: low
- Cost: asymptotic
- Grows with: peer table
- Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxInboundV2Tiers.java:125-135`
- Caller: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2Server.java`
- Hot path: TxSubmission2Server.pull receives MsgInit → TxSubmission2InboundV2.pull → TxInboundV2Registry.join/place → orderFast.
- Mechanism: For P live non-root sessions, placement sorts all P candidates before taking k winners, costing O(P log P) comparisons and O(P) temporary storage. The comparator recomputes each label's hash and allocates its UTF-8 bytes on every comparison. The default k=20 limits only the output. Each joining session repeats this work while holding the shared registry lock, delaying other V2 registry operations during churn.
- Why this runs: BootConfigStage installs the configured inbound logic, and RelayServer and N2nResponders start live TxSubmission2 responders. When V2 is selected, receiving MsgInit leads to registry.join after the initial delay. Placement runs once per initialized session, on departure, and at tier rotation (293 seconds by default). These are recurring serving-node operations.
- Second read: For positive k, sorting precedes limiting: all P live non-root candidates incur O(P log P) worst-case comparisons and O(P) temporary storage. Each rank calculation hashes newly encoded UTF-8 label bytes (lines 120–121, 142–147). Registry.join holds its lock through place(), which collects all non-root peers and calls orderFast (lines 185–194, 330–345). The opened server receives MsgInit and invokes the V2 loop when V2 and returned-tx binding are enabled (lines 538–549); that loop calls registry.join after its initial delay (lines 140–144). The opened RelayServer starts this responder for live peer connections. Departures and tier rotations also call place(); default k=20 limits output only. This confirms the recurring peer-sized cost, without quantifying runtime impact.

```java
public static List<Ranked> orderFast(int k, long salt, List<Ranked> peers) {
    if (k <= 0) {
      return List.of();
    }
    return peers.stream()
        .sorted(
            Comparator.comparingLong((Ranked r) -> rank(salt, r.label()))
                .thenComparingLong(Ranked::registration))
        .limit(k)
        .toList();
  }
```

#### r4-08-1 Peer-sharing requests rebuild the entire discovered-peer list before limiting replies

- Round: 4
- Severity: low
- Cost: asymptotic
- Grows with: peer table
- Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/peerselection/PeerSharingDiscovery.java:332-343`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/PeerDiscoveryWiring.java`
- Hot path: PeerSharingServer.run → replyFor → PeerDiscoveryWiring.serveInboundPeerSharing callback → dynamicPeers supplier → poolSupplier().get().
- Mechanism: Every inbound share request traverses all P discovered peers and builds socket addresses, host:port strings, a set, and a copied list before the requested reply count is applied. Even a request for one peer incurs O(P) work and temporary space. The pool is capped at max(64, ledgerPeerTarget * 4), so this scales with configured peer capacity rather than accumulating without bound.
- Why this runs: With --peer-sharing-discovery and ledger peers enabled, PeerSelectionStage:273-277 installs the dynamic supplier for inbound sharing. PeerDiscoveryWiring:168-174 invokes this pool supplier; its responder callback at 199-215 evaluates shareSrc.get() before limiting the response. RelayServer:1692-1703 starts PeerSharingServer, whose receive loop invokes that callback for each MsgShareRequest.
- Second read: The supplier traverses the entire discovered-peer pool and constructs strings, a set, and a copied list before any reply limit applies: O(P) work and worst-case O(P) temporary space. Opened PeerDiscoveryWiring:168–174 and 199–215: the inbound callback evaluates shareSrc.get(), which invokes discovery.poolSupplier().get(), before checking n. Also opened PeerSelectionStage:273–277, RelayServer:1692–1703, and PeerSharingServer:66–91 to verify installation and execution for inbound share requests. This path requires discovery enabled and a non-null ledger-peer supplier. The pool is bounded by max(64, ledgerPeerTarget * 4), configured at PeerDiscoveryWiring:141 and enforced during discovery admission. This confirms bounded peer-table scaling, without a measured timing claim.

```java
public Supplier<List<String>> poolSupplier() {
    return () -> {
      long now = nanoTime.get();
      Set<String> out = new LinkedHashSet<>();
      for (PeerAddress p : discovered) {
        if (!coolingOff(p, now)) {
          var sa = p.socketAddress();
          out.add(sa.getHostString() + ":" + sa.getPort());
        }
      }
      return List.copyOf(out);
    };
```

#### r6-08-1 Peer-recency cleanup scans the whole table during chain adoption

- Round: 6
- Severity: low
- Cost: asymptotic
- Grows with: peer table
- Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/peerselection/MutablePeerMetrics.java:132-136`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java`
- Hot path: MultiPeerFollower chain adoption → markServed/markFetched → pruneLapsed
- Mechanism: Above 1,024 tracked peers, every recency update traverses the entire timestamp map. If more than 1,024 peers have contributed within the 90-second window, pruning leaves the map above the threshold and subsequent adoptions repeat O(P) work even when nothing expires. The threshold triggers scanning; it does not cap the table or rate-limit sweeps.
- Why this runs: MultiPeerFollower.java:5139-5141 records delivery and fetched-block recency after successful chain adoption. Both update methods call pruneLapsed synchronously, so qualifying scans run on the sync/adoption path rather than a maintenance task.
- Second read: Successful chain adoption calls markServed and markFetched at lines 5139–5141. Both synchronously invoke pruneLapsed on their respective peer timestamp maps. Above 1,024 entries, removeIf traverses the whole map, removing only timestamps at least 90 seconds old. If more than 1,024 recent peers remain, subsequent updates repeat the O(P) scan; the threshold neither caps entries nor rate-limits cleanup.

```java
private static void pruneLapsed(Map<PeerAddress, Long> stamps, long now) {
    if (stamps.size() > MAX_SERVED_ENTRIES) {
      stamps.entrySet().removeIf(e -> now - e.getValue() >= DELIVER_WINDOW_NANOS);
    }
  }
```

### 09 Node pipeline

#### r1-09-4 Every live-tip peer flush allocates a snapshot of all peer tips

- Round: 1
- Severity: low
- Cost: allocation per item
- Grows with: peer table
- Location: `node-app/src/main/java/com/zw3rk/bean/node/CandidateRegistry.java:141-145`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java`
- Hot path: Chain selection triggered by live-tip RollForward messages.
- Mechanism: candidateTips traverses every registered fragment and allocates a new HashMap entry for every peer with a tip. This costs O(P) traversal and allocations per live-tip peer message, including announcements that do not change the adopted chain. If P peers each announce a new block, those selection calls construct O(P²) map entries in aggregate.
- Why this runs: MultiPeerFollower:4681-4684 flushes immediately when a header reaches its peer's advertised tip. flush calls selection at 4860, and selection calls registry.candidateTips at 4907 before deciding whether a candidate beats the current chain.
- Second read: Live-tip RollForward handling calls flush at lines 4681-4684; flush invokes selection at line 4860. Selection calls candidateTips at line 4907 before deciding whether any candidate wins. Each call traverses all registered fragments and allocates a map entry for each populated peer tip. Thus P populated peers each triggering a flush produce O(P²) aggregate map entries, even when selection keeps the current chain.

```java
public synchronized Map<String, SelectView> candidateTips() {
    Map<String, SelectView> tips = new HashMap<>();
    fragments.forEach((peer, frag) -> frag.tip().ifPresent(tip -> tips.put(peer, tip)));
    return tips;
  }
```

#### r2-09-4 Forged-block identifiers accumulate for the process lifetime

- Round: 2
- Severity: low
- Cost: unbounded retention
- Grows with: retained history
- Location: `node-app/src/main/java/com/zw3rk/bean/node/LocliForgedHashes.java:30-40`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java`
- Hot path: Every producer loop → blockForged callback → LocliForgedHashes.note.
- Mechanism: The static concurrent set retains a hexadecimal hash string and map entry for every distinct locally forged block. There is no capacity, age, or chain-retention eviction; memory grows with lifetime forged-block history. These are retained block identifiers, not complete block bodies. Recording happens even when tracing is disabled.
- Why this runs: ProducerWiring:5346-5349 installs the listener on every producer loop. Its blockForged callback calls note at :624 before the trace-gated emit call. NodeFollower:1225 and MultiPeerFollower:5882 consult the retained identifiers during block fetching.
- Second read: ProducerWiring installs the trace listener on every producer loop and calls note at line 624 before trace-gated emission. ForgeLoop:1775 invokes blockForged during forging. The static set retains each distinct hexadecimal hash without capacity or age eviction; contains does not remove entries. Its only clearing method is clearForTests, with no production caller. Retained memory therefore grows with lifetime locally forged-block history.

```java
private static final Set<String> FORGED = ConcurrentHashMap.newKeySet();

  private LocliForgedHashes() {}

  /** Remember {@code hash}. Null and empty are ignored. */
  static void note(byte[] hash) {
    if (hash == null || hash.length == 0) {
      return;
    }
    FORGED.add(LocliTraceHookup.hex(hash));
  }
```

#### r4-09-2 Rejected-block hash counters accumulate for the follower's lifetime

- Round: 4
- Severity: low
- Cost: unbounded retention
- Grows with: retained history
- Location: `node-app/src/main/java/com/zw3rk/bean/node/RejectedBlockForensics.java:155-163`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/NodeFollower.java`
- Hot path: NodeFollower constructs RejectedBlockForensics before its reconnect loop at line 340. Fetched-block validation failures reach recordBlockRejection at lines 1367-1369, which calls onRejected at line 2038 and then logRateLimited.
- Mechanism: Every distinct rejected block adds a hexadecimal header-hash key and counter to rejectionCountByBlock. The map has no size cap, expiry, or removal, so memory grows O(R) with distinct rejected block identifiers across reconnects. The bounded disk-capture policy does not bound this in-memory history; raw block bodies are not retained by this map.
- Why this runs: Single-peer following records enforced header or block validation rejections without a forensic opt-in flag. Its forensic object survives connection retries, retaining each newly rejected hash for the lifetime of that follower.
- Second read: NodeFollower constructs the forensic object before its reconnect loop and passes it into fetched-block processing. Validation failures call recordBlockRejection, then onRejected and this merge. Each distinct rejected hash retains a map entry across reconnects. The private map has no removal, expiry, or capacity bound; pruning deletes disk captures only. Memory therefore grows with distinct rejection history, not raw block bodies.

```java
private boolean logRateLimited(Rejection r) {
    rejectionsByCause.merge(r.cause(), 1L, Long::sum); // item 4 — every sighting, first or repeat
    long seen = rejectionCountByBlock.merge(HEX.formatHex(r.blockHash()), 1L, Long::sum);
    if (seen == 1L) {
      LOG.log(System.Logger.Level.WARNING, formatRejectionLine(r));
      return true;
    }
    LOG.log(System.Logger.Level.WARNING, formatRepeatLine(r, seen));
    return false;
```

#### r4-09-3 Every forged block scans the connected-consumer table

- Round: 4
- Severity: low
- Cost: asymptotic
- Grows with: peer table
- Location: `node-app/src/main/java/com/zw3rk/bean/node/ConsumerRegistry.java:147-154`
- Caller: `node-app/src/main/java/com/zw3rk/bean/node/DiffusionTracker.java`
- Hot path: ProducerWiring.onForged calls diffusion.register at line 5018. DiffusionTracker.register invokes readyConsumers.getAsInt at line 298; DiffusionWiring binds that supplier to consumers::parkedAtTipCount at line 60.
- Mechanism: Sampling readiness walks all P connected consumers and calls each consumer's synchronized isParked method. Thus each locally forged block incurs O(P) work on the forge callback, even though the event concerns one block.
- Why this runs: StorageStage constructs the shared diffusion telemetry unconditionally at line 259. The producer samples readiness synchronously for each forged block; this is not an off-by-default diagnostic.
- Second read: ProducerWiring's forged-block callback calls diffusion.register, which synchronously invokes readyConsumers.getAsInt at line 298. DiffusionWiring binds that supplier to consumers::parkedAtTipCount, and StorageStage constructs this telemetry unconditionally. Each invocation traverses the connected-consumer table and calls synchronized isParked on every entry, giving O(P) work per forged-block callback.

```java
public int parkedAtTipCount() {
    int parked = 0;
    for (Consumer c : consumers.values()) {
      if (c.isParked()) {
        parked++;
      }
    }
    return parked;
```

## Segments with no confirmed finding

- 02 CBOR and cryptography
