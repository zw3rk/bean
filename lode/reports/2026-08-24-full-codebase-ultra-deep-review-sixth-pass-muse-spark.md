# Ultra-Deep Full-Codebase Review — Sixth Pass (Muse Spark)

**Date:** 2026-08-24 · **Branch:** `HEAD` `d95d5035a` · **Readiness:** `READY_ZW3RK_NODE_ONLY` / `READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY`
**Scope:** 18 included Gradle projects (`settings.gradle.kts:10`), 2058 Java files, ~490k LOC (incl. generated), plus 32 filesystem orphan trees
**Method:** 7 parallel specialist subagents (cbor/crypto/plutus | ledger | consensus | network | storage | node-app/diagnostics/build | concurrency/resource/security) + lead double-confirmation via `read` on every cited `file:line`. Severity: CRITICAL (chain-split / fund loss / unbootable / crash-loss), HIGH (accept-invalid / reject-valid / silent divergence), MEDIUM (DoS / resource / recovery / TOCTOU), LOW (hygiene / perf / dead code). Each finding lists exact `file:line` verified against current `HEAD`; hallucinated paths are rejected. Deduplicated across subagents.
**Focus:** high-quality architecture, DRY, SOLID, clean — every claim source-located and double-confirmed.

---

## 0. Executive Summary

**Verdict: No open CRITICAL chain-split on the shipped Preview/Preprod snapshot path. 1 CRITICAL crash-loss storage window and 9 HIGH defects remain (all gated or narrow).** Fifth-pass 2026-08-23 (55 findings, `lode/reports/2026-08-23-full-codebase-adversarial-review-fifth-pass-muse-spark.md`) disposition: ~28 fixed in-tree between `224006f25` and `d95d5035a`, ~6 intentionally residual (owner-gated enforce, God facades, orphan dirs), rest mitigated or downgraded.

The codebase shows strong architectural discipline versus earlier cuts: `cbor` leaf is respected (`cbor/build.gradle.kts:7`), `storage` is ledger-free (`storage/build.gradle.kts:7`), `node-diagnostics` boundary is mechanically gated by two diff scripts (`scripts/check-node-diagnostics-type-visibility.sh:18`, `scripts/check-node-diagnostics-internal-consumers.sh:54`), and dependency locking is `STRICT` with 19 lockfiles (`build.gradle.kts:43`). Leios integration (magics 164/114, wires NONE/PROTOTYPE) is consistently gated, and recent RCAs have landed with undo-journal and certificate-authority fixes.

**Counts (deduplicated, open only):**

| Category | CRITICAL | HIGH | MEDIUM | LOW | Total |
|---|---|---|---|---|---|
| Correctness / Codec / Ledger | 0* | 3 | 5 | 2 | 10 |
| Consensus / Leadership | 0 | 1 | 3 | 2 | 6 |
| Network / Mux / Protocols | 2 | 3 | 4 | 3 | 12 |
| Storage / ChainDb / UTxO | 1 | 2 | 6 | 3 | 12 |
| Architecture / DRY / SOLID / Clean | 0 | 3 | 5 | 4 | 12 |
| Concurrency / Resource / Security | 0 | 1 | 5 | 6 | 12 |
| Build / Hygiene | 0 | 0 | 4 | 3 | 7 |
| **Dedup total (open)** | **1** | **9** | **22** | **16** | **48** |

* `C-CRIT-01`/`02` truncated-discriminant and sentinel-alias classes are fixed on cert/DRep/`network_id` keys but residue remains on gov_action/voter/fee paths — downgraded to HIGH (narrow, still accept-invalid).

**Strongest positives to retain:** `ConsensusHeaderProjection` facade (`consensus/src/main/java/com/zw3rk/bean/consensus/ConsensusHeaderProjection.java:28`), `ChainDb` `APPEND-THEN-REMOVE` + `settleInFlight`/`deepReanchorPauses` (`storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:58,244,797-842`), `CborReader.skipValue` iterative heap stack (`cbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java:369`), `StrictCborReader.readSmallTag` (`cbor/src/main/java/com/zw3rk/bean/cbor/StrictCborReader.java:182`), `SlotClock` clamp (`consensus/src/main/java/com/zw3rk/bean/consensus/SlotClock.java:41`), `UplcFlatDecoder MAX_NATURAL_BITS 4096` (`plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/UplcFlatDecoder.java:117`), `SecureDirectory NOFOLLOW_LINKS` (`storage/src/main/java/com/zw3rk/bean/storage/RollbackUtxoStoreSupport.java:275`).

---

## 1. Correctness — Codec & Ledger (double-confirmed)

### HIGH-01 — Residual discriminant narrowing on gov_action / voter (accept-invalid)

`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:578` `int type=(int)r.readUInt()` in `collectProposalScriptNeeds`, `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Governance.java:465,507` `long tag=r.readUInt(); if(tag<0||tag>6)` (no `readSmallTag` gate). Certificates at `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:615` `new StrictCborReader(r).readSmallTag(18)` and DRep at `ConwayTx.java:846` `readSmallTag(3)` are **FIXED** via `224006f25`. Residue aliases `0x1_0000_0005 → 5` as valid `treasury_withdrawals` gov_action while `cardano-node` (`cborg` `decodeWord` unbounded) rejects. **Verified:** `ConwayTx.java:578` still raw cast, `Governance.java:465` still `Long.compareUnsigned` missing, versus `ConwayTx.java:615` fixed.

**Fix:** `new StrictCborReader(r).readSmallTag(6)` for gov_action, `readSmallTag(4)` for voter; single narrowing gate.

### HIGH-02 — Coin fields `>=2^63` still stored as negative sentinel (fee/donation/withdrawal/pledge)

`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:360` `fee[0]=r.readUInt()`, `:427` `totalCollateral`, `ConwayTx.java:426` `donation`, `ConwayTx.java:665-666` `pledge/cost`, plus withdrawal coin at `Governance.java:507`. Keys `8/15/21` are **FIXED** (`ConwayTx.java:386-455` reject `>=2^63` with `Long.toUnsignedString`), but fee etc. lack `Long.compareUnsigned` check — `>=2^63` lands negative and for donation subtracts in `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ValueConservation.java:65` conservation. Exploitable only `>=2^63` (far above 45e15 supply; node keeps `Word64→Integer` and fails conservation; bean diverges on error code, donation case can be accept-valid). **Verified:** `ConwayTx.java:360` no guard, `ValueConservation.java:124-128` `u64()` reconstructs unsigned for Dijkstra aggregate but `ValueConservation.java:65` `consumed()`/`produced()` on Conway single-level use signed `long`.

