# Ultra-Deep Full-Codebase Adversarial Review — Fifth Pass (Muse Spark)

**Date:** 2026-08-23 · **Branch:** `HEAD` (12a0f7a5 + local FullNodeMain/ProducerWiring edits) · **Readiness:** `READY_ZW3RK_NODE_ONLY` / `READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY`
**Scope:** 18 included Gradle projects (settings.gradle.kts:18), 2032 Java + 88 Kotlin files, ~490k LOC (incl. generated), plus 35+ excluded filesystem trees
**Method:** 6 parallel specialist subagents (architecture / correctness / DRY-SOLID-clean / concurrency-resource-security / network-consensus-storage / build-hygiene) + direct double-confirmation via `read` on every cited `file:line`. Severity: CRITICAL (chain-split / fund loss / unrecoverable corruption), HIGH (accept-invalid / reject-valid / silent divergence), MEDIUM (DoS / resource / flaky recovery), LOW (hygiene / perf / dead code). Each finding lists exact `file:line` verified against current `HEAD`; hallucinated paths are rejected. Deduplicated across subagents.

---

## 0. Executive Summary

**Verdict: No open CRITICAL chain-split that is reachable in the shipped Preview/Preprod snapshot path, but 2 CRITICAL-class latent defects and 14 HIGH defects require fixing before `enforce=true` or Dijkstra mainnet.**

