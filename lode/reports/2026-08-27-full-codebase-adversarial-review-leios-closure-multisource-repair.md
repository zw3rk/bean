# Deep Adversarial Code Review — cardano-bean

**Date:** 2026-08-27 · **Branch:** `feat/leios-closure-multisource-repair` (`8821a8a97`) · **Readiness:** `READY_ZW3RK_NODE_ONLY` / `READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY`
**Scope:** Full repository architecture + branch changes (`feat/leios-closure-multisource-repair` vs `master`), verified against source
**Method:** 6 parallel review agents (consensus, Leios branch, crypto/storage/CBOR, network/ledger/node, branch diff) + lead double-confirmation via `read` on every cited `file:line`. Bugbot and Security Review subagents could not run — branch diff too large for diff-based tooling. Findings below come from targeted module reviews and direct code inspection.

---

## Executive Summary

The repository shows mature defensive engineering: extensive regression tests, documented incident-driven fixes, fail-loud patterns in UTxO/σ sinks, and hardening from six prior review passes. The **highest-risk defects cluster in two areas**:

1. **Leios closure stall (this branch)** — production wiring defeats the stall's core purpose; the 120s hold does not actively redial peers after the shared 3-round budget is spent.
2. **GovernanceTracker sink contract gap (pre-existing)** — governance state does not follow the same Dijkstra/EB folding contract as `LedgerStateTracker` and `SnapshotUtxoLsm`, causing frozen or incomplete governance on Leios networks.

**Counts (verified only):**

| Severity | Count |
|----------|-------|
| Critical | 0 |
| High | 4 |
| Medium | 12 |
| Low | 7 |

---

## Architectural Assessment

### Layering model

Bean follows a clean composition-root pattern (`FullNodeMain`) wiring:

```
Network (mux/diffusion/protocols)
    → Follow/Producer (node-app)
        → BlockSink composite (UTxO + σ + governance + mempool)
            → Ledger validators (conway/dijkstra)
            → Storage (ChainDb, EbTxStore, ImmutableDb, LSM)
```

### Strengths

- **BlockSink contract** (`BlockSink.java`) explicitly documents 3-arg `applyBlock` for EB tx bodies and `applyCertifiedBlock` authority semantics — a thoughtful protocol seam.
- **Composite rollback** (`CompositeBlockSink`) provides all-or-nothing fan-out with reverse rollback on failure.
- **Defense in depth** on network ingress: mux SDU caps, BlockFetch batch limits, TxSubmission2 outstanding caps, CBOR depth/length guards.
- **Incident-driven regression tests** — each major bug class has a named `Regression_*` test documenting the failure mode.

### Structural weakness: sink contract parity

Three sinks must stay synchronized on every adopted block:

| Capability | `LedgerStateTracker` | `SnapshotUtxoLsm` | `GovernanceTracker` |
|---|---|---|---|
| Dijkstra blocks (`isParsed()`) | ✅ | ✅ | ❌ `isConway()` only |
| EB tx body fold (3-arg) | ✅ | ✅ | ❌ default drops |
| DEF-3 same-slot fork fail-loud | ✅ | ✅ | ❌ silent skip |
| `applyCertifiedBlock` override | ✅ | via delegate | ❌ |

`CompositeBlockSink` cannot compensate for a sink that **silently skips work** rather than throwing. Governance is the outlier and will diverge from UTxO/σ on Dijkstra/Leios chains.

### Branch architecture concern: shared budget vs stall

`LeiosSharedClosureBudget` correctly prevents UTxO and σ from running independent 3-round campaigns (which caused split verdicts). But it was not designed for the stall phase, which needs **unlimited** dials within the stall window. The stall and budget are composed in a way that makes them mutually exclusive in production.

---

## Verified Findings (Detailed)

### HIGH-01 — Leios stall does not redial after shared budget exhaustion