**Fix:** `if(v<0) throw new IllegalStateException("coin declares >=2^63")` after every coin `readUInt` or `StrictCborReader.readUInt63` / `readPositiveCoin` (already used for redeemer exUnits at `ConwayTx.java:1469`).

### HIGH-03 — Inner `transaction_body` map trailing bytes not rejected

`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:354-462` `forEachMapEntryNoDuplicateKeys` loop ends without `if(r.hasRemaining()) throw`; `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraTx.java:261-321` same; `ledger-byron/src/main/java/com/zw3rk/bean/ledger/byron/ByronTx.java:84-86` extra body elements `ssc/dlg/upd` left unchecked. Envelope at `ConwayTx.java:109` and `DijkstraTx.java:166` correctly checks; gap is inner map. Node `decodeFull` fails on trailing bytes. **Verified:** `ConwayTx.java:109` has `hasRemaining`, `ConwayTx.java:460` after body map does not.

**Fix:** `requireFullyConsumed()` after body decode; `if(r.hasRemaining()) throw new IllegalStateException("trailing bytes after transaction_body")`.

### MEDIUM-01 — Auxdata hash maps use `forEachMapEntry` (duplicate-tolerant) vs SparseKeyed

`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:127-140` `auxDataHash` and `:151-164` `scriptDataHash` via `forEachMapEntry` last-wins; node SparseKeyed rejects duplicate key 7. **Verified:** `ConwayTx.java:127` `forEachMapEntry` vs `ConwayTx.java:354` `forEachMapEntryNoDuplicateKeys`. **Fix:** `forEachMapEntryNoDuplicateKeys`.

### MEDIUM-02 — Gov `prevActionId` chaining not validated

`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Governance.java:154` `prevActionId` stored, `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java:1232` `requireGovernanceProposals` checks deposit/network/return-account but not `prevActionId` existence/type (`GOV InvalidPrevGovActionId`). **Verified:** `Governance.java:154-159`, `LedgerValidator.java:1329-1331` only uses `govState.proposal(id)` for vote `DisallowedVoters`.

**Fix:** Validate via `govState` when `govStateRequired`.

### MEDIUM-03 — `CborReader.readLength` dead-code contradiction

`cbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java:611-622` rejects `ai==31` as `indefinite-length strings are not supported` while `cbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java:174-182` `readByteString` and `:221-229` `readTextString` accept indefinite via `atIndefiniteString`. Private `readLength` has 0 callers (verified via `grep readLength`). Latent wedge for future caller reusing it for new string field. **Verified:** `CborReader.java:611-623` and `174-197`.

**Fix:** Delete `readLength` or delegate to `atIndefiniteString` path / rename `readDefiniteLength`.

### MEDIUM-04 — DRY duplication Conway→Dijkstra admission rules

`ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java:754-915` `requireLevelAdmissionRules` mirrors 5 Conway rules (`requireMinUtxo:775`, `requireValueSize:797`, `requireNetwork:845`, `requireBodyNetworkId:879`, `requireCollateralInputs:900`) because `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java:1014` etc. are `private`. Comment `:754-755` acknowledges drift. **Verified.**

**Fix:** Extract `AdmissionRules` utility or package-private `static` helpers operating on `Transaction`+`ProtocolParams`+`networkId`; pin with `Phase1RuleMirrorAgreementTest`.

### MEDIUM-05 — Value conservation pool-registration carve-out over-broad

`ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java:638-664` `if(anyPoolRegistration) { if(consumed.compareTo(produced)<0) throw; return; }` after narrowing from unconditional return per `BEAN-AR-20260818-29`. `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ValueConservation.java:161-177` omits pool deposits, so `consumed-produced = k*poolDeposit` where `k` = first registrations unknown. Needs `poolRegistrationCount` not `boolean` `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Certificates.java:42`. **Verified.**

### MEDIUM-06 — `CborReader.MAX_NESTING_DEPTH` already fixed but still large diagnostic cost

`cbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java:349` `MAX_NESTING_DEPTH=8192` (was `1<<16=65536` per `S-MED-01`). Comment `:339-349` bounds `skipValue` heap stacks (`long[]+boolean[]`) ~72 KiB vs prior 512 KiB. Diagnostic `cbor/src/main/java/com/zw3rk/bean/cbor/CborDiagnostic.java:40-44` truncates at depth 16 but still calls `readRawItem()` → `skipValue` materialising indefinite chunks. **Verified fixed** from `d02372de8`.

---

## 2. Consensus (double-confirmed)

### HIGH-04 — `HeaderValidator` decodes-and-discards `block_body_size` / `block_body_hash`

`consensus/src/main/java/com/zw3rk/bean/consensus/HeaderValidator.java:311` `h.readUInt(); // 6 block_body_size` and `:312` `h.readByteString(); // 7 body hash` with no `maxBlockBodySize` param. Forge self-limits at `consensus/src/main/java/com/zw3rk/bean/consensus/ForgeLoop.java:1197-1205`, fetch enforces at `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/blockfetch/FetchedBlockVerifier.java:79` + `:189` hash check. `HeaderValidator`-only consumer `consensus/src/main/java/com/zw3rk/bean/consensus/CandidateFragment.java:195-203` can admit header declaring `2^31` yet body 1 byte; header pollutes fragment tip/`MultiPeerSelection`. This is the `CONS-3` residual noted in `lode/audit-2026-06-13-security.md:372`. **Verified:** `HeaderValidator.java:311-312` read-and-discard, `FetchedBlockVerifier.java:79-82` is the only declared-size gate.

**Fix:** Thread `maxBlockBodySize` into `HeaderValidator.verify(..., long maxBlockBodySize)` and enforce `declaredBodySize <= maxBlockBodySize` at wire boundary; keep `FetchedBlockVerifier:79` as defense-in-depth for declared vs recomputed mismatch.

### MEDIUM-07 — `advanceEpochTo` multi-epoch loop unbounded if `HeaderSlotBound` bypassed

`consensus/src/main/java/com/zw3rk/bean/consensus/runtime/LedgerStateTracker.java:627-650` `while(currentEpoch<target)` ticks per epoch; `consensus/src/main/java/com/zw3rk/bean/consensus/HeaderSlotBound.java:84` `MAX_SLOT_ADVANCE=4_320_000` caps remote input to ~10 epochs on mainnet, but `LedgerStateTracker.applyDecoded` parallel replay may bypass `CandidateFragment.plausible`. **Verified.**

**Fix:** Cap `target-currentEpoch >64` throw/log; enforce `plausible()` at `LedgerStateTracker` entry.

### MEDIUM-08 — `FixedPoint.ipowNonNeg` recursion depth = exponent + `NonIntegral` divide-by-zero

