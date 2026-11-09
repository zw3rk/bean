# UPLC & CEK Performance Optimization Backlog (`TODO.PERF.md`)

This document tracks the remaining high-leverage performance optimizations for `plutus-uplc` (flat decoding, CEK evaluation, `PlutusData` CBOR handling, builtin dispatch, and tiered bytecode compilation) that have **not** yet been implemented as of Wave 10 (`86ddf6d8f`).

## Current Baseline (Post-Wave 10, `86ddf6d8f` / `98f0a3f15`)

Measured on calm Apple M1 (`aarch64-darwin-4.lan`):

| Suite | Metric | OpenJDK Temurin 25 (`current-thread`) | OpenJDK Temurin 25 (`as-shipped`) | GraalVM 25 (`current-thread`) | GraalVM 25 (`as-shipped`) | `amaru` (Rust) | `cardano-node` (Haskell) |
|---|---|---:|---:|---:|---:|---:|---:|
| **NDC `uplc-turbo`** (`3,997` scripts × 50 runs) | Pass rate | **100.00% (`3,997/3,997`)** | **100.00% (`3,997/3,997`)** | **100.00% (`3,997/3,997`)** | **100.00% (`3,997/3,997`)** | 99.95% (`3,995/3,997`) | 99.00% (`3,957/3,997`) |
| **NDC `uplc-turbo`** | `cek_us` p50 | **43.9 µs** | **48.4 µs** | **40.5 µs** | **41.0 µs** | 38.0 µs | 43.9 µs |
| **NDC `uplc-turbo`** | `cek_us` geomean | **49.3 µs** | **54.7 µs** | **46.7 µs** | **47.9 µs** | 43.2 µs | 62.6 µs |
| **NDC `uplc-turbo`** | `cek_us` mean | **122.2 µs** | **131.5 µs** | **112.8 µs** | **115.1 µs** | 84.9 µs | 95.4 µs |
| **NDC `uplc-turbo`** | `flat_us` p50 / mean | **17.3 µs / 16.9 µs** | **17.5 µs / 17.2 µs** | **15.8 µs / 16.4 µs** | **16.5 µs / 16.6 µs** | 7.0 µs / 11.1 µs | 15.6 µs / 16.4 µs |
| **NDC `uplc-turbo`** | `(flat+cek)/budget` p50 | **0.289×** | **0.310×** | **0.268×** | **0.275×** | 0.207× | 0.284× |
| **`plutus-vm-benchmark`** (`89` scripts) | Sum / Geomean | **58.65 ms / 365.4 µs** | — | **47.82 ms / 316.9 µs** | — | — | 67.61 ms / 447.6 µs |

---

## Untried Optimizations (Ordered by Expected Impact)

### 1. 64-Bit Word Bit-Buffer & Pre-Interned `Force(Builtin)` AST Nodes in `UplcFlatDecoder`
- **Target**: `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/UplcFlatDecoder.java`
- **Why it matters**:
  - In `uplc-turbo`, Pragma scores `(flat_us + cek_us) / budget_cpu_us`. With `cek_us` p50 down to `40.5–43.9 µs`, `flat_us` (`15.8–17.3 µs` p50) now accounts for **~28% of total median latency**.
- **Proposed changes**:
  - [ ] **1a. 64-bit word bit-buffer (`long bitBuf`, `int bitsInBuf`) in `FlatReader` (`UplcFlatDecoder.java:377`)**:
    - Replace per-bit / per-nibble byte array indexing (`buf[bytePos]` with `bitPos` `0..7`) with a 64-bit register buffer refilled 8 bytes at a time via a big-endian `VarHandle` (`MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN)`), falling back to byte-by-byte refill only on the final `< 8` tail bytes.
    - Turns `readBits(4)` (term tags), `readBits(7)` (builtin tags), `readBit()`, `readNatural()`, and `readFiller()` into branch-light register bit shifts.
  - [ ] **1b. Pre-interned `Force(Builtin)` and `Force(Force(Builtin))` AST nodes**:
    - `UplcFlatDecoder` already interns `Variable(1..N)` and `Builtin(idx)`, but polymorphic builtins (`ifThenElse`, `chooseList`, `headList`, `tailList`, `fstPair`, `sndPair`, `unConstrData`, `trace`, etc.) allocate fresh `Force(Builtin(idx))` and `Force(Force(Builtin(idx)))` records dozens of times per script.
    - Pre-build static tables `FORCE_1_BUILTIN_TERM[idx]` and `FORCE_2_BUILTIN_TERM[idx]` and collapse `Force` over a `Builtin` or `Force(Builtin)` on the decode stack without allocating intermediate `Term.Force` instances.