**Severity:** High  
**Branch:** Yes (regression in production wiring)  
**Location:** `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosSharedClosureBudget.java:137-141`, `node-app/src/main/java/com/zw3rk/bean/node/EbFoldingBlockSink.java:759-809`, `node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java:1998`

`obtainClosure()` spends 3 budget rounds, then enters `stallForClosure()` which calls `closureFetcher.fetch()` in a loop for up to 120s. But production wraps the dialer:

```java
// LeiosSharedClosureBudget.java:137-141
if (current.roundsUsed >= roundsPerClosure) {
  // The budget decided this EB. Both fold sinks read the one answer, so they cannot fold
  // different things for the same certified EB.
  return current.obtained;
```

Once `roundsUsed >= 3`, every stall `fetch()` returns immediately without calling `targetDial` / `LeiosClosureSources.sweep`. The stall degrades to polling `heldClosure()` + 1s sleeps — contradicting the log message at `EbFoldingBlockSink.java:797` ("still dialing every source").

**Impact:** The 2026-08-25 incident fix is ineffective. A closure servable during the stall window (but missed in the first 3 sweeps) will not be actively fetched. Body-only concession and ledger divergence follow.

**Why tests miss it:** `Regression_closure_stall_before_conceding_body_only` uses a raw fetcher, not `LeiosSharedClosureBudget`.

---

### HIGH-02 — Both fold sinks each run the full stall window sequentially

**Severity:** High  
**Branch:** Yes  
**Location:** `node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java:2137-2154`, `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/CompositeBlockSink.java:48-49`, `node-app/src/main/java/com/zw3rk/bean/node/EbFoldingBlockSink.java:788-843`

Both `utxoFoldSink` and `sigmaFoldSink` get `setClosureStallMillis(liveClosureStallMillis)` (default 120s). `CompositeBlockSink` applies sinks sequentially; each independently runs `obtainClosure()` → `stallForClosure()`.

**Impact:** A single unobtainable CertRB can block chain adoption for ~240s stall + 2×(3×10s await) ≈ **5 minutes**. During this window the node cannot advance; Leios vote/certify windows may be missed. Combined with HIGH-01, the second sink's stall adds latency without additional dials.

---

### HIGH-03 — GovernanceTracker skips all Dijkstra ranking blocks

**Severity:** High  
**Branch:** No (pre-existing)  
**Location:** `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/GovernanceTracker.java:233-237`

```java
// GovernanceTracker.java:233-237
public synchronized void applyBlock(LedgerPoint point, byte[] rawBlock) {
  BlockView block = BlockView.decode(rawBlock);
  if (!block.isConway()) {
    return; // we follow only the Conway tip
  }
```

`LedgerStateTracker` was fixed to use `block.isParsed()` (Conway **or** Dijkstra):

```java
// LedgerStateTracker.java:309-310
if (!block.isParsed()) {
  return; // skip eras bean does not parse; fold Conway AND Dijkstra (the Leios RB era)
```

**Impact:** On Dijkstra/Leios networks (magic-164), governance state freezes at the Conway→Dijkstra boundary. Proposals, votes, and DRep delegations in Dijkstra blocks are never folded. `GetProposals`, ratification inputs, and DRep queries diverge from the followed chain.

---

### HIGH-04 — EB-carried governance transactions never folded

**Severity:** High  
**Branch:** No (pre-existing)  
**Location:** `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/GovernanceTracker.java` (no 3-arg override); `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/BlockSink.java:41-43`

`GovernanceTracker` only implements 2-arg `applyBlock`. The default 3-arg form discards EB bodies:

```java
// BlockSink.java:41-43
default void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
  applyBlock(point, rawBlock);
}
```

`LedgerStateTracker` correctly overrides:

```java
// LedgerStateTracker.java:214-220
@Override
public synchronized void applyBlock(
    LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
  applyDecodedBlock(
      point, BlockView.decode(rawBlock), null, endorserBlockTxBodies, FoldAuthority.LOCAL);
```