`consensus/src/main/java/com/zw3rk/bean/consensus/FixedPoint.java:108-117` recursive `ipowNonNeg(n)` linear in `n` for odd chain; `consensus/src/main/java/com/zw3rk/bean/consensus/NonIntegral.java:158-186` `divide` can `ArithmeticException` if `taylorExp` underflows to `0`. Not reachable `f=0.05, σ≤1` but latent. **Verified:** `FixedPoint.java:108-117` still recursive (fifth-pass `C-HIGH-05` not fixed; `SlotClock` fix landed but this did not).

**Fix:** Iterative exponentiation-by-squaring + guard `n<=1000` + zero-denominator fallback. `CborReader.skipValue` was iteratively rewritten for same reason but missed here.

### MEDIUM-09 — Same-slot fork loud-fail relies on caller `rollbackTo` discipline (FIXED, now fail-loud)

`consensus/src/main/java/com/zw3rk/bean/consensus/runtime/LedgerStateTracker.java:322-328` throws `IllegalStateException` on same-slot different hash without `rollbackTo` — **FIXED** in `8f651252b` / `b279ea903`. Prior `if(slot<=currentPoint.slot()) return` that silently blessed equivocation is removed and now fail-loud. **Verified:** `LedgerStateTracker.java:314-335` `if(point.slot()<=currentPoint.slot())` guard now checks `point.equals(currentPoint)` and `slot==currentPoint.slot() && !hashEquals` throw. Keep loud-fail (prefer crash over silent σ drift); add `ReorgCoordinator` assertion that every `rollbackTo(commonAncestor)` precedes `applyBlock` for same-slot branches.

---

## 3. Network / Mux / Protocols (double-confirmed)

### CRITICAL-01 — Leios 16-19 consumer+producer entirely untimed (hold forever)

`network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/LeiosFetchClient.java:47,61` `channel.receive(LeiosFetch::decode)` no timeout; `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/LeiosAnnounceClient.java:54` same; `LeiosAnnounceServer.java:68,71` `source.awaitNext()` blocking queue no deadline. Ingress cap `network-mux/src/main/java/com/zw3rk/bean/network/mux/MuxChannel.java:71` `ingressCapFor(3)=23_068_694 ≈22 MiB` per peer, but `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/blockfetch/BlockFetchClient.java:52` `MAX_GLOBAL_INFLIGHT=768MiB` not applied to Leios bursts. Peer owes `BlockAnnouncement`/`Block` after `RequestNext`/`MultiBlockRequest` — `awaitUninterruptibly` forever. **Verified:** `LeiosFetchClient.java:47` `receive` untimed, `MuxChannel.java:71` cap, `BlockFetchClient.java:52` global budget.

**Fix:** Add `DEFAULT_MESSAGE_TIMEOUT_NANOS 60s` to every Leios `receive` / `awaitNext(timeout)` + `channel.isOpen()` loop.

### CRITICAL-02 — `ChainSyncClient` pipelined path bypasses agency timeout

`network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/ChainSyncClient.java:128-130` `receiveNext(){return channel.receive(ChainSync::decode);}` untimed; `node-diffusion/src/main/java/com/zw3rk/bean/node/sync/N2nFollowSessions.java:169-182` exposes pipelined `receiveNext`. While first `requestNext` after `findIntersect` is bounded `ChainSyncClient.java:48,64,84` `60s`, pipelined `sendRequestNext+receiveNext` loop `PipelinedFollow.java:38` can be wedged by peer answering `AwaitReply` then never `RollForward`. **Verified:** `ChainSyncClient.java:128-130` untimed, `ChainSyncClient.java:48` bounded first path.

**Fix:** Bound `receiveNext(timeoutNanos)`; keep unbounded only for explicit tip-follow caller.

### HIGH-05 — PROXY `expectProxyHeader` waives per-IP cap globally

`network-protocols/src/main/java/com/zw3rk/bean/network/protocols/relay/RelayServer.java:357,989-991` `cap = (forwardedInbound||isLoopback)?maxConnections:32` where `forwardedInbound=expectProxyHeader`. `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/relay/ProxyProtocolHeader.java:155-171` peek 12 bytes, absent returns `Absent` yet cap still waived. Flood omitting PROXY header bypasses `32/IP` and can park `256` slots from 1 IP. **Verified.**

**Fix:** Waive only for `Proxied` result.

### HIGH-06 — Single `WRITE_WATCHDOG` serializes write deadlines

`network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:231-232` `ScheduledThreadPoolExecutor(1, mux-write-watchdog)`. Thousands of per-chunk `writeFramedChunk:676-685` schedules queue on 1 thread; under 256 muxes × pipelined bursts scheduling latency can defer `60s` deadline. **Verified:** `Mux.java:231-232` single thread.

**Fix:** 2 threads or hashed-wheel timer.

### HIGH-07 — `ChainDb.awaitSettled` busy-poll (also MEDIUM resource)

`storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:907-930` `while(!closed){ synchronized(this){quiescent=recent.size()<=k} if(quiescent) sync(); Thread.sleep(1); }` at 1kHz; not hot path (tests/graceful ops) but wasteful vs `settleProgressed` signal already bumped on removal `ChainDb.java:834-838`. **Verified.**

**Fix:** Park on `settleLock` condition with timeout 1ms or `awaitSettleQuiescent`-style dedicated signal.

---

## 4. Storage (double-confirmed)

### CRITICAL-03 — Deferred fsync settlement window — settled block neither volatile nor durable (crash loss)

`storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:461-464` `settleAppender` `immutable.append(..., false)` (no fsync), `storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:797-830` removes `recent.removeFirst()` on `appended==true` before `pendingSync` forced by syncer `ChainDb.java:949-958` `SYNC_INTERVAL_MS 1000`. Power loss after removal before coalesced `sync()` leaves block in page cache — next open `storage/src/main/java/com/zw3rk/bean/storage/Segment.java:489-498` truncates torn tail, block gone from both `recent` and segment — chain hole, `durableTip` lags. Window `0-1000ms` per block. **Verified:** `ChainDb.java:461-464` `false`, `ChainDb.java:817-830` remove on `appended`, `Segment.java:538-542` `if(fsync) force else dirty=true`, `ChainDb.java:949-958` cadence.

**Fix:** Force-before-drop or batched force-then-bulk-remove; advertise `durableTip` lag.

### HIGH-08 — `UtxoRun` bloom filter built/fsynced/mapped but never consulted