- **Invariants to preserve**:
  - Exact `VAN_ROSSEM_PV` (`mbHeader = 32`, `mbConstr = 1024`) bounds, `MAX_TERM_DEPTH = 100_000`, `Phase2DecodeFailure` vs phase-1 `IllegalArgumentException` classification, and `requireEndAfterFiller()` trailing-byte rejection.

---

### 2. Zero-Copy CBOR Slice Views in `UplcAst.Const.DataValue` & `BuiltinCbor`
- **Target**:
  - `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/UplcAst.java` (`Const.DataValue`)
  - `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinCbor.java`
  - `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinData.java`
- **Why it matters**:
  - On heavy V2/V3 validator scripts (`C10D28AE21FE`, `7936389A312B`), traversing the `ScriptContext` datum/redeemer via `unConstrData`, `unListData`, `unMapData`, `unIData`, and `unBData` still dominates allocation on the *first* pass over each container before `BuiltinCbor`'s `DECODE_CACHE` warms up.
  - Currently, `DataValue` wraps a standalone `byte[] cbor`, forcing `decodeCborConstr`, `decodeCborList`, and `decodeCborMap` to `Arrays.copyOfRange` every child element's CBOR slice when destructuring a parent container.
- **Proposed changes**:
  - [ ] **2a. Zero-copy `(byte[] buf, int offset, int length)` slice representation for `DataValue`**:
    - Allow `DataValue` to reference a slice `(buf, offset, length)` inside the root `ScriptContext` CBOR `byte[]` without copying child sub-arrays on `unConstrData` / `unListData` / `unMapData`.
    - Key `BuiltinCbor`'s thread-local `DECODE_CACHE` / `LEAF_CACHE` / `SIZE_CACHE` by `(buf identity, offset, length)` or lazily cache the decoded `Const` (`ProtoPair`, `ProtoList`, `IntegerValue`, `ByteStringValue`) and `sizeWords` directly as transient fields on `DataValue`!
  - [ ] **2b. Direct field caching on `DataValue`**:
    - Attaching `transient UplcAst.Const decoded` and `transient long sizeWords` (initialized to `-1`) directly to `DataValue` makes repeated `unConstrData` / `unListData` / `unIData` / `unBData` / `dataSize` calls on the same `DataValue` instance an immediate $O(1)$ field read with zero hash/slot computation and zero cache collisions.
- **Invariants to preserve**:
  - Exact `ExMemory.dataSize` word accounting and byte-for-byte CBOR preservation for `serialiseData` and `equalsData` (including non-canonical integer/chunk forms).

---

### 3. Arity-Specialized Unboxed Builtin Dispatch (`evalBuiltin1` / `evalBuiltin2` / `evalBuiltin3`)
- **Target**:
  - `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/CekMachine.java` (`evalSaturated`, `evalSaturated1`)
  - `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/Builtins.java`
  - `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/CostModel.java`
- **Why it matters**:
  - Even when `CekMachine.runCore` fuses a 2-arg builtin call in place (`fusedApplyBuiltin2`), `evalSaturated` still writes arguments into `SaturatedArgs` (`implements List<UplcAst.Const>`), calls `CostModel.chargeBuiltin(fn, scratch)` (which calls `args.get(i)` and unwraps `IntegerValue`/`ByteStringValue` to compute sizes), and then calls `Builtins.eval(fn, scratch)` (which calls `checkArgCount`, `args.get(0)`, `args.get(1)`, and repeats the same `instanceof` checks).
- **Proposed changes**:
  - [ ] **3a. Fused charge + execute entry points for hot 1-arg and 2-arg builtins**:
    - Add `Builtins.eval1(BuiltinFunction fn, UplcAst.Const a0, CostModel cm)` and `Builtins.eval2(BuiltinFunction fn, UplcAst.Const a0, UplcAst.Const a1, CostModel cm)` for the ~20 hottest builtins:
      - 1-arg: `unConstrData`, `unListData`, `unMapData`, `unIData`, `unBData`, `headList`, `tailList`, `nullList`, `fstPair`, `sndPair`, `lengthOfByteString`, `serialiseData`, `iData`, `bData`, `listData`, `mapData`.
      - 2-arg: `addInteger`, `subtractInteger`, `multiplyInteger`, `divideInteger`, `quotientInteger`, `remainderInteger`, `modInteger`, `equalsInteger`, `lessThanInteger`, `lessThanEqualsInteger`, `equalsByteString`, `lessThanByteString`, `lessThanEqualsByteString`, `appendByteString`, `consByteString`, `indexByteString`, `equalsData`, `constrData`, `mkCons`, `mkPairData`.
    - Unwrap `a0` and `a1` once, charge `CostModel` directly with the unwrapped sizes, and return `CekValue.Con` without touching `SaturatedArgs` or `List<UplcAst.Const>`.