**Impact:** On Linear Leios, governance transactions carried only in Endorser Blocks (the common case) are invisible to governance state while UTxO and σ track them.

---

### MEDIUM-01 — Failed refold marker permanently disables automatic repair

**Severity:** Medium  
**Branch:** Yes  
**Location:** `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosClosureRepair.java:151-178`, `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosRefoldMarker.java:56-76`

On recovery: fault removed from `pending` → `refoldRequested` CAS to `true` → `LeiosRefoldMarker.request()`. If marker write fails (I/O error, permissions, full disk), the method logs ERROR and returns without throwing. `refoldRequested` stays `true` forever; the fault is already gone from the queue.

**Impact:** Node runs with diverged ledger, status shows repair was requested, but no automatic rebuild on restart. Operator must notice the ERROR log and rebuild manually — the scenario this branch aims to eliminate.

---

### MEDIUM-02 — GovernanceTracker missing DEF-3 same-slot fork detection

**Severity:** Medium  
**Location:** `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/GovernanceTracker.java:238-241` vs `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/LedgerStateTracker.java:314-328`

Governance silently returns on same-slot re-delivery; UTxO/σ throw `IllegalStateException` on a different hash at the same slot without `rollbackTo`.

**Impact:** Governance provides no independent fail-loud signal for same-slot fork anomalies. Combined with HIGH-03, a lagging governance `currentPoint` can mask conflicts.

---

### MEDIUM-03 — Governance `rollbackTo` no-ops when governance lags behind rollback target

**Severity:** Medium (consequence of HIGH-03)  
**Location:** `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/GovernanceTracker.java:474-482`

```java
// GovernanceTracker.java:479-481
if (currentPoint != null && point.slot() >= currentPoint.slot()) {
  return;
}
```

When governance has lagged (Dijkstra blocks skipped), a reorg rollback to slot S where S > governance's `currentPoint` is treated as forward/no-op.

**Impact:** After reorg on a Dijkstra chain, governance state may reflect a prefix that doesn't correspond to any point on the adopted chain.

---

### MEDIUM-04 — DijkstraLedgerValidator.validate() omits validity interval check

**Severity:** Medium  
**Location:** `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java:313-341`, `node-app/src/main/java/com/zw3rk/bean/node/localclient/LedgerHandleTxApplier.java:184-205`

`validate()` calls `conwayValidator.applyTransaction()` without `requireValidityInterval`. The block path (`applyBlockTransaction`) does check intervals. Mempool path also checks.

**Impact:** `LedgerHandleTxApplier` and other direct `validate()` callers can accept transactions outside `[invalid_before, invalid_hereafter)` that cardano-node rejects.

---

### MEDIUM-05 — Producer forges on header-monitor-flagged tips in monitor mode

**Severity:** Medium  
**Location:** `node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java:1451-1478`

When `headerDiverged(tip)` is true and `enforce` is false, the gate logs a warning and **returns `true`** (continue forging).

**Impact:** Producer can forge on tips bean's own header validation rejected. Risk of self-orphans or forging on invalid tips unless `--enforce-validation` is set.

---

### MEDIUM-06 — HeaderMonitor verdict ignored on adoption path in monitor mode

**Severity:** Medium  
**Location:** `node-app/src/main/java/com/zw3rk/bean/node/NodeFollower.java:1152-1157`, `node-app/src/main/java/com/zw3rk/bean/node/HeaderMonitor.java:663-712`

`headerMonitor.check(hdr)` returns `false` on failure in monitor mode but adoption proceeds. Failed headers still advance Praos nonces.

**Impact:** Monitor mode is explicitly for soak, but if treated as protection, the node adopts headers it rejected and advances `liveEpochNonce()` used by the producer.

---

### MEDIUM-07 — ChainSync `AwaitReply` blocks indefinitely on pipelined follow

**Severity:** Medium  
**Location:** `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/ChainSyncClient.java:85-91`, `node-app/src/main/java/com/zw3rk/bean/node/NodeFollower.java:711`