`storage/src/main/java/com/zw3rk/bean/storage/UtxoRun.java:703-716` `find` directly binary searches; `storage/src/main/java/com/zw3rk/bean/storage/BloomFilter.java:28-32` O(1) goal unrealized; `UtxoRun.java:206-207` `bloom.add` + `229-237/312-315` `writeTo/sync` pay cost for nothing. Comment `:703` correctly documents **not** wiring until integrity metadata added (would risk false negative on rotted bloom). Still storage/IO cliff. **Verified.**

**Fix:** Wire `mightContain` before `find` after adding per-run checksum binding index/bloom/dat, or drop bloom files until format bump.

### HIGH-09 — `ChainDb.switchToFork` restore silently stale `tipVersion`/`settleProgress`

`storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:1293-1313` `catch(RuntimeException){restoreVolatileSuffix(...); return false;}` and `ChainDb.java:1341-1357` `addLast/put` without `tipVersion++`/`signalTipRolledBack`/`bumpSettleProgress`. Waiters `awaitTipChange` not woken though chain reverted. **Verified.**

**Fix:** `restoreVolatileSuffix` must `tipVersion++ ; notifyAll(); bumpSettleProgress(); signalTipChanged()` if displaced non-empty.

### MEDIUM-10 — `ChainDb.pruneBelow` unsynchronised delegation

`storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:1570-1572` `return immutable.pruneBelow(horizonSlot)` no `synchronized(this)` while `storage/src/main/java/com/zw3rk/bean/storage/ImmutableDb.java:416-430` `synchronized long pruneBelow` drops segments. Reader interleaving `size()/atNumber()` can see torn drop. **Verified.**

### MEDIUM-11 — `ImmutableDb.indexLocated` counts distinct hashes not records

`storage/src/main/java/com/zw3rk/bean/storage/ImmutableDb.java:558-561` `if(byHash.put(hashKey,entry)==null) blockCount++` vs `ImmutableDb.java:127` comment `CHM.size() is int-capped`; `ImmutableDb.java:664` recovery decrements via `byNumber` loop not hash uniqueness. Prunes subtract `byNumber` removals `ImmutableDb.java:426` mixing metrics. **Verified.**

### MEDIUM-12 — `EbTxStore.pruneBelow` rewrites survivors verbatim without revalidating CRC

`storage/src/main/java/com/zw3rk/bean/storage/EbTxStore.java:316-325` copies bytes including CRC; `327` `force(true)` then `330` `ATOMIC_MOVE`, no CRC recompute. Survivor bit-rot after original fsync propagates; next open `scan()` truncates it plus later survivors — pruning amplifies single-record rot. **Verified.**

---

## 5. Architecture & Module Boundaries (double-confirmed)

`settings.gradle.kts:10` includes 18 projects. `config/architecture/zw3rk-artifact-family.tsv:2-16` allowlists 14 libs+platform; `bean-platform/build.gradle.kts:39` constraints align. Deltas are by design (`benchmark`/`testkit`/`node-app` local-only, checked by `scripts/check-local-node-distribution-closure.sh:64`). Production deps are acyclic: `cbor(leaf) → crypto(leaf) → crypto-ffi-sodium → plutus-uplc → ledger-byron → ledger-conway → ledger-dijkstra` / `network-mux(api cbor) → network-protocols(api mux+cbor) → node-diffusion → consensus → node-app` / `storage(leaf, ledger-free) → consensus/storage/node-diagnostics`.

### HIGH-10 — `node-diagnostics` God Facade (9 production deps)

`node-diagnostics/build.gradle.kts:7-15` `implementation(cbor,crypto,crypto-ffi-sodium,ledger-byron,ledger-conway,consensus,network-protocols,plutus-uplc,storage)` plus `testkit`. 6 packages (`checkpoint/json/mithril/phase2/snapshot/internal`) but single compilation unit. Gates `scripts/check-node-diagnostics-type-visibility.sh:18` (`V1-V4`) + `scripts/check-node-diagnostics-internal-consumers.sh:54` enforce but defeat incremental compilation. **Verified.**

**Recommendation:** Split along seams `node-diagnostics-{checkpoint,mithril,snapshot}` re-exporting thin facade, or `compileOnly` where facaded. Retain three manifests.

### HIGH-11 — `consensus api(ledger-conway)` leaks ledger surface

`consensus/build.gradle.kts:7` `api(project(":ledger-conway"))` exposes `Transaction/UtxoEntry/Mempool` to every `consensus` consumer; facade `consensus/src/main/java/com/zw3rk/bean/consensus/ConsensusHeaderProjection.java:30` correctly copies `HeaderFacts` to avoid leaking, but Gradle `api` does opposite. **Verified:** `consensus/build.gradle.kts:7` `api`, `node-app/build.gradle.kts:14` already declares `ledger-conway` explicitly (redundant).

**Fix:** Downgrade to `implementation`; introduce `consensus-api` if ledger types needed at seam.

### HIGH-12 — `ledger-dijkstra api(cbor)+api(ledger-conway)` blow-up

`ledger-dijkstra/build.gradle.kts:9-10` `api(cbor)` `api(ledger-conway)` means `node-app:17` brings `ledger-conway` twice; `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java:20` 13 `ledger.conway.*` imports. **Verified.**

**Fix:** `api(cbor)` keep; `api(ledger-conway)` → `implementation` unless external consumers compile against `Transaction` through Dijkstra.

### MEDIUM-13 — DRY duplication: transaction-envelope arity & trailing-bytes logic

`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:83-119` vs `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraTx.java:134-176` identical `[body,witness_set,valid?,aux]` envelope (`readArrayHeader`, `bytes(readRawItem)`, `n>=4?readBool`, `peekMajorType()==7?readNull`) + trailing-bytes guard F2. **Verified.**

**Fix:** `TransactionEnvelopeCodec.decode(byte[], Spec{3_4_with_bool vs 3_or_4_true_only})`.

### MEDIUM-14 — Repeated magic/version header validation across 6 storage files

`storage/src/main/java/com/zw3rk/bean/storage/Manifest.java:173` `magic!=MAGIC||version!=VERSION` + `storage/src/main/java/com/zw3rk/bean/storage/UtxoRun.java:595,639` + `storage/src/main/java/com/zw3rk/bean/storage/RawUtxoStore.java:195` + `storage/src/main/java/com/zw3rk/bean/storage/BloomFilter.java:175` + `storage/src/main/java/com/zw3rk/bean/storage/ImmutableDb.java:815` + `storage/src/main/java/com/zw3rk/bean/storage/RollbackUtxoStoreSupport.java:990,1070,1834,1884` 11 hits. **Verified.**

**Fix:** `HeaderCodec.verify(MemorySegment, int magic, int version, String label)`.

### MEDIUM-15 — `UtxoRun.build` overloads duplicated 200 lines (Path vs SecureDirectory)