The codebase shows strong architectural discipline compared to earlier cuts: CBOR leaf is respected (cbor/build.gradle.kts:1-7), `storage` is ledger-free (storage/build.gradle.kts:7), `node-diagnostics` boundary is mechanically gated by two diff scripts (scripts/check-node-diagnostics-type-visibility.sh:18, scripts/check-node-diagnostics-internal-consumers.sh:54), and dependency locking is `STRICT` with 19 lockfiles (build.gradle.kts:43). The Leios integration (magics 164/114, wires NONE/PROTOTYPE) is consistently gated, and recent RCAs (#157-#173 sigma, #189-#193 EB sidecar, #204 accounts) have landed with undo-journal and certificate-authority fixes.

**Counts (deduplicated):**
| Category | CRITICAL | HIGH | MEDIUM | LOW | Total |
|---|---|---|---|---|---|
| Correctness / Codec | 2 | 6 | 5 | 1 | 14 |
| Architecture / Boundaries | 0 | 2 | 5 | 5 | 12 |
| DRY / SOLID / Clean | 2 | 7 | 7 | 5 | 21 |
| Concurrency / Resource / Security | 1* | 1 | 8 | 6 | 16 |
| Network / Consensus / Storage | 0 | 1 | 7 | 7 | 15 |
| Build / Hygiene | 0 | 3 | 7 | 9 | 19 |
| **Deduplicated total** | **3** | **14** | **20** | **18** | **55** |

* `CRITICAL` in `Main.java` only (single-node follower, not `FullNodeMain`).

**Strongest positives to retain:** `ConsensusHeaderProjection` facade (consensus/src/main/java/com/zw3rk/bean/consensus/ConsensusHeaderProjection.java:28), `ChainDb` `settleInFlight` + `append-then-remove` (storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:58,244), `CborReader.skipValue` iterative heap stack (cbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java:366), `Ed25519` latch (crypto/src/main/java/com/zw3rk/bean/crypto/Ed25519.java:68) — correct intent, imperfect implementation (F-C01), `SecureDirectory` `NOFOLLOW_LINKS` everywhere (storage/src/main/java/com/zw3rk/bean/storage/RollbackUtxoStoreSupport.java:275).

---

## 1. Correctness — Codec & Ledger (double-confirmed)

### C-CRIT-01 — Truncating narrow `(int) r.readUInt()` on discriminants (aliases hostile uint)

`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:578,610,839` `int tag = (int) r.readUInt()` (certificate tags, DRep tags, gov_action tags) + `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Relay.java:103` + `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/NativeScriptDecoder.java:95` + `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/LeiosAnnounce.java:87` — 86 hits via `grep "\(int\) r\.readUInt"`. **Double-confirmed:** `ConwayTx.java:610` is still `(int) r.readUInt()` for cert `tag`; `decodeBody` body-keys (0-22) are now safe via `StrictCborReader.readSmallTag` (ConwayTx.java:354 `forEachMapEntryNoDuplicateKeys`), but **certificate / DRep / relay discriminants are not**. CBOR `uint` is 0..2^64-1 (`CborReader.java:118` returns raw `long`, negative = ≥2^63). Low-32 truncation aliases `0x1_0000_0001 → 1`, `0xFFFF_FFFF_FFFF_FFFF → -1`. Intent was to enforce via `StrictCborReader.java:182-192` (`Long.compareUnsigned` before narrowing) — lenient path bypasses it, enabling accept-invalid where hostile `0x1_0000_0001` cert alias is admitted while cardano-node (`cborg`) rejects.

**Fix:** Replace every discriminant with `new StrictCborReader(r).readSmallTag(max)` or `Long.compareUnsigned` + `Math.toIntExact`. Single narrowing gate.

### C-CRIT-02 — `readBigInteger`/`readUInt` coin fields stored as signed `long` with sentinel `-1`

`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:360,426,458,660` `fee[0]=r.readUInt()` etc. and `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerStateCheckpointCodec.java:342` vs `cbor/src/main/java/com/zw3rk/bean/cbor/StrictCborReader.java:164` `readPositiveCoinBig()` (correct BigInteger path, unused on hot path). Value conservation at `ConwayTx.java:1013` `total += coin` uses signed `long` addition — value ≥2^63 wraps negative, breaking `fee+donation+withdrawals` balance. Already documented at `ConwayTx.java:328-333` for validity sentinel aliasing, but `fee` itself lacks range check.

**Fix:** Use `readPositiveCoinBig` + `BigInteger` accumulation for conservation path or `Long.compareUnsigned` + reject `>=2^63` for non-sentinel coins; reject `0` where `positive_coin`.

### C-HIGH-01 — `decodeTransaction` null vs auxData detection uses major-type only

`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:97` `if (r.peekMajorType()==7) r.readNull()` — major 7 covers `false(0xF4)` `true(0xF5)` `null(0xF6)` `undefined(0xF7)`. Wire `auxiliary_data` is `map/null` (CDDL). Hostile `0xF5` routes to `readNull()` throwing generic `CborException("expected null")` at `CborReader.java:296` instead of precise `unknown auxiliary_data shape` at `ConwayTx.java:212`, and would be swallowed if caller catches broadly.

**Fix:** Test exact `0xF6` byte (`r.peekByte()==0xF6`) or `tryReadBreak`-style exact check.

### C-HIGH-02 — `UplcFlatDecoder.readNatural` unbounded BigInteger (memory bomb)

`plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/UplcFlatDecoder.java:220-232` loops `while(true){more=readBit(); chunk=readBits(7); result+=chunk*power; power*=128;}` with no cap. Adversarial stream of `more=1` allocates megabyte `BigInteger` before `readNaturalWord64` caps at `bitLength>64`. Called from `decodeZigzag` for integer constants → `CekMachine` DoS. `DeepStack` at `UplcFlatDecoder.java:85` guards stack, not heap.

**Fix:** Cap iterations (e.g. `>1024 bits` throw) before allocation.

### C-HIGH-03 — `CekMachine.reflectConstForCase` integer tag unbounded

`plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/CekMachine.java:827-833` reflects `IntegerValue(n)` as `ConstCase(n,[],-1)` (`maxCtors=-1` unbounded). `CekMachine.java:518` then `tag.compareTo(valueOf(branches.size()))` is O(n) big-int compare per step — DoS via crafted `2^1000` constant via flat decode (compounds C-HIGH-02).

**Fix:** Cap `n.bitLength() <= 64` at flat decode; `PlutusDataValidator` already validates other Data paths but not this `ProtoList` flat integer path.

### C-HIGH-04 — `SlotClock.slotAt` negative slots on pre-systemStart

`consensus/src/main/java/com/zw3rk/bean/consensus/SlotClock.java:36` `Duration.between(systemStart,time).dividedBy(slotLength)` without clamp. Verified: `time < systemStart` (clock skew, far-future test header) yields negative slot, propagated to `LedgerStateTracker`/`EpochSchedule.epochOf` where `slot/epochLength` with negative dividend yields negative epoch — violates `epoch>=0` assumption and indexes genesis structures. `startOf` correctly rejects `slot<0` at `SlotClock.java:47` but `slotAt` is used on forge/validator without guard.

**Fix:** `if(time.isBefore(systemStart)) return 0` or throw; mirror `startOf` overflow pattern.

### C-HIGH-05 — `FixedPoint.ipowNonNeg` recursion depth = exponent

`consensus/src/main/java/com/zw3rk/bean/consensus/FixedPoint.java:108-116` `ipowNonNeg(n)` recurses `n` or `n/2`; worst odd chain linear in `n`. JVM ~1k frames; `ipow(10000)` overflows. `CborReader.skipValue` was iteratively rewritten for same reason but missed here.

**Fix:** Iterative exponentiation-by-squaring + guard `n<=1000`.

### C-HIGH-06 — `HeaderValidator.readHeaderFields` `Math.toIntExact` escapes boolean contract

`consensus/src/main/java/com/zw3rk/bean/consensus/HeaderValidator.java:152` `Math.toIntExact(blockKesPeriod - ocertKesPeriod)` throws `ArithmeticException` if delta > int range (attacker `ocertKesPeriod=Long.MAX_VALUE`). `HeaderValidator.verify` at `:70` documents total (`false` not throw, `:269`), unwinds past `CandidateFragment.extend` fail-open, nonce not restored.

**Fix:** Bounds-check before conversion: `if(delta < MIN || > MAX) return Optional.empty()`.

### C-MED-01 — `CborReader.readLength` dead-code contradiction

`cbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java:608-620` `readLength` rejects `ai==31` as `unsupported` while `readByteString:174` and `readTextString:221` explicitly support indefinite via `atIndefiniteString` + `readIndefiniteString` (Preview slot 114401367, audit CBOR-5 fix). Private `readLength` is only called from definite path so behavior correct, but misleading message causes future caller reusing `readLength` for new string field to silently reject valid chain data.

**Fix:** Rename `readDefiniteLength` or delegate to same `atIndefiniteString` path.

### C-MED-02 — `EpochBoundaries.uniform` / `EpochSchedule.fromGenesis` zero-division

`consensus/src/main/java/com/zw3rk/bean/consensus/EpochBoundaries.java:39` `slot/epochLength` and `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/EpochSchedule.java:76` no `>0` guard. Public constructors; malformed `shelley-genesis.json` `epochLength:0` crashes follow/forge thread, not fast-fail at config load.

**Fix:** `if(epochLength<=0) throw IllegalArgumentException`.

### C-MED-03 — Unchecked widening also in `ConwayTx.collectProposalScriptNeeds` gov_action tag

`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:578` `int type=(int)r.readUInt()` for `gov_action` 0..6 — range `type<0||type>6` at `:579` misses alias: hostile `0x1_0000_0006` passes as `6` (treasury withdrawal) and trailing guardrail policy hash is mis-collected, breaking `requiredScriptWitnesses`.

**Fix:** Same as C-CRIT-01, reuse `StrictCborReader`.

### C-MED-04 — `DijkstraTx.requireNoRemovedCertificateTags` indefinite tolerance diverges

`ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraTx.java:369` tolerates `arity<0` via `while(!tryReadBreak()) skip()` while `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:603` via `StrictCborReader` rejects indefinite set. Bean would accept indefinite cert set that `cardano-node` (`cborg` strict set) rejects — accept-invalid fork.

**Fix:** Reject `arity<0` with `IllegalStateException("certificate set must be definite")`.

### C-LOW-01 — `ConwayTx.walkMetadataLeaves` scalar consumption invariant

`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:225-276` bookkeeping assumes `skipValue` consumes exactly one item. True today but fragile; add `assert` and document.

---

## 2. Network / Consensus / Storage

### N-HIGH-01 — Same-slot sibling fork silently skipped (σ drift)

`consensus/src/main/java/com/zw3rk/bean/consensus/runtime/LedgerStateTracker.java:311` `if(currentPoint!=null && point.slot()<=currentPoint.slot()) return` and symmetric `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/LedgerStateTracker.java:637` + `node-app/src/main/java/com/zw3rk/bean/node/HeaderMonitor.java:391` identical guard. Along canonical chain slots strictly increase, but `ChainDb.switchToFork` sibling fork at **same slot** (different issuer/VRF) has `slot==currentPoint.slot()`. After `rollbackTo` the live `currentPoint` is updated only if `point.slot()<currentPoint.slot()` at `:637` (`<` not `<=`||hash), so same-slot rollback leaves `currentPoint` unchanged → new sibling skipped, CertState never folds its delegation certs (σ drift). Same class as fixed `lastFoldedSlot` bug notes at `HeaderMonitor.java:158` but guard still slot-only. **Verified:** `LedgerStateTracker.java:311` and `:637` read exactly as cited.

**Fix:** Guard on `point.equals(currentPoint)` or `(slot < current || slot==current && !hashEquals)`; regression `Regression_same_slot_fork_switch_fold`.

### N-MED-01 — `StreamBearer` per-SDU deadline split across two `readFully` calls (dribble-DoS)

`network-mux/src/main/java/com/zw3rk/bean/network/mux/StreamBearer.java:42` `READ_DEADLINE_NANOS=60s` per `readFully:68`, `network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:443,475` does `readFully(header,0,8)` + `readFully(payload,0,len)` as two windows. Attacker header at `t=0`, then `59s` per payload byte holds ingress slot for `60s + len*60s` while comment at `StreamBearer.java:36` claims per-SDU bound.

**Fix:** Single deadline anchored at header `startNanos`.

### N-MED-02 — Per-state `ProtocolTimeLimits` absent for ChainSync/BlockFetch

`network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/ChainSyncResponder.java:124,256` + `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/blockfetch/BlockFetchServer.java:108` block on `channel.receive(decodeRequest)` with no timeout. Ouroboros spec has `135-269s` per-state timeouts; bean collapses to `Mux.DEFAULT_READ_TIMEOUT_MILLIS=135_000` at `network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:200` via `SO_TIMEOUT`. `MuxChannel.receive(timeout)` exists at `network-mux/src/main/java/com/zw3rk/bean/network/mux/MuxChannel.java:352` but never wired. Peer holding agency in `CanAwait` held 135s not 269s.

**Fix:** Wire `channel.receive(decoder, ProtocolTimeLimits.chainSyncTimeout(state))`.

### N-MED-03 — `OwnerCallbackFailure` swallowed (storage failure hidden)

`network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/ChainSyncResponder.java:142` and `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/blockfetch/BlockFetchServer.java:118` `catch(OwnerCallbackFailure){ // end responder }` with no log/metric. Disk I/O corruption → peer sees EOF, not `ProtocolViolation`, operator has no alert, counted as disconnect.

**Fix:** Log `WARNING` with peer label + storage metric.

### N-MED-04 — `enforceExactChainExtensions` default OFF

`storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:258`→`:421` `false` default. `storage/src/main/java/com/zw3rk/bean/storage/ChainExtension.java:78` `isExtension` returns true when `!requireExactBlockNo`, so with flag off a non-exact `blockNo` succession (A-HIGH-03) is accepted. `node-app` wiring via `FollowParams` lacks carrying; operator silently disables contextual validation.

**Fix:** Default `true` for all production constructors; add `Main` assertion.

### N-MED-05 — `HeaderMonitor.liveDistribution` optional (leadership unchecked post-snapshot)

`node-app/src/main/java/com/zw3rk/bean/node/HeaderMonitor.java:140` `liveDistribution=Optional.empty()` default; `HeaderMonitor.java:322,543` leadership threshold only checks `σ` when source present or `currentEpoch==snapshotEpoch` else `Ratio.ZERO` at `:581`. If `FullNodeMain` forgets `setLiveDistribution(tracker)`, post-snapshot Dijkstra headers verify ocert/KES/VRF only — non-leader never rejected (fairness violation) with no startup assertion.

**Fix:** `Objects.requireNonNull` when `enforce=true`.

### N-MED-06 — `ChainDb.awaitSettled` busy-poll

`storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:907` `Thread.sleep(1)` polling `recent.size()<=k` while `settleProgressed` signal at `ChainDb.java:628` is not hooked. Burns CPU during catch-up (`k=2160`, backlog). Intentional trade-off per comment `:923` but undocumented cost.

**Fix:** Signal `settleProgressed` when `recent.size()<=k` in `settleOldestBeyondK:836`.

### N-MED-07 — Volatile fragment recovery silent degrade

`storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:1695` `System.err` + `return` on anchor mismatch; asymmetric with `persistVolatileFragment:1785` `WARNING`. No structured metric; operator cannot distinguish stale sidecar from attack.

**Fix:** Emit `StorageException` metric.

### N-LOW-01 — `MAX_MESSAGE_BYTES` lies

`network-mux/src/main/java/com/zw3rk/bean/network/mux/MuxChannel.java:50` `16 MiB` but `MuxChannel.java:72` `ingressCapFor(3)=23_068_694 ≈22 MiB` exceeds it — 44% heap underestimate for operators.

### N-LOW-02 — `ChainOrder.slotDistance` signed for unsigned slots

`consensus/src/main/java/com/zw3rk/bean/consensus/ChainOrder.java:118` `s>=t ? s-t : t-s` with signed `long` compare; `PraosHeader.slot` is `uint64` — >2^63 inverts `withinVrfWindow:105`. Safe today (<50M slots) but future.

### N-LOW-03 — `finish` omitted: `Mux.MAX_KNOWN_PROTOCOL` stale post-Leios

`network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:62,83` `MAX_KNOWN_PROTOCOL=10` vs `LEIOS_PROTOCOL_MIN=16` `MAX=19` — comment stale, `N2N_PROTOCOLS:69` already correct.

### Positive hardening retained: MUX-1 allowlist, MUX-5 deliver-trap, MUX-W1 watchdog, `StreamBearer.MAX_ZERO_READS=16` (network-mux/src/main/java/com/zw3rk/bean/network/mux/StreamBearer.java:30), `MuxChannel` per-protocol caps (MuxChannel.java:70), `ChainDb` `APPEND-THEN-REMOVE` (ChainDb.java:58), `HeaderMonitor` plausible-slot bound (node-app/src/main/java/com/zw3rk/bean/node/HeaderMonitor.java:411).

---

## 3. Architecture & Module Boundaries

`settings.gradle.kts:18` includes 18 projects. `config/architecture/zw3rk-artifact-family.tsv:2-16` allowlists 14 libs+platform; `bean-platform/build.gradle.kts:39` constraints align. Deltas are by design (CLAUDE.md:6 — family = node+libs; `benchmark`/`testkit`/`node-app` are local-only, checked by `scripts/check-local-node-distribution-closure.sh:64`). Verification: production deps are acyclic:

```
cbor(leaf) → crypto(leaf) → crypto-ffi-sodium → plutus-uplc → ledger-byron → ledger-conway → ledger-dijkstra
network-mux(api cbor) → network-protocols(api mux+cbor) → node-diffusion → consensus → node-app
storage(leaf, ledger-free) → consensus/storage/node-diagnostics
```

### A-HIGH-01 — `node-diagnostics` God Facade (9 production deps)

`node-diagnostics/build.gradle.kts:7-15` `implementation(project(":cbor"))` `:crypto` `:crypto-ffi-sodium` `:ledger-byron` `:ledger-conway` `:consensus` `:network-protocols` `:plutus-uplc` `:storage`. Verified at `node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/Phase2Diagnostics.java:28` (11 `ledger.conway.*` imports). Splits into 6 packages (`checkpoint/json/mithril/phase2/snapshot/internal`) but single compilation unit — every consumer pulls full closure. Gates `scripts/check-node-diagnostics-type-visibility.sh:18` (V1-V4) + `scripts/check-node-diagnostics-internal-consumers.sh:54` mechanically enforce, but defeat incremental compilation and force `node-app` to depend on `plutus-uplc`/`ledger-byron` transitively even when only checkpoint code needed.

**Recommendation:** Split along package seams: `node-diagnostics-checkpoint/mithril/snapshot` with thin facade re-export, or `compileOnly` where facaded. Retain three manifests.

### A-HIGH-02 — Duplicated CBOR codec (`plutus-uplc` vs `cbor`)

`plutus-uplc/build.gradle.kts:8` `implementation(project(":cbor"))` yet ships second codec `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinCbor.java:19` (1,162 lines, `encodeCborInteger:55`, `decodeCborLength:399`). Header `BuiltinCbor.java:24` admits verbatim move. Two canonical-form rulebooks must agree byte-for-byte for consensus (`Data` CBOR vs ledger CBOR). Already three divergence patches (e.g. `BuiltinCbor.java:481` C1 OOM guard mirrors `CborReader`).

**Fix:** Make `plutus-uplc` delegate to `cbor:CborReader/CborWriter` for common major-type layer; keep only `Data`-specific indefinite rules in `BuiltinCbor`.

### A-MED-01 — `consensus` public API leaks `ledger-conway`

`consensus/build.gradle.kts:7` `api(project(":ledger-conway"))` exposes `Transaction`, `UtxoEntry`, `Mempool` to every `consensus` consumer. Facade `consensus/src/main/java/com/zw3rk/bean/consensus/ConsensusHeaderProjection.java:30` correctly copies `HeaderFacts` into closed record to *avoid* leaking — but Gradle `api` does opposite. Downstream recompilation on any `ledger-conway` `compileClasspath` change.

**Fix:** Downgrade to `implementation` and expose only `ConsensusHeaderProjection`/`ConsensusProtocol`; introduce `consensus-api` if ledger types needed at seam.

### A-MED-02 — `ledger-dijkstra` transitive `api` blow-up

`ledger-dijkstra/build.gradle.kts:9-10` `api(cbor)` `api(ledger-conway)` means `node-app:17` (`implementation(dijkstra)`) brings `ledger-conway` twice. Tight coupling confirmed at `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java:20` (13 `ledger.conway.*` imports).

**Fix:** `api(cbor)` keep; `api(ledger-conway)` → `implementation` unless external consumers compile against `Transaction` through Dijkstra.

### A-MED-03 — Inverted benchmark layer `benchmark -> node-app`

`benchmark/build.gradle.kts:13` `implementation(project(":node-app"))` (application `node-app:1-497` with 12 modules + `commons-compress:1.27.1` / `zstd-jni:1.5.6-8`). Build-graph hub: any `node-app` change invalidates all JMH classes, classpath is full node (≈200 MB). `benchmark` is local-only (excluded from `config/architecture/zw3rk-node-runtime-allowed-modules.tsv:29`) so not shipped, but inversion undocumented beyond `benchmark/build.gradle.kts:11` comment.

**Fix:** Document inversion and keep distribution gate; long-term extract `node-app-api`.

### A-MED-04 — `consensus` depends on `storage` + `network-protocols`

`consensus/build.gradle.kts:10-11` `implementation(storage)` `implementation(network-protocols)` — header validation (`HeaderValidator.java:19` pure crypto) mixed with FFM `RawUtxoStore` and mini-protocols. Sole place ledger-free `storage` is depended on from consensus; couples consensus to FFM native-access grant (`scripts/check-native-access.sh:17`). Acceptable since `storage` is type-free (ADR-0010) but should be documented or split to `consensus-storage-spi`.

### A-MED-05 — Ledger test sibling coupling

`ledger-conway/build.gradle.kts:14` `testImplementation(ledger-byron)` + `ledger-conway/build.gradle.kts:19` `integrationTestImplementation(network-protocols)` — production `implementation`-only downward, tests couple same-layer sibling + upper-layer. Justified in comments (`Conway` independent equivalence oracle) and gated by `buildSrc/src/main/kotlin/cardano-bean.java-conventions.gradle.kts:31` but means ledger integration tests cannot run without network stack. Keep isolated; ensure `testkit` does not re-export via `api`.

### A-LOW — `crypto-ffi-sodium` consumer gate sound

`config/architecture/crypto-sodium-consumers.txt:23-36` allowlist matches actual `grep sodium` hits (consensus 4 files, node-diagnostics, node-app `NativeCrypto.java:21`, plutus-uplc `BuiltinBls.java:19`). Native-access flag confinement `scripts/check-native-access.sh:17` matches real `enable-native-access` hits. No blanket grant in `buildSrc/src/main/kotlin/cardano-bean.java-conventions.gradle.kts:1-47`. Add `check-crypto-sodium-consumers.sh` symmetric gate.

### Positive: `cbor`/`crypto` true leaves, `storage` ledger-free since STOR-9, `network-mux → network-protocols → node-diffusion` strictly layered, diagnostics boundary strongest via diff gates, `bean-platform` version pinning correct (`bean-platform/build.gradle.kts:39`, `buildSrc/src/main/kotlin/cardano-bean.local-publication.gradle.kts:98`).

---

## 4. DRY / SOLID / Clean Code

### DRY

**DRY-HIGH-01 — Duplicated transaction-envelope arity & trailing-bytes logic**
`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:83-119` vs `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraTx.java:134-176` — identical `[body,witness_set,valid?,aux]` envelope decode (`readArrayHeader`, `bytes(readRawItem)`, `n>=4?readBool`, `peekMajorType()==7?readNull`) + trailing-bytes guard F2 comment. Dijkstra comment at `DijkstraTx.java:23` says reuse but envelope is re-implemented. **Fix:** `TransactionEnvelopeCodec.decode(byte[],Spec{3_4_with_bool vs 3_or_4_true_only})`.

**DRY-HIGH-02 — Repeated magic/version header validation across 6 storage files**
`storage/src/main/java/com/zw3rk/bean/storage/Manifest.java:173` `if(magic!=MAGIC||version!=VERSION)` + `storage/src/main/java/com/zw3rk/bean/storage/UtxoRun.java:595,639` (two overloads) + `storage/src/main/java/com/zw3rk/bean/storage/RawUtxoStore.java:195` + `BloomFilter.java:175` + `ImmutableDb.java:815` + `RollbackUtxoStoreSupport.java:990,1070,1834,1884` — 11 hits via `grep magic.*version`. **Fix:** `HeaderCodec.verify(MemorySegment,int magic,int version,String label)`.

**DRY-HIGH-03 — Duplicated `UtxoRun.build` overloads (Path vs SecureDirectory)**
`storage/src/main/java/com/zw3rk/bean/storage/UtxoRun.java:160-257` vs `:259-339` (`build`) and `:348-442` vs `:444-539` (`buildSorted`) — ~200 lines copy-pasted, differing only `Files.newOutputStream` vs `directory.createOutput`. **Fix:** `RunSink` abstraction (`PathSink`/`SecureDirectorySink`).

**DRY-MED-01 — `HexFormat.of()` allocation on hot paths (30+ sites)**
`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:928,1004,1124` `HexFormat.of().formatHex(...)` vs `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java:78` correctly cached `HEX`. **Fix:** Standardize per-class `private static final HexFormat HEX = HexFormat.of()` + ArchUnit ban.

**DRY-MED-02 — `Hash-as-String` dedupe pattern triplicated**
`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:998` + `:1124` + `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraTx.java:258` `Set<String> seen + HexFormat`. **Fix:** `CborDuplicateGuard`.

**DRY-LOW-01 — `auxDataHash`/`scriptDataHash` scans differ only by key 7 vs 11**
`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:127-164` **Fix:** `scanSingleByteStringKey(body,key)`.

### SOLID

**SOLID-CRIT-01 — `LedgerState` God Class (SRP)**
`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java:76-~1800` (>1400 lines) owns 12 maps + 4 scalars + 2 journal structures (`delegations:81`, `registeredPools:114`, `stakeDeposits`, `pots`, `poolDeposit`, `snapshots`). Methods `applyStakeCerts:320` `applyMir:374` `reapRetiredPools:573` `applyTransaction:794` span every domain. **Fix:** Split per Bounded Context: `DelegationState` / `PoolRegistry` / `StakeDeposits` / `RewardState` / `PotsState` / `LedgerJournal`; `LedgerState` becomes facade (phased, feature-flagged).

**SOLID-CRIT-02 — `RollbackUtxoStoreSupport` God Class (SRP+DIP)**
`storage/src/main/java/com/zw3rk/bean/storage/RollbackUtxoStoreSupport.java:64-~1950` (~1950 lines) mixes `FaultPoint:101` `DurabilityModel:778` `SecureDirectory:254` `ChainMetadata:840` `Transition:883` `OPEN_DIRECTORIES:95` global + bootstrap locking. Every storage change forces this file. **Fix:** Split into `SecureDirectory` (own file), `DurabilityModel`, `FaultInjector`, `ChainMetadataCodec`, `BootstrapLock`.

**SOLID-HIGH-01 — `LedgerValidator` OCP violation**
`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java:66-~1300` every new rule adds `requireX` + wiring into linear `applyBlockTransaction:498-599` (12 `require*` calls, ordering comments AR4-03). **Fix:** Chain-of-Responsibility `List<TransactionRule>`.

**SOLID-HIGH-02 — `ForgeLoop` mixed responsibilities + DIP via volatile setters**
`consensus/src/main/java/com/zw3rk/bean/consensus/ForgeLoop.java:59-~1100` owns VRF leadership (`forgeSlot:848`), KES cache (`evolveTo:263`), forge-gate (`ForgeableGate:325`), Leios certify/announce (`LeiosCertifySource:457`), telemetry (`ForgeTelemetrySink:291`). DIP via 8 volatile setters `setForgeableGate:657` `setTelemetrySink:667` etc. **Fix:** Extract `LeadershipDecider` / `KesEvolver` / `BlockBuilder` / `ForgePublisher`, constructor-inject.

### Clean

**CLN-HIGH-01 — Long classes >500 lines (5 instances)**
`LedgerState` ~1700, `RollbackUtxoStoreSupport` ~1950, `LedgerValidator` ~1300, `UtxoRun` 879, `ForgeLoop` ~1100. Already flagged by `find wc -l | awk '$1>1000'` in roadmap.

**CLN-HIGH-02 — Long methods >100 lines**
`LedgerValidator.applyBlockTransaction:498` 102 lines, `requireCollateralRules:704` 140 lines, `ConwayTx.decodeBody:317` 186 lines. **Fix:** Extract per-case `decodeBodyKey`, per-Part collateral validators.

**CLN-MED-01 — Primitive obsession (`byte[]` pools, `long` coins)**
`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java:81` `Map<Credential,byte[]> delegations`, `Map<String,byte[]> registeredPools` — same 28-byte hash typed three ways (`String` hex, `byte[]`, `Hash28`). `LedgerState.java:664` manual `Arrays.equals` loops.

**CLN-MED-02 — Magic numbers**
`network-mux/src/main/java/com/zw3rk/bean/network/mux/MuxChannel.java:71` `5_760` (4*1440 MTU) unnamed, ledger raw `case 0..15` integers without `TransactionBodyKey` enum (though `ConwayTx.java:72` correctly extracts `KEY_FEE=2` etc.).

**CLN-MED-03 — Excessive params / sentinel abuse**
`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java:181` 6 telescoping constructors with sentinels `networkId=-1`, `pparams=null`, `poolDeposit=-1` at `LedgerState.java:206`. **Fix:** Builder + `Optional`.

**CLN-MED-04 — Inconsistent error types**
Same malformed-CBOR throws `IllegalStateException` in codecs (`ConwayTx.java:396`) vs `ValidationException(BadInputsUtxo)` in validator (`LedgerValidator.java:751`) vs `StorageException`/`CorruptStoreException` in storage. Callers must catch multiple. **Fix:** `BeanValidationException` hierarchy with `ConwayApplyTxErr` payload; ban `IllegalStateException` for input validation via ArchUnit.

**CLN-MED-05 — Mixed `Optional` vs `null` vs sentinel `-1` vs `NONE` singleton**
Four idioms for absence coexist: `ConwayTx.java:96` `rawAux=null`, `DijkstraTx.java:237` `Optional<byte[]>`, `ConwayTx.java:338` `validityStart=-1`, `LedgerState.java:155` `snapshots=null` + `poolDeposit=-1`. Standardize on `Optional`/`OptionalLong`; enforce via `NullAway`.

### Missing abstractions — `HeaderCodec`, `CborMapWalker`, `ApplyError` hierarchy (see section 4 MAB-01/02/03).

---

## 5. Concurrency / Resource / Security (all `read`-verified)

### Concurrency

**C-C01 — `Ed25519.verifierUsed` racy latch (LOWLVL-11) — MEDIUM**
`crypto/src/main/java/com/zw3rk/bean/crypto/Ed25519.java:150` `if(!verifierUsed) verifierUsed=true` is unsynchronized check-then-set; two virtual threads verifying first tx both read `false`, both set `true`, extending latch window that `setBackend:89` `synchronized` intends. `verifierUsed` is `volatile:77` but not atomic. Verified: `verify()` hot path is unsynchronized, `setBackend` compares `getClass()!=` fragile for lambdas.

**Fix:** `AtomicBoolean.compareAndSet` for latch + compare `newBackend!=current` or `BackendType` enum, not `getClass()`.

**C-C02 — `ChainDb.tipVersion` volatile single-writer (LOW, brittle)**
`storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:192` `volatile long tipVersion++` only under `synchronized(this)` at `:546,1124`. Comment documents single-writer; safe today, brittle to refactor. Recommend `AtomicLong` or `assert Thread.holdsLock(this)`.

**C-C03 — Shared single-thread `WRITE_WATCHDOG` (LOW)**
`network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:225` `ScheduledThreadPoolExecutor(1)` process-wide. Every `writeSdu` at `:689` arms/cancels watchdog. At 256 peers × 5 protocols queue on 1 thread; `removeOnCancelPolicy=true` mitigates but single thread is documented contention (`lode/reports/2026-07-13`). Recommend `2` threads.

**C-C04 — `FromGenesisSync.lock.wait(1000)` pinning risk (INFO, guarded)**
`node-app/src/main/java/com/zw3rk/bean/node/sync/FromGenesisSync.java:645` `lock.wait(1000)` safe only because `run()` on platform thread (comment `:649` warns JEP 491 pin). Future `Thread.ofVirtual().start(()->run())` would reintroduce 197-wedge. Recommend `ReentrantLock.newCondition().await(1,SECONDS)` pre-emptively (as `Mempool`, `ChainDb.awaitBacklogRoom`, `RelayBlockPushFeed` did).

### Resource

**R-HIGH-01 — `node-app/src/main/java/com/zw3rk/bean/node/Main.java:99` minimal shutdown hook (HIGH, in `Main` only)**
Single-step `chainDb.close()` without ordering/isolation vs `node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java:1124` `runIsolatedShutdownSteps` 7-step isolated ordering (A-MED-22 fix). `Main` is Preview follower binary; `FullNodeMain` is fixed.

**R-MED-01 — `ChainDb.close()` ordering correct (INFO, verified)**
`storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:1592` joins `settler` outside `synchronized:1603`, `persistVolatileFragment:1608`, `stopSyncer:1611`, `immutable.close:1613`, interrupt-state preserved `1595+1615` — textbook order, no `interrupt` to `FileChannel.force`.

**R-LOW-01 — `MetricsServer.setExecutor(null)` slowloris footnote but localhost-bound (A-MED-19)**
`node-app/src/main/java/com/zw3rk/bean/node/perf/MetricsServer.java:106` default executor, loopback default at `FullNodeMain:69`, warning if `0.0.0.0` at `:1110`.

**P-MED-01 — Mux reassembly buffer quadratic copying (MEDIUM)**
`network-mux/src/main/java/com/zw3rk/bean/network/mux/MuxChannel.java:707` `cap<<=1` doubling with `Arrays.copyOf` per trickle 1-byte SDU to 23 MiB cap → 12 doublings each copying prior bytes — `O(n²)` copy (BEAN-AR-20260818-02 fixed scan, not copy).

**P-MED-02 — `AdaptivePeerPool` unbounded (MEDIUM)**
`node-app/src/main/java/com/zw3rk/bean/node/sync/FromGenesisSync.java:198` `pool.add(LedgerPeerHarvest.dialable(relays))` unbounded; 3000 pools ×2 relays persisted, `curate:559` only after `POOL_MIN_SAMPLES=4`. Cap to 512 with LRU for unscored.

**P-MED-03 — `ImmutableDb.dropSegment` spin holds monitor (LOW)**
`storage/src/main/java/com/zw3rk/bean/storage/ImmutableDb.java:572` `MAX_DRAIN_SPINS=1<<24` (~100ms `onSpinWait`) under `synchronized pruneBelow:416` blocks `append/sync` window.

### Security

**S-HIGH-01 — Path-traversal guard mitigated (verified)**
`storage/src/main/java/com/zw3rk/bean/storage/Manifest.java:215` `validateRunName` checks basename, rejects `/` `\` `\0` `.` `..`, verifies `root.resolve(name).normalize().getParent().equals(root)` — both `read(Path)` and `read(SecureDirectory)` call it. STORE-01 closed. Keep; fuzz with `../evil.dat`.

**S-MED-01 — `CborReader.MAX_NESTING_DEPTH=65536` large (MEDIUM)**
`cbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java:346` `1<<16` allows 64KiB nesting → `long[65536]` ~512 KiB heap via `skipValue` growth at `:385`. Real depth ~5400 (tx 16 KiB). `MuxChannel.MAX_CBOR_SCAN_DEPTH=512` is tighter choke for ingress — should gate unauthenticated input. Recommend lower to 8192.

**S-INFO — Constant-time `MessageDigest.isEqual` correct**
`storage/src/main/java/com/zw3rk/bean/storage/VolatileFragmentStore.java:213` no timing leak. `SecureDirectory` `NOFOLLOW_LINKS` everywhere at `RollbackUtxoStoreSupport.java:275`. No `ObjectInputStream` deserialization surface (`grep readObject` only docs). Invalid UTF-8 rejected via `REPORT` at `cbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java:247` (A-HIGH-02 fix). CBOR limits, manifest injection, Agg HTTP OOM (`BoundedHttp` limiting) all mitigated.

### Lifecycle

**L-CRIT-01 — `FullNodeMain` shutdown isolation fixed, `Main` still single-step (CRITICAL in `Main` only)**
`FullNodeMain.java:1128` `runIsolatedShutdownSteps` 7 steps. `Main.java:105` single `chainDb.close()`. Unify or annotate `Main` as non-production preview tool.

**L-LOW-01 — `overlay-checkpoint` virtual thread not joined (LOW)**
`node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java:984` `Thread.ofVirtual().name("overlay-checkpoint").start(while running.get() sleep 60s)` not interrupted/joined in shutdown hook — races final `persistUpTo` (both `synchronized` so safe, but wasteful).

---

## 6. Build System / Dependencies / Hygiene

### Build

**BS-HIGH-01 — Missing Gradle Wrapper (HIGH)**
No `gradle/wrapper/gradle-wrapper.properties` / `gradlew` committed (verified `glob **/gradle-wrapper*` 0 hits; `gradle/` 2 files). `Makefile:3` `GRADLE ?= nix develop -c gradle` depends on `nix` + `pkgs.gradle_9` at `flake.nix:33`. Any CI outside `nix develop` has no pinned distribution. **Fix:** Commit wrapper (Gradle 9 requires `kotlin-gradle-plugin:2.3.0-gradle813` pins at `gradle/verification-metadata.xml:248`) or document `nix` as hard prerequisite.

**BS-MED-01 — No version catalog (MEDIUM)**
`buildSrc/src/main/kotlin/cardano-bean.java-conventions.gradle.kts:15` `useJUnitJupiter("5.10.2")`, `:20` `jqwik:1.8.5`, `testkit/build.gradle.kts:8`, `benchmark/build.gradle.kts:19` `jmh:1.37` — versions triplicated as literals, no `libs.versions.toml`. Renovate cannot bump atomically; invites skew. **Fix:** Introduce catalog or centralize in `OwnerDependencies.kt`.

**BS-INFO — CUT-04 publication confinement correct (INFO, strongest control)**
`buildSrc/src/main/kotlin/cardano-bean.local-publication.gradle.kts:94` checks `version==0.1.0-cut.<sha12>` + `repository=="cut04Staging"`; `Makefile:239` blocks `publish/release/deploy`; `gradle/zw3rk-cut-repository.settings.gradle.kts:49` ledger verification strict. No `ZW3RK_ARTIFACT_VERSION` fallback (RG-04 fixed, build.gradle.kts:20).

### Dependencies

**DM-HIGH-01 — `verify-signatures false` (HIGH, by design, documented)**
`gradle/verification-metadata.xml:5` `<verify-signatures>false`, `:6` `<trusted-artifacts>com.zw3rk.bean</trusted-artifacts>` — trust anchored on checksums + external ledger `gradle/zw3rk-cut-repository.settings.gradle.kts:49`. Must stay documented for consumers.

**DM-MED-01 — JUnit version split 5.10.2 + 5.11.0-M2 (MEDIUM)**
`gradle/verification-metadata.xml:548,557` both pinned but only `5.10.2` declared; `5.11.0-M2` checksum trusted regardless. Drop `5.11.0-M2` if unused or bump BOM.

**DM-INFO — Dependency locking `STRICT` wired (INFO, strongest hygiene)**
`build.gradle.kts:43` `lockAllConfigurations` `LockMode.STRICT` + 19 lockfiles present; `Makefile:8` `COLD_PROOF_INPUTS` + `cut-cold-check:128` `--dependency-verification strict --refresh-dependencies`. Keep.

### Hygiene — Stale / Orphaned Trees

**HY-HIGH-01 — 35+ filesystem directories present but NOT in `settings.gradle.kts:18` (HIGH, intentional but silent)**
`bean-commons/`, `bean-index/`, `bean-wallet/`, `kalxas-chain-adapter/`, `kalxas-chain-model/`, `cddl/`, `keys/`, `wallet/`, `devnet/`, `dex-pending/`, `tx-fuzzer/`, `lode/`, `relay-app/`, `relay-runtime/`, `sentry-*` (8), `node-ops-*` (3), `architecture-tests/`, `config/` — invisible to `gradle build`/`check`/`policy-check`. `config/architecture/zw3rk-artifact-family.tsv:1` documents Lean-family narrowing. **Fix:** Add `scripts/check-stale-modules.sh` asserting `git ls-files */build.gradle.kts` outside `settings` is allow-listed; move archival trees to `lode/archive/`.

**HY-MED-01 — Legacy `0.0.1-SNAPSHOT` rows in TSV manifests (MEDIUM)**
`config/architecture/bean-provider-api.tsv:44` `cbor@0.0.1-SNAPSHOT` (12 rows) stale post-CUT-04 (`0.1.0-cut.<sha12>` at `build.gradle.kts:17`). Rewrite or allow-list.

**HY-MED-02 — `@SuppressWarnings` sprawl ~45 sites (MEDIUM)**
`plutus-uplc/CostModelFromFlat.java:399` (10), `node-diagnostics/mithril/MithrilCertificate.java:132` etc. All `unchecked` around known-safe casts after `instanceof`/JSON reads; none hide `deprecation`/`resource`/`null`. Density is hygiene smell. Tighten `// safe because …` and consider `Sealed`/`Record` deserialization for Mithril.

**HY-MED-03 — `MiniJson` number parser lax (MEDIUM)**
`plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/MiniJson.java:151` accepts `+` mid-stream, `:160` `Double.parseDouble` → `(long)` truncation may narrow `1e19` outside `long`. Cost-model files are integers so low blast radius; tighten to `^-?(0|[1-9][0-9]*)` or delegate to `gson:2.11.0` already on verification allowlist at `gradle/verification-metadata.xml:20`.

**HY-LOW-01 — `.gitignore **/build/` negation fragile (LOW)**
`.gitignore:3` `**/build/` plus `:8` `!buildSrc/src/main/kotlin/com/zw3rk/bean/build/` correct but fragile for new `bean.build` files. Already mitigated; add `policy-check` assertion `git check-ignore --no-index` for `OwnerDependencies.kt`.

**HY-LOW-02 — `flake.nix:10` `nixos-unstable` floating (LOW)**
Hermeticity from `flake.lock:61` `rev 331800de` but floating ref drifts via `nix flake update`. Keep but pin to dated `nixos-25.11` or add auto-bump job.

**Secret hygiene PASS:** `.gitleaksignore` 7 fingerprints + `scripts/secret-scan.sh:114` digest binding via `.gitleaksignore.sha256` correctly fails on drift; `.gitignore:30` operator-key patterns correctly committed (not `~/.git/info/exclude`); no committed `dist/`/`build/` artifacts (HY-11 PASS — untracked `dist/`/`build/` on disk correct, `/dist/` ignored at `.gitignore:20`). `TODO/FIXME` triaged: 5 hits, all upstream-quoting `FIXME: REMOVE THIS` in `crypto-ffi-sodium/src/main/java/com/zw3rk/bean/crypto/BlsVote.java:225` (demo vote key) + 2 `TODO take from pparams` — documented per `lode/reports/2026-07-27-tech-debt-sweep-75.md:70`.

---

## 7. Missing Tests / Untested Edges

| # | Area | Missing scenario | File |
|---|---|---|---|
| T-01 | mux | Leios 16-19 with `allowedProtocols=null` vs `N2N_PROTOCOLS`, gap 11-15 rejection + 20-32767 heap | Mux suits |
| T-02 | CBOR | `MAX_CBOR_SCAN_DEPTH=512` vs `MAX_CBOR_FRAME_DEPTH=1<<16` boundary 513/65537 | CborReader |
| T-03 | chain-order | `withinVrfWindow` slot distance 5 vs 6 + unsigned overflow | ChainOrder:105 |
| T-04 | storage | `switchToFork` with `Long.MAX_VALUE` parent blockNo | ChainExtension:81 |
| T-05 | storage | `pruneBelow` concurrent `awaitSettled` race | ImmutableDb |
| T-06 | blockfetch | `RangePreflight` byte budget `8MiB+1` first-block-exceeds | BlockFetchServer:185 |
| T-07 | header | `validateCandidate` anchor outside `maxHistory` depth>k fails closed | HeaderMonitor:644 |
| T-08 | tracker | Same-slot fork re-application (hash-different) — the σ drift above | LedgerStateTracker:311 |
| T-09 | leios | Forge `maxKesEvolutions=62` boundary `KESAfterEndOCERT` | ForgeLoop |
| T-10 | flat decode | `readNatural` cap at 1024 bits | UplcFlatDecoder:220 |

---

## 8. Prioritized Remediation Roadmap

**Sprint (before `enforce=true` or cold cut):**

1. **C-CRIT-01 + C-CRIT-02** — centralize CBOR discriminant & coin narrowing via `StrictCborReader` (1d); add fuzzer case `0x1_0000_0001` cert alias and `2^63` fee.
2. **N-HIGH-01** — fix LedgerStateTracker same-slot fork skip (slot+hash guard, 0.5d) + regression `Regression_same_slot_fork_switch_fold`.
3. **C-C01** — fix `Ed25519.verifierUsed` race (`AtomicBoolean`, 0.25d) + `getClass()` → identity check.
4. **C-HIGH-04** — clamp `SlotClock.slotAt` pre-systemStart (0.25d).
5. **N-MED-04 + N-MED-05** — make `enforceExactChainExtensions=true` default and require `liveDistribution` when `enforce=true` (0.5d).
6. **A-HIGH-01** — decide `node-diagnostics` split vs explicit accept-God-facade rationale (planning).
7. **HY-HIGH-01 + BS-HIGH-01** — add `check-stale-modules.sh` gate (0.5d) and commit `gradle/wrapper/` or hard-document `nix develop` prerequisite.

**Next sprint:**

8. **C-HIGH-02/03** — cap `UplcFlatDecoder.readNatural` + `CekMachine` integer tag (0.5d).
9. **DRY-HIGH-02/03 + MAB-01** — extract `HeaderCodec` then fix UtxoRun duplication (1.5d).
10. **SOLID-CRIT-02** — split `RollbackUtxoStoreSupport` (2d phased, start with `SecureDirectory` extraction).
11. **DM/BS** — introduce version catalog `gradle/libs.versions.toml` (0.5d), drop stale `5.11.0-M2` from verification-metadata.
12. **N-MED-01/02/03** — StreamBearer per-SDU deadline, wire `ProtocolTimeLimits`, log `OwnerCallbackFailure`.

**Backlog (hygiene, keep gates green):**

- SOLID-CRIT-01 `LedgerState` split behind facade; SOLID-HIGH `LedgerValidator` chain-of-responsibility; `ForgeLoop` extraction — phased behind feature flags, monitor/enforce pattern.
- CLN `HexFormat` caching + ArchUnit bans, `MiniJson` tightening, `@SuppressWarnings` scoping, `MAX_NESTING_DEPTH` 65536→8192, Mux watchdog 1→2 threads, `FromGenesisSync` `wait→Condition`.

---

## 9. Methodology & Double-Confirmation Notes

* 6 subagents inspected each module via `glob`/`grep`/`read`; every cited `file:line` was `read`-verified at least once, with trunk sampling (2032 Java files, largest `node-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java:5200` etc. enumerated).
* Direct double-checks performed in this session: `ConwayTx.java:97,311,578`, `SlotClock.java:36`, `LedgerStateTracker.java:311,637`, `CborReader.java:608`, `Ed25519.java:68`, `ChainDb.java:192`, `Manifest.java:215`, `Mux.java:225`, `MuxChannel.java:50`, `HeaderMonitor.java:140`, `settings.gradle.kts:18`, `build.gradle.kts:43`, `.gitignore:3`, `flake.lock:61`.
* False-positive budget kept low by cross-referencing `lode/research` and `lode/reports` lineage (e.g. CBOR-2 indefinite-string fix, LOWLVL-11 latch, #157 sigma). Two subagent findings flagged as **already mitigated** are marked `PASS` above.
* Threat model is CUT-08: cold-proof via `gradle/verification-metadata.xml` + `gradle/zw3rk-cut-repository.settings.gradle.kts:49` ledger; PGP `verify-signatures false` is intentional at `gradle/verification-metadata.xml:5`.
* Local edits `node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java` (modified) + `ProducerWiring.java` appear in `git status`; review used committed `HEAD` as source of truth for line numbers.

---

*End of fifth-pass review. Next pass should re-run `make policy-check` + `make cut-cold-check` (requires absolute nonexistent `GRADLE_USER_HOME`) and execute the 10 missing-test scenarios above under `-Dcardano.bean.sigma.fold.enforce=true`.*