Post-`AwaitReply` receive has no agency timeout (deliberate per BEAN-AR-20260818-16). Pipelined follow calls `receiveNext()` without timeout.

**Impact:** A peer that answers KeepAlive but stalls ChainSync can pin the follow thread until mux read timeout (60s) or the stall watchdog (only when peer is ahead). Partially mitigated.

---

### MEDIUM-08 — σ-fold monitor mode commits blocks with dropped stake effects

**Severity:** Medium (documented, default posture)  
**Location:** `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/LedgerStateTracker.java:526-556`

Default `foldFailureEnforce = false`. Decode failures in σ fold are dropped; block still commits. `SigmaFoldCensus` quarantines leadership only if callers honor `sigmaDependentStateReady()`.

**Impact:** Silent σ divergence from UTxO until quarantine is respected.

---

### MEDIUM-09 — Governance tx drops are permanent with no readiness gate

**Severity:** Medium  
**Location:** `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/GovernanceTracker.java:117-129, 446-457`

`droppedTxCount` is intentionally not rolled back on reorg. Unlike σ, there is no `govStateReady()` gate for consumers.

**Impact:** Transient decode failure leaves permanent hole in governance view even after reorg.

---

### MEDIUM-10 — AdaptivePeerPool can overshoot MAX_CANDIDATES under concurrency

**Severity:** Medium  
**Location:** `node-app/src/main/java/com/zw3rk/bean/node/sync/AdaptivePeerPool.java:70-87`

Per-element size check without synchronization. Concurrent refill threads can push pool above 512.

**Impact:** Weakens P-MED-02 flood defense under parallel PeerSharing harvest.

---

### MEDIUM-11 — ImmutableDb segment records have no payload integrity check on read

**Severity:** Medium  
**Location:** `storage/src/main/java/com/zw3rk/bean/storage/Segment.java:507-550` (append), `581-591` (read)

Stored hash is never recomputed/verified on read. Contrast `EbTxStore` which uses CRC-32 (though see MEDIUM-12).

**Impact:** Silent bit-rot can serve corrupted header/body bytes under the original hash key until a peer re-validates.

---

### MEDIUM-12 — EbTxStore `get()` does not re-verify CRC-32

**Severity:** Medium  
**Location:** `storage/src/main/java/com/zw3rk/bean/storage/EbTxStore.java:223-241`, `429-447`

CRC verified in `scan()` and `pruneBelow()` but not on every `get()`.

**Impact:** Post-index corruption yields wrong EB transaction bodies without checksum failure.

---

### MEDIUM-13 — Test gap: stall not validated under production fetcher stack

**Severity:** Medium (test gap enabling HIGH-01)  
**Location:** `node-app/src/test/java/com/zw3rk/bean/node/leios/Regression_closure_stall_before_conceding_body_only.java:144-158`

No test composes `LeiosSharedClosureBudget` + `setClosureStallMillis()` + multi-source sweep as `FullNodeMain` does.

---

### LOW-01 — IPv6 endpoints silently dropped from closure sources

**Location:** `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosClosureSourceResolver.java:105-107`

`split(":")` rejects `[2001:db8::1]:3001` (4+ parts). Source silently skipped.

---

### LOW-02 — Repair worker defers first sweep by full retry interval

**Location:** `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosClosureRepair.java:121-128`

60s sleep before first `runOnce()`. Adds latency to automatic recovery.

---

### LOW-03 — Ed25519 BouncyCastle fallback on non-require entry points

**Location:** `crypto/src/main/java/com/zw3rk/bean/crypto/Ed25519.java:54-57`, `node-app/src/main/java/com/zw3rk/bean/node/NativeCrypto.java:44-56`

Production node uses `requireLibsodiumEd25519()` (`FullNodeMain.java:4039`). Tools/replay/sync mains use best-effort `installLibsodiumEd25519()`.