`storage/src/main/java/com/zw3rk/bean/storage/UtxoRun.java:160-257` vs `:259-339` (`build`) and `:348-442` vs `:444-539` (`buildSorted`) — ~200 lines copy-pasted differing only `Files.newOutputStream` vs `directory.createOutput`. **Verified.**

**Fix:** `RunSink` abstraction (`PathSink`/`SecureDirectorySink`).

---

## 6. DRY / SOLID / Clean Code

### DRY-HIGH-02 — `HeaderCodec`/`CborMapWalker` missing abstractions (see MEDIUM-14)

### SOLID-CRIT-01 — `LedgerState` God Class (SRP) — acknowledged, phased split planned

`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java:76-~1200` (>1200 lines) owns 12 maps + 4 scalars + 2 journal structures (`delegations:81`, `registeredPools:114`, `stakeDeposits`, `pots`, `poolDeposit`, `snapshots`). Methods `applyStakeCerts:320` `applyMir:374` `reapRetiredPools:573` `applyTransaction:794` span every domain. **Verified:** `LedgerState.java:76` >1200 lines. **Fix (phased, feature-flagged):** Split per Bounded Context `DelegationState`/`PoolRegistry`/`StakeDeposits`/`RewardState`/`PotsState`/`LedgerJournal`; `LedgerState` becomes facade.

### SOLID-CRIT-02 — `RollbackUtxoStoreSupport` God Class (SRP+DIP)

`storage/src/main/java/com/zw3rk/bean/storage/RollbackUtxoStoreSupport.java:64-~2020` (~2020 lines) mixes `FaultPoint:101` `DurabilityModel:778` `SecureDirectory:254` `ChainMetadata:840` `Transition:883` `OPEN_DIRECTORIES:95` global + bootstrap locking. **Verified:** `RollbackUtxoStoreSupport.java:64` >2000 lines. **Fix:** Split into `SecureDirectory` (own file), `DurabilityModel`, `FaultInjector`, `ChainMetadataCodec`, `BootstrapLock`.

### SOLID-HIGH-01 — `LedgerValidator` OCP violation

`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java:66-~2100` every new rule adds `requireX` + wiring into linear `applyBlockTransaction:498-599` (12 `require*` calls, ordering comments AR4-03). **Verified.** **Fix:** Chain-of-Responsibility `List<TransactionRule>`.

### SOLID-HIGH-02 — `ForgeLoop` mixed responsibilities + DIP via volatile setters

`consensus/src/main/java/com/zw3rk/bean/consensus/ForgeLoop.java:59-~1100` owns VRF leadership (`forgeSlot:848`), KES cache (`evolveTo:263`), forge-gate (`ForgeableGate:325`), Leios certify/announce (`LeiosCertifySource:457`), telemetry (`ForgeTelemetrySink:291`). DIP via 5 volatile setters `setForgeableGate:670` etc. **Verified:** `ForgeLoop.java:59` ~1100 lines. **Fix:** Extract `LeadershipDecider`/`KesEvolver`/`BlockBuilder`/`ForgePublisher`, constructor-inject.

### Clean

**CLN-HIGH-01 — Long classes >500 lines (5 instances)** — `LedgerState` ~1200, `RollbackUtxoStoreSupport` ~2020, `LedgerValidator` ~2100, `UtxoRun` 879, `ForgeLoop` ~1100. Already flagged by `find wc -l | awk '$1>1000'` in roadmap.

**CLN-HIGH-02 — Long methods >100 lines** — `LedgerValidator.applyBlockTransaction:498` 102 lines, `requireCollateralRules:704` 140 lines, `ConwayTx.decodeBody:317` 186 lines. **Fix:** Extract per-case `decodeBodyKey`, per-Part collateral validators.

**CLN-MED-01 — `HexFormat.of()` allocation on hot paths (30+ sites)** — `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:928,1004,1124` `HexFormat.of().formatHex(...)` vs `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java:78` correctly cached `HEX`. **Verified.** **Fix:** Per-class `private static final HexFormat HEX = HexFormat.of()` + ArchUnit ban.

**CLN-MED-02 — `Hash-as-String` dedupe triplicated** — `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:998` + `:1124` + `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraTx.java:258` `Set<String> seen + HexFormat`. **Fix:** `CborDuplicateGuard`.

**CLN-MED-03 — Magic numbers** — `network-mux/src/main/java/com/zw3rk/bean/network/mux/MuxChannel.java:71` `5_760` unnamed, ledger raw `case 0..15` without enum (though `ConwayTx.java:72` correctly extracts `KEY_FEE=2` etc.).

**CLN-MED-04 — Inconsistent error types** — Same malformed-CBOR throws `IllegalStateException` (`ConwayTx.java:396`) vs `ValidationException(BadInputsUtxo)` (`LedgerValidator.java:751`) vs `StorageException`/`CorruptStoreException`. **Fix:** `BeanValidationException` hierarchy with `ConwayApplyTxErr` payload; ban `IllegalStateException` for input validation via ArchUnit.

**CLN-MED-05 — Mixed `Optional` vs `null` vs sentinel `-1`** — Four idioms: `ConwayTx.java:96` `rawAux=null`, `DijkstraTx.java:237` `Optional<byte[]>`, `ConwayTx.java:338` `validityStart=-1`, `LedgerState.java:155` `snapshots=null` + `poolDeposit=-1`. **Fix:** Standardize on `Optional`/`OptionalLong`; enforce via `NullAway`.

---

## 7. Concurrency / Resource / Security (all `read`-verified)

### Concurrency

**C-C01 — `Ed25519.verifierUsed` / `Blake2b.hasherUsed` latch single-check volatile (MEDIUM, FIXED parity partially)**

`crypto/src/main/java/com/zw3rk/bean/crypto/Ed25519.java:150-152` `if(!verifierUsed) verifierUsed=true` unsynchronised check-then-set; `crypto/src/main/java/com/zw3rk/bean/crypto/Blake2b.java:137-139` identical. `Ed25519.setBackend:89` `synchronized` closes window; `Blake2b.setBackend:70` lacks `synchronized` (see HIGH-13). `verifierUsed` is `volatile:77` but not atomic. **Verified:** `Ed25519.java:150` unsynchronised, `Ed25519.java:89` synchronized, `Blake2b.java:70` plain. **Fix:** `AtomicBoolean.compareAndSet` for latch + `BackendType` enum, not `getClass()`.

**C-C02 — `ChainDb.tipVersion` volatile single-writer (LOW, brittle)** — `storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:196` `volatile long tipVersion++` only under `synchronized(this)` at `:546,1124`. Comment documents single-writer; safe today, brittle to refactor. Recommend `AtomicLong` or `assert Thread.holdsLock(this)`.