- **Invariants to preserve**:
  - Charge-before-validate ordering (`CostModel.chargeBuiltin` must still execute and throw `BudgetExhausted` before any argument type mismatch or division-by-zero throws `CekException`).
  - Keep `CekMachine.runCore` bytecode size `< 4,500 B` and C2 live nodes well below `MaxNodeLimit`.

---

### 4. `skip16` Pointer in `CekMachine.CekEnvironment` for Deep De Bruijn Lookups
- **Target**: `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/CekMachine.java` (`CekEnvironment`)
- **Why it matters**:
  - `CekEnvironment` unrolls `v0..v3` and maintains a `skip8` pointer, making de Bruijn indices `1..8` fast, but in deeply nested Scott-encoded or Plinth/Aiken validators (`knights`, `merkle-tree`, `coop`, DEX validators), de Bruijn indices frequently reach `16..48`.
- **Proposed changes**:
  - [ ] Evaluate adding a `skip16` pointer (or tuning the skew-binary `jump` spine in `CekEnvironment.lookupDeep`) so indices `17..64` resolve in at most 1–2 pointer hops instead of linear `tail` walking.

---

### 5. 3-Arg Builtin Direct Spine Fusion in `CekMachine`
- **Target**: `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/CekMachine.java`
- **Why it matters**:
  - Slice 5.2 fused **2-arg** builtins (`fusedApplyBuiltin2`), and `ifThenElse` / `chooseList` have `fusedChoice`, but general **3-arg** builtins (`sliceByteString`, `integerToByteString`, `andByteString`, `orByteString`, `xorByteString`, `verifyEd25519Signature`, `verifyEcdsaSecp256k1Signature`, `verifySchnorrSecp256k1Signature`, `expModInteger`, `writeBits`) still allocate intermediate `BuiltinApp` objects and bounce through `FK_APPLY_FUN` / `FK_APPLY_ARG`.
- **Proposed changes**:
  - [ ] Add an out-of-line helper `evalFusedBuiltin3` called when `b.arity() == 3`, `sp >= 2`, and `fk[sp - 1] == FK_APPLY_FUN && fk[sp - 2] == FK_APPLY_FUN` with leaf arguments, charging both leaf steps in exact left-to-right order and invoking the saturated 3-arg builtin directly without allocating intermediate `BuiltinApp` instances.
- **Invariants to preserve**:
  - Exact step-charge order (`arg1` -> `Apply` -> `arg2` -> `Apply` -> `arg3` -> builtin charge) so partial-step `BudgetExhausted` spending is bit-identical to the slow path.

---

### 6. Multi-Node Straight-Line Bytecode Regions in `CompiledRegion` (Level 3 JIT for Repeated Scripts)
- **Target**:
  - `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/CompiledRegion.java`
  - `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/CompiledCek.java`
  - `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/CompiledProgram.java`
- **Why it matters**:
  - For warm/repeated script execution (`plutus-vm-benchmark` and hot DEX/minting validators during chain sync), `scalus-jvm-jit` achieves lower steady-state latency (`25.85 ms` sum vs Bean's `47.82 ms` on GraalVM 25) by compiling UPLC expressions to JVM bytecode ahead of time, at the cost of a ~500 ms compilation warm-up penalty per script.
  - Bean already has `CompiledCek` (Level 2b graph interpreter) and `CompiledRegion` (Level 3 JDK 25 `ClassFile` hidden-class compiler via `MethodHandles.Lookup.defineHiddenClassWithClassData`), which compiles asynchronously on a background daemon thread after `HOT_AFTER_HITS = 32` without stalling cold evaluations.
  - Currently, `CompiledRegion` v1 only emits single-node `OP_LAMBDA` / `OP_DELAY` closure-creation regions (`Step.Value`).
- **Proposed changes**:
  - [ ] Extend `CompiledRegion` to compile hot multi-node basic blocks (`OP_LAMBDA` bodies containing `OP_VAR`, `OP_CONST`, `OP_CALL` / saturated leaf builtins, and `OP_IF` branches) into straight-line JVM bytecode methods that batch-charge each basic block's `CostModel.chargeGroup` and tail-call the next node via `Step.Enter`.
  - [ ] This gives Bean JIT-compiled native speed on hot repeated validators while keeping zero compilation overhead on cold one-shot scripts (`uplc-turbo`).