**Impact:** Tooling/CI paths could accept torsion signatures cardano-node rejects. Not a production node risk if `require` is always used.

---

### LOW-04 — EbTxStore `get()` truncates `recordLen` to `int`

**Location:** `storage/src/main/java/com/zw3rk/bean/storage/EbTxStore.java:231`

Theoretical overflow if record > 2 GiB.

---

### LOW-05 — `UtxoRun` index sort check disableable via system property

**Location:** `storage/src/main/java/com/zw3rk/bean/storage/UtxoRun.java:97-119`

`-Dcardano.bean.utxorun.skipSortCheck=true` disables ascending-index validation.

---

### LOW-06 — CBOR `skipValue()` materializes indefinite-length strings

**Location:** `cbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java:419-425, 521-524`

Allocation amplifier on skip-only paths; bounded by Cardano tx/block sizes in practice.

---

### LOW-07 — Treasury withdrawal apply silently no-ops on >63-bit aggregate

**Location:** `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java:2008-2018`

Unlikely on-chain but fail-open apply path.

---

## Areas Reviewed With No Verified Defects

- **Mux/SDU reassembly** — ingress caps enforced (`MuxChannel`, `Mux.java`)
- **BlockFetch batch limits** — byte/count caps present
- **TxSubmission2** — outstanding/request caps
- **Blake2b/Ed25519 backend latch** — synchronized install + atomic CAS (`BackendLatchTest`)
- **ChainDb rollback/settle fencing** — APPEND-THEN-REMOVE, `settleInFlight` documented
- **Leios multisource sweep logic** — dedup, rotation, throw containment correct
- **Closure repair uses unwrapped `targetDial`** — intentionally bypasses shared budget
- **RelayBlockPushClient ack timeout** — fixed on branch (prior swallowing bug)
- **LeiosFetch bounded receives** — fixed in sixth-pass (CRITICAL-01 partial)

---

## Remediation Checklist

Use this as an actionable work queue. Items are ordered by priority.

### P0 — Fix before merging branch

- [ ] **R-01** Make stall dials bypass `LeiosSharedClosureBudget`. Options: (a) pass raw `targetDial` into `stallForClosure`, (b) add `fetchUnbudgeted()` to budget wrapper, or (c) reset/increment budget for stall phase. Verify stall actually sweeps all sources.
- [ ] **R-02** Run stall on only one sink (or share stall result). E.g. hoist `obtainClosure` above the composite, or have σ reuse UTxO's closure result via shared state. Eliminate 2×120s sequential blocking.
- [ ] **R-03** Add integration test: `LeiosSharedClosureBudget` + `setClosureStallMillis` + multi-source sweep, asserting fetches continue after budget exhaustion during stall.
- [ ] **R-04** Fix refold repair durability: don't set `refoldRequested=true` until marker write succeeds; or retry marker write on subsequent `runOnce()` sweeps; don't remove fault from `pending` until refold is confirmed written.

### P1 — Governance sink parity (pre-existing, blocks correct Leios governance)

- [ ] **R-05** Change `GovernanceTracker.applyBlock` gate from `isConway()` to `isParsed()`.
- [ ] **R-06** Override 3-arg `applyBlock(point, rawBlock, endorserBlockTxBodies)` in `GovernanceTracker` — fold EB tx governance/delegation same as RB txs.
- [ ] **R-07** Override `applyCertifiedBlock` if governance folding needs authority semantics on certified path.
- [ ] **R-08** Add DEF-3 same-slot fork fail-loud guard (mirror `LedgerStateTracker.java:322-328`).
- [ ] **R-09** Add regression tests: `GovernanceTracker` folds Dijkstra block; folds EB-carried governance tx; fails loud on same-slot fork.
- [ ] **R-10** Add `govStateReady()` gate (mirror `sigmaDependentStateReady()`) or make governance drops fail-loud in enforce mode.

### P2 — Validation and producer safety