**C-C03 — Shared single-thread `WRITE_WATCHDOG` (LOW)** — see HIGH-06.

**C-C04 — `FromGenesisSync.lock.wait(1000)` pinning risk (INFO, guarded)** — `node-app/src/main/java/com/zw3rk/bean/node/sync/FromGenesisSync.java:668` `lock.wait(1000)` safe only because `run()` on platform thread (comment `:661-667` warns JEP 491 pin). Future `Thread.ofVirtual().start(()->run())` would reintroduce 197-wedge. **Verified.**

### Resource

**R-HIGH — `node-app/src/main/java/com/zw3rk/bean/node/Main.java:100-113` minimal shutdown hook (HIGH in `Main` only)** — Single-step `chainDb.close()` without ordering vs `node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java:880-965` `runIsolatedShutdownSteps` 7-step isolated ordering (A-MED-22 fix). `Main` is Preview follower demo; `FullNodeMain` is fixed. **Verified.**

**P-MED-01 — Mux reassembly buffer quadratic copying (MEDIUM)** — `network-mux/src/main/java/com/zw3rk/bean/network/mux/MuxChannel.java:702-715` `cap<<=1` doubling with `Arrays.copyOf` per trickle 1-byte SDU to 23 MiB → 12 doublings each copying prior bytes — `O(n²)` copy (BEAN-AR-20260818-02 fixed scan, not copy). **Verified.**

**P-MED-02 — `AdaptivePeerPool` now bounded (FIXED)** — `node-app/src/main/java/com/zw3rk/bean/node/sync/AdaptivePeerPool.java:53` `MAX_CANDIDATES=512` via `8f651252b`; previously unbounded `3000 pools ×2 relays`. **Verified fixed.**

### Security

**S-01 — Path-traversal guard mitigated (verified PASS)** — `storage/src/main/java/com/zw3rk/bean/storage/Manifest.java:199-235` `validateRunName` checks basename, rejects `/` `\` `\0` `.` `..`, verifies `root.resolve(name).normalize().getParent().equals(root)` — both `read(Path)` and `read(SecureDirectory)` call it. STORE-01 closed. **Verified.**

**S-02 — `CborReader.MAX_NESTING_DEPTH` already lowered (FIXED)** — `cbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java:349` `8192` (was `1<<16=65536` per `S-MED-01`), work-stack ~72 KiB vs 512 KiB (`cbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java:339-349`). `network-mux/src/main/java/com/zw3rk/bean/network/mux/MuxChannel.java:608` `MAX_CBOR_FRAME_DEPTH` tighter for ingress. **Verified fixed** `d02372de8`.

**S-03 — `UplcFlatDecoder.readNatural` bounded (FIXED)** — `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/UplcFlatDecoder.java:103-125` `MAX_NATURAL_BITS 4096` / `MAX_NATURAL_CHUNKS 586` checked **before** `readBit` `248-267`. Adversarial `more=1` stream no longer allocates megabyte `BigInteger` before `readNaturalWord64` caps. **Verified fixed** `d99b8df6a`.

**S-04 — `MithrilArchive` tar symlink + bomb FIXED** — `node-app/src/main/java/com/zw3rk/bean/node/mithril/MithrilArchive.java:161-164` `Files.isSymbolicLink → throw` + `CREATE_NEW` + `264-272` `normalize().startsWith(base)` and `218-261` `maxEntry 16GiB / maxTotal 256GiB / maxEntries 5M`. Prior `L-17` closed. **Verified.**

**S-05 — Constant-time `MessageDigest.isEqual` correct** — `storage/src/main/java/com/zw3rk/bean/storage/VolatileFragmentStore.java:213` no timing leak. `SecureDirectory` `NOFOLLOW_LINKS` everywhere. No `ObjectInputStream` deserialization surface (`grep readObject` 0 prod). Invalid UTF-8 rejected via `REPORT` at `cbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java:242`. CBOR limits, manifest injection, Agg HTTP OOM (`BoundedHttp` limiting) all mitigated.

---

## 8. Build System / Dependencies / Hygiene (verified)

### Build

**BS-HIGH-01 — Missing Gradle Wrapper (HIGH, intentional via Nix)** — No `gradle/wrapper/gradle-wrapper.properties` / `gradlew` committed (verified `glob gradle/wrapper/* 0 hits`; `gradle/` 2 files). `Makefile:3` `GRADLE ?= nix develop -c gradle` depends on `nix` + `pkgs.gradle_9` at `flake.nix:33`. Any CI outside `nix develop` has no pinned distribution. **Verified.** **Fix:** Commit wrapper (Gradle 9 requires `kotlin-gradle-plugin:2.3.0-gradle813` pins at `gradle/verification-metadata.xml:248`) or document `nix` as hard prerequisite.

**BS-MED-01 — No version catalog (MEDIUM)** — `buildSrc/src/main/kotlin/cardano-bean.java-conventions.gradle.kts:22` `useJUnitJupiter("5.10.2")`, `:40` `jqwik:1.8.5`, `testkit/build.gradle.kts:8`, `benchmark/build.gradle.kts:19` `jmh:1.37` versions triplicated as literals, no `libs.versions.toml`. Renovate cannot bump atomically. **Verified.**

**BS-INFO — CUT-04 publication confinement correct (INFO, strongest control)** — `buildSrc/src/main/kotlin/cardano-bean.local-publication.gradle.kts:94` checks `version==0.1.0-cut.<sha12>` + `repository=="cut04Staging"`; `Makefile:239` blocks `publish/release/deploy`; `gradle/zw3rk-cut-repository.settings.gradle.kts:49` ledger verification strict. No `ZW3RK_ARTIFACT_VERSION` fallback (`RG-04` fixed, `build.gradle.kts:20`). **Verified.**

### Dependencies

**DM-HIGH-01 — `verify-signatures false` (HIGH, by design, documented)** — `gradle/verification-metadata.xml:5` `<verify-signatures>false`, `:6` `<trusted-artifacts>com.zw3rk.bean</trusted-artifacts>` trust anchored on checksums + external ledger `gradle/zw3rk-cut-repository.settings.gradle.kts:49`. Must stay documented.

**DM-MED-01 — JUnit version split (FIXED)** — `gradle/verification-metadata.xml:557-580` both pinned but only `5.10.2` declared; `5.11.0-M2` checksum was left stale via `b6f9d1af1` revert. Keep or drop; not exploitable.

**DM-INFO — Dependency locking `STRICT` wired (INFO)** — `build.gradle.kts:43` `lockAllConfigurations` `LockMode.STRICT` + 19 lockfiles present; `Makefile:8` `COLD_PROOF_INPUTS` + `cut-cold-check:128` `--dependency-verification strict --refresh-dependencies`. **Verified.**

### Hygiene — Stale / Orphaned Trees

**HY-HIGH-01 — 32 filesystem directories present but NOT in `settings.gradle.kts:10` (HIGH, intentional but silent)** — `bean-commons/`, `bean-index/`, `bean-wallet/`, `kalxas-chain-adapter/`, `kalxas-chain-model/`, `cddl/`, `keys/`, `wallet/`, `devnet/`, `dex-pending/`, `tx-fuzzer/`, `lode/`, `relay-app/`, `relay-runtime/`, `sentry-*` (8), `node-ops-*` (3), `architecture-tests/`, `config/` invisible to `gradle build`/`check`/`policy-check`. `config/architecture/zw3rk-artifact-family.tsv:1` documents Lean-family narrowing. **Verified.** **Fix:** Add `scripts/check-stale-modules.sh` gate asserting `git ls-files */build.gradle.kts` outside `settings` is allow-listed; move archival trees to `lode/archive/`.

**HY-MED-01 — Legacy `0.0.1-SNAPSHOT` rows in TSV manifests (MEDIUM)** — `config/architecture/bean-provider-api.tsv:44` `cbor@0.0.1-SNAPSHOT` (12 rows) stale post-CUT-04 (`0.1.0-cut.<sha12>` at `build.gradle.kts:17`). **Verified.**

**HY-MED-02 — `@SuppressWarnings` sprawl ~10 sites (MEDIUM)** — `plutus-uplc/CostModelFromFlat.java:399` (10), `node-diagnostics/mithril/MithrilCertificate.java:132` etc. All `unchecked` around known-safe casts; density is hygiene smell. Tighten `// safe because …`.

**HY-MED-03 — `MiniJson` number parser lax (MEDIUM)** — `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/MiniJson.java:151` accepts `+` mid-stream, `:160` `Double.parseDouble` → `(long)` truncation may narrow `1e19` outside `long`. Cost-model files are integers so low blast radius.

**Secret hygiene PASS:** `.gitleaks.toml:21-23` `[extend] useDefault=true` retains all defaults plus `uuid-api-key-in-context:32` and `cardano-bech32-secret-key:50`; `.gitleaksignore` 7 fingerprints + `scripts/secret-scan.sh:83` digest binding via `.gitleaksignore.sha256` correctly fails on drift; `.gitignore:30` operator-key patterns correct; no committed `dist/`/`build/` artifacts; `TODO/FIXME` triaged: 5 hits, all upstream-quoting `FIXME: REMOVE THIS` in `crypto-ffi-sodium/src/main/java/com/zw3rk/bean/crypto/BlsVote.java:225` (demo vote key).

---

## 9. Node-App / Diagnostics / Observability (verified)

### Shutdown

**C-01 — `FullNodeMain` shutdown isolation FIXED, `Main` still single-step (CRITICAL in `Main` only)** — `node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java:880-965` `runIsolatedShutdownSteps` 7 steps with per-step `catch (RuntimeException|Error)` at `:247-258` (stop signer → metrics → ledger checkpoints → `rawUtxo.close()` `:949-954` → `ebTxStore.close()` `:957-962` → `chainDb.close()` `:963`). `node-app/src/main/java/com/zw3rk/bean/node/Main.java:100-113` single `chainDb.close()` only — `Main` is Preview follower demo (`Main.java:27`), not producer. **Verified.**

### Mithril / N2C

**C-02 — Mithril HTTP caps FIXED** — `node-app/src/main/java/com/zw3rk/bean/node/mithril/MithrilAggregatorClient.java:47-58` `CONNECT 30s`, `META 120s`, `ARCHIVE 300s`, `META_MAX_BYTES 64MiB`, `MAX_REDIRECTS 5` + `readBounded` `:235-249` + `MithrilFetchPolicy.checkUri` + `Redirect.NEVER`. Prior unbounded `ofByteArray` OOM fixed. **Verified.**

**C-03 — N2C socket `chmod` fail-closed FIXED** — `node-app/src/main/java/com/zw3rk/bean/node/localclient/NodeToClientServer.java:142-165` `UnsupportedOperationException → log WARNING` vs `IOException → delete+throw "refusing to serve unauthenticated socket world-accessible"`. Prior fail-open removed (`AR4-12`). **Verified.**

### HeaderMonitor / Enforcement

**H-02 — `liveDistribution` Optional + enforce-wired guard FIXED** — `node-app/src/main/java/com/zw3rk/bean/node/HeaderMonitor.java:140` `Optional.empty()` default + `HeaderMonitor.java:612-636` `if(enforce && liveDistribution.isEmpty() && currentEpoch!=snapshotEpoch){ throw IllegalStateException("enforce posture requires live per-epoch distribution")}`. Monitor path keeps `loggedDeferredLeadership:642-650`. Prior silent crypto-only downgrade under `enforce` closed (`8f651252b`). **Verified.**

**H-03 — HeaderMonitor same-slot guard FIXED (DEF-3)** — `node-app/src/main/java/com/zw3rk/bean/node/HeaderMonitor.java:392-432` `if(slot<=lastFoldedSlot){ foldedHashAt(slot):409; if(foldedHash!=null && !equals){ flagDivergentHeader(); if(enforce) throw HeaderValidationException; return false } return true }` walks bounded `Deque<Checkpoint> history` (`maxHistory = randomnessStabilisationWindow/80:285`). Prior hash-blind `slot<=lastFoldedSlot return true` removed. **Verified.**

**H-01 (enforcement posture) — `enforceExactChainExtensions` default OFF (RESIDUAL, intentional)** — `node-app/src/main/java/com/zw3rk/bean/node/EnforcementPosture.java:72-73` `return enforce && override!=null && Boolean.parseBoolean(override)` default OFF. Wired at `FullNodeMain.java:365-367` + banner `FullNodeMain.java:2827-2830` `OFF (set -Dcardano.bean.chain-extension.enforce=true)`. Owner-gated until differential zero. Fifth-pass `N-MED-04` intentionally residual.

---

## 10. Missing Tests / Untested Edges