- [ ] **R-11** Thread `slot` through `DijkstraLedgerValidator.validate()` and call `requireValidityInterval`.
- [ ] **R-12** Document or change default producer posture: consider not forging on `headerDiverged` tips even in monitor mode (or make monitor-only adoption also skip nonce evolution).
- [ ] **R-13** Evaluate ChainSync `AwaitReply` timeout with peer-health integration (balance BEAN-AR-20260818-16 idle-peer churn vs stall risk).

### P3 — Storage integrity

- [ ] **R-14** Add payload hash verification on `Segment.read()` (recompute Blake2b-256 of header, compare to stored hash).
- [ ] **R-15** Add CRC-32 verification on every `EbTxStore.get()` read path.

### P4 — Hardening and edge cases

- [ ] **R-16** Parse bracketed IPv6 in `LeiosClosureSourceResolver.parse()` (e.g. `[host]:port[:magic]`).
- [ ] **R-17** Run `LeiosClosureRepair.runOnce()` once before first sleep interval.
- [ ] **R-18** Synchronize `AdaptivePeerPool.add()` or use atomic size check.
- [ ] **R-19** Audit all entry points: ensure consensus paths use `requireLibsodiumEd25519()`, not `install`.
- [ ] **R-20** Fix `EbTxStore.get()` `long`→`int` truncation guard.
- [ ] **R-21** Review `LedgerState.applyEnactedTreasuryWithdrawals` >63-bit path — fail-loud instead of no-op.

### P5 — Test and observability

- [ ] **R-22** Add `GovernanceTrackerTest` cases for Dijkstra era and EB bodies (currently no Dijkstra/EB coverage in test file).
- [ ] **R-23** Add metric/alert for stall rounds that produce zero dials (detect budget-stall interaction in production).
- [ ] **R-24** Log WARNING when `LeiosClosureSourceResolver` drops unparseable peer specs (not just silent skip).

---

## Summary Table

| ID | Sev | Area | Finding | Branch? |
|----|-----|------|---------|---------|
| HIGH-01 | High | Leios | Stall doesn't redial after budget exhausted | Yes |
| HIGH-02 | High | Leios | Double stall on UTxO + σ sinks (~5 min block) | Yes |
| HIGH-03 | High | Consensus | GovernanceTracker skips Dijkstra blocks | No |
| HIGH-04 | High | Consensus | EB governance txs never folded | No |
| MED-01 | Med | Leios | Failed refold marker disables repair permanently | Yes |
| MED-02 | Med | Consensus | No DEF-3 fork detection in governance | No |
| MED-03 | Med | Consensus | Governance rollbackTo no-op when lagged | No |
| MED-04 | Med | Ledger | Dijkstra validate() omits validity interval | No |
| MED-05 | Med | Producer | Forges on monitor-flagged divergent tips | No |
| MED-06 | Med | Follow | Header verdict ignored in monitor adoption | No |
| MED-07 | Med | Network | ChainSync AwaitReply unbounded block | No |
| MED-08 | Med | Consensus | σ-fold monitor drops stake effects silently | No |
| MED-09 | Med | Consensus | Governance drops permanent, no gate | No |
| MED-10 | Med | Sync | Peer pool cap race | No |
| MED-11 | Med | Storage | ImmutableDb no read integrity check | No |
| MED-12 | Med | Storage | EbTxStore get() skips CRC | No |
| MED-13 | Med | Test | Stall test gap for production stack | Yes |
| LOW-01–07 | Low | Various | IPv6, repair delay, crypto tooling, etc. | Mixed |

---

## Conclusion

The branch's multisource repair design is sound in isolation (`LeiosClosureSources`, `LeiosClosurePuller`, repair loop bypassing budget), but **HIGH-01 and HIGH-02 undermine its effectiveness in production**. Fixing those plus governance sink parity (HIGH-03/04) should be the top priorities before treating this branch as production-ready for Leios networks.