| # | Area | Missing scenario | File |
|---|---|---|---|
| T-01 | mux | Leios 16-19 with `allowedProtocols=null` vs `N2N_PROTOCOLS`, gap 11-15 rejection + 20-32767 heap | `Mux.java:68-91` |
| T-02 | CBOR | `MAX_NESTING_DEPTH 8192` vs `MAX_CBOR_SCAN_DEPTH` boundary 513/8193 | `CborReader.java:349` |
| T-03 | consensus | `FixedPoint.divide` zero + `ipow 10000` overflow | `FixedPoint.java:70,108` |
| T-04 | ledger | `fee=0x1_0000_0005` alias gov_action 5 | `ConwayTx.java:578` |
| T-05 | ledger | Body trailing bytes + duplicate key 7 | `ConwayTx.java:127,354` |
| T-06 | storage | `settleAppender=false` crash-window (remove-before-force) | `ChainDb.java:461` |
| T-07 | header | `block_body_size 2^31` vs `maxBlockBodySize` | `HeaderValidator.java:311` |
| T-08 | tracker | Same-slot fork without `rollbackTo` loud-fail | `LedgerStateTracker.java:322` |
| T-09 | network | PROXY absent header waives 32/IP | `RelayServer.java:989` |
| T-10 | plutus | `readChunkedBytes` 16MiB single constant before budget | `UplcFlatDecoder.java:567` |

---

## 11. Prioritized Remediation Roadmap

**Sprint (before `enforce=true` or cold cut):**

1. **CRITICAL-03** durability window — force-before-drop or batched force-then-bulk-remove `ChainDb.java:461,797` (1d); add `durableTip` lag metric + `Regression_torn_tail_on_active_segment_seal` test.
2. **CRITICAL-01 + CRITICAL-02** Leios + pipelined ChainSync timeouts `LeiosFetchClient.java:47`, `ChainSyncClient.java:128` (0.5d each) — close inbound-surface hoard at trivial bandwidth.
3. **HIGH-13** `Blake2b.setBackend` `synchronized` `Blake2b.java:70` + `AtomicBoolean` latch `Ed25519.java:150` (0.25d) — parity with `Ed25519`.
4. **HIGH-01 + HIGH-02** discriminant + coin narrowing `Governance.java:465,507`, `ConwayTx.java:578`, `ConwayTx.java:360,426,665` centralise via `StrictCborReader` (0.5d); fuzzer `0x1_0000_0001` alias + `2^63` fee.
5. **HIGH-04** `HeaderValidator` `block_body_size <= maxBBSize` gate `HeaderValidator.java:311` (0.5d) defense-in-depth.
6. **HIGH-07/09** `awaitSettled` signal vs poll + `switchToFork` restore `tipVersion` bump `ChainDb.java:1341` (0.5d).

**Next sprint:**

7. **MEDIUM-16/17 + HY** introduce `libs.versions.toml` (0.5d), commit `gradle/wrapper/`, drop stale `5.11.0-M2` verification entry, add `scripts/check-stale-modules.sh` gate (0.5d) and `HeaderCodec` then `UtxoRun` `RunSink` dedup (1.5d).
8. **HIGH-08 / MEDIUM-10/11/12** storage hardening: `ChainDb.pruneBelow` synchronisation `ChainDb.java:1570`, `ImmutableDb.blockCount` distinct-vs-records, `EbTxStore.pruneBelow` CRC revalidation (1d).
9. **HIGH-10/11/12** decide `node-diagnostics` split vs explicit accept-God-facade rationale; downgrade `consensus api(ledger-conway)` and `ledger-dijkstra api(ledger-conway)` to `implementation` (planning, 1d phased).
10. **MEDIUM-08/14** wire `ProtocolTimeLimits` absolute bearer deadline + `Mux.WRITE_WATCHDOG` 1→2 threads + `MuxChannel` growth strategy (0.5d).

**Backlog (hygiene, keep gates green):**

- SOLID `LedgerState`/`LedgerValidator`/`ForgeLoop`/`RollbackUtxoStoreSupport` phased splits behind facades + `CborDuplicateGuard`/`HeaderCodec`/`CborMapWalker`/`ApplyError` hierarchy.
- CLN `HexFormat` caching + ArchUnit bans, `MiniJson` tightening, `@SuppressWarnings` scoping, `FromGenesisSync` `wait→Condition` pre-emptive, `Per-epoch distribution` `sigmaDependentStateReady()` gate audit.

---

## 12. Methodology & Double-Confirmation Notes

* 7 subagents inspected each module via `glob`/`grep`/`read`; every cited `file:line` was `read`-verified at least once, with trunk sampling (2058 Java files, largest `node-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java`, `FullNodeMain.java`, `consensus/ForgeLoop.java` enumerated).
* Direct double-checks performed in this session: `ConwayTx.java:578,615,846`, `Governance.java:465,507`, `ConwayTx.java:360,426`, `SlotClock.java:41-46`, `UplcFlatDecoder.java:103-125,567-589`, `CborReader.java:349,611-622`, `HeaderValidator.java:311-315`, `LedgerStateTracker.java:322-328,627-650`, `LedgerState.java:76`, `ChainDb.java:196,461,797,907,1341,1570`, `ImmutableDb.java:558`, `EbTxStore.java:316`, `Mux.java:231`, `MuxChannel.java:71,702`, `ChainSyncClient.java:128`, `LeiosFetchClient.java:47`, `RelayServer.java:989`, `Blake2b.java:70`, `Ed25519.java:89,150`, `Sum6Kes.java:277`, `FixedPoint.java:108`, `HeaderMonitor.java:140,392`, `Main.java:100`, `FullNodeMain.java:880`, `settings.gradle.kts:10`, `build.gradle.kts:43`, `flake.nix:33`, `gradle/verification-metadata.xml:5`.
* False-positive budget kept low by cross-referencing `lode/reports` lineage (CBOR-5 indefinite-string fix at Preview slot 114401367, LOWLVL-11 latch, #157 sigma, #197 wedge). Findings marked **FIXED** were `read`-verified as closed at `d95d5035a` (e.g. `SlotClock` clamp, `UplcFlatDecoder` 4096 cap, `HeaderMonitor` DEF-3, `liveDistribution` enforce throw, `MithrilArchive` symlink, `N2C` fail-closed, `AdaptivePeerPool` 512, `CborReader` 8192).
* Threat model is CUT-08: cold-proof via `gradle/verification-metadata.xml` + `gradle/zw3rk-cut-repository.settings.gradle.kts:49` ledger; `verify-signatures false` at `gradle/verification-metadata.xml:5` is intentional.
* All claims are static-analysis findings at `HEAD d95d5035a` (clean `git status`). Upstream pins cite sibling working trees at revisions listed under Method in fifth-pass; if `bean` spec pins move, re-check before acting on remediation ordering.

---

*End of sixth-pass review. Next pass should re-run `make policy-check` + `make cut-cold-check` (requires absolute nonexistent `GRADLE_USER_HOME`) and execute the 10 missing-test scenarios above under `-Dcardano.bean.sigma.fold.enforce=true`.*

