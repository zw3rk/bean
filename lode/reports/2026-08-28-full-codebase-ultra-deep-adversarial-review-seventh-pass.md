# Ultra-Deep Adversarial Code Review — cardano-bean (seventh pass)

**Date:** 2026-08-28 · **Branch:** `feat/leios-closure-multisource-repair` · **HEAD:** `fca32b08c` (+ uncommitted stall/budget working-tree fixes) · **Readiness:** `READY_ZW3RK_NODE_ONLY` / `READY_OWNER_SPECIFIC_NOTICE_ASSEMBLY`

**Scope:** Full repository + branch + uncommitted working tree. Prior passes through 2026-08-27 and the 2026-08-25 verification memo were treated as disposition history, not as a work list.

**Method:** 5 parallel specialist subagents (uncommitted stall fix · Leios/multisource · consensus/ledger · network/storage/crypto · architecture) + lead double-confirmation via `read`/`grep` on every cited `file:line`. Severity: CRITICAL (chain-split / fund loss / unbootable), HIGH (accept-invalid / reject-valid / silent ledger-half divergence), MEDIUM (DoS / recovery / integrity / TOCTOU), LOW (hygiene / tooling / bounded residual).

**Adjudication rule (from `lode/reports/2026-08-25-verification-of-ultra-deep-review.md`):** a finding is reported only when the defect is demonstrated from code, the proposed fix would not regress a deliberate contract, and severity is justified. Speculative “tighten this” items and deliberate monitor/enforce ladder postures are excluded.

---

## 0. Executive Summary

**Verdict: No open CRITICAL. 4 HIGH remain (2 Leios fold-decision gaps on this branch; 2 pre-existing GovernanceTracker Dijkstra/EB gaps that need a careful separate fix). The uncommitted working-tree fix correctly closes the Aug-27 HIGH-01/HIGH-02 stall wiring defects.**

The codebase continues to show strong defensive engineering: BlockSink contracts, composite rollback, incident-named `Regression_*` tests, libsodium required at consensus entry points, and mux/protocol ingress caps. The Leios closure stall + multisource repair design is sound in isolation; remaining HIGH risk is that **fetch-budget sharing is not fold-decision sharing**.

**Counts (deduplicated, open, verified):**

| Severity | Count |
|----------|-------|
| Critical | 0 |
| High | 4 |
| Medium | 8 |
| Low | 6 |
| **Total** | **18** |

**Working-tree status (not yet committed):** `fetchUnbudgeted` + UTxO-only stall + 45s default + backoff + composed regression — **verified correct for stated intent**. Residual risks below assume that change lands.

---

## 1. Architectural Assessment

### Layering

```
Network (mux / diffusion / protocols)
  → Follow / Producer (node-app)
      → BlockSink composite (UTxO · governance · enactors · σ · mempool)
          → validators (conway / dijkstra)
          → storage (ChainDb · EbTxStore · ImmutableDb · LSM)
```

Composition root: `FullNodeMain` / `NodeBootstrap.composeFollowSink`. Leios certification fold is **per-sink decoration** (`EbFoldingBlockSink` wraps UTxO and σ individually), not a composite-level fan-out of certified closures. That design correctly keeps UTxO/σ on the certificate path, but leaves bare siblings (governance, enactors) on the 2-arg body-only path.

### Sink contract parity (live state)

| Capability | `LedgerStateTracker` / σ | `SnapshotUtxoLsm` / MultiFork | `GovernanceTracker` |
|---|---|---|---|
| Dijkstra bodies | `isParsed()` + `ConwayShapedBody.of` | `ConwayShapedBody.of` | **`isConway()` only** + raw `ConwayBlockBody.decode` |
| EB / certified fold | via `EbFoldingBlockSink` | via `EbFoldingBlockSink` | **not wrapped** → never sees EB txs |
| DEF-3 same-slot fail-loud | yes | LSM yes; **MultiFork silent skip** | silent skip |

### Branch architecture: budget vs fold decision

`LeiosSharedClosureBudget` shares **dial rounds and the dial verdict**. Both sinks still decide the fold from `heldClosure()` / `awaitClosure()` against the store. That asymmetry is the root of HIGH-01 below. The uncommitted UTxO-only stall shrinks one window; it does not close the store-poll gap on σ.

### Deliberate postures (not defects)

- HeaderMonitor / producer monitor vs `--enforce-validation` enforcement-flip ladder.
- σ-fold default MONITOR (`foldFailureEnforce=false`) with census quarantine.
- ChainSync post-`AwaitReply` unbounded receive (BEAN-AR-20260818-16).
- Libsodium **required** at `FullNodeMain` / `Main` / `LocalNodeMain` / `ForgeServeMain` (CRY-1/POOLCRY-1 already shipped).

### Harmful fixes (do not apply)

| Tempting fix | Why it is harmful |
|---|---|
| `GovernanceTracker`: flip `isConway()` → `isParsed()` only | CIP-176 non-segregated Dijkstra has **one** body segment; `ConwayBlockBody.decode` does `segments.get(1)` → `IndexOutOfBoundsException` → composite park-by-throw wedge. Needs `ConwayShapedBody.of` + containment. |
| Reset / increment shared budget during stall | Re-opens the UTxO/σ **split dial verdict** the budget exists to prevent. |
| “Fix” monitor-mode tip forging / header adoption | Deliberate soak ladder; enforce is the opt-in. |
| Re-clone KES seeds / re-add PERF-4/5 defensive clones / timeout LOW egress | Already adjudicated harmful in the 2026-08-25 verification memo. |

---

## 2. Verified Findings

### HIGH-01 — Shared fetch budget does not share fold decision; σ can fold WITH after UTxO body-only

**Severity:** High · **Branch:** Yes (residual after uncommitted stall fix)  
**Location:** `EbFoldingBlockSink.java:769-793`, `LeiosSharedClosureBudget.java:137-141`, `FullNodeMain.java:2159-2164`

After the UTxO sink stalls, concedes, and applies body-only, σ still runs the full `obtainClosure` loop. Budgeted `fetch` returns the cached miss without dialling, but **`awaitClosure` always runs** (up to `CLOSURE_FETCH_ATTEMPTS × closureWaitMillis` ≈ 3 × 10 s):

```769:793:node-app/src/main/java/com/zw3rk/bean/node/EbFoldingBlockSink.java
  private List<byte[]> obtainClosure(Announced parent, LedgerPoint certifyingPoint) {
    List<byte[]> held = heldClosure(parent);
    if (held != null) {
      return held;
    }
    for (int attempt = 0; attempt < CLOSURE_FETCH_ATTEMPTS; attempt++) {
      // ...
      if (closureFetcher.fetch(...)) { /* ... */ }
      held = awaitClosure(parent);   // ALWAYS polls the store, even on a cached miss
      if (held != null) {
        return held;
      }
    }
    return stallForClosure(parent, certifyingPoint);
  }
```

**Sequence:** UTxO concedes body-only → ladder / standing pull / repair deposits into `demoLeiosStore` → σ’s `awaitClosure` sees it → folds WITH. Same split class `LeiosSharedClosureBudget` was written to prevent (class doc lines 29–32). Removing σ’s stall shrinks one window; the ~30 s store-poll window remains.

**Impact:** Bean’s UTxO and σ halves diverge on one CertRB — the measured live failure mode that motivated the shared budget.

---

### HIGH-02 — Stall can concede while the closure is already held (no post-loop re-check)

**Severity:** High · **Branch:** Yes (amplified by uncommitted backoff)  
**Location:** `EbFoldingBlockSink.java:822-861`

`stallForClosure` checks `heldClosure` before sleeping, then sleeps (backoff up to 8 s), then only re-checks the deadline. A deposit during the final sleep is ignored; the method returns `null` → body-only. `awaitClosure` always re-checks before returning a miss; stall does not.

**Impact:** False concession after the data is already local. Combined with HIGH-01, σ can then fold WITH → split halves. Also queues a spurious repair/refold.

---

### HIGH-03 — GovernanceTracker skips all Dijkstra ranking blocks (gap real; one-line fix wedges)

**Severity:** High · **Branch:** No (pre-existing)  
**Location:** `GovernanceTracker.java:233-242` vs `LedgerStateTracker.java:309-310` / `ConwayShapedBody.java:48-70`

```233:242:consensus/src/main/java/com/zw3rk/bean/consensus/runtime/GovernanceTracker.java
  public synchronized void applyBlock(LedgerPoint point, byte[] rawBlock) {
    BlockView block = BlockView.decode(rawBlock);
    if (!block.isConway()) {
      return; // we follow only the Conway tip
    }
    // ...
    ConwayBlockBody body = ConwayBlockBody.decode(block.bodySegments());
```

σ was already fixed to fold Dijkstra via `isParsed()` + `ConwayShapedBody.of`. Governance still gates on Conway and decodes with raw `ConwayBlockBody.decode`.

**Correct fix path (SEPARATE branch):** use `ConwayShapedBody.of(block)` (handles CIP-176 non-segregated single-segment bodies via `decodeNonSegregated`), contain decode failures, add Dijkstra + EB test vectors. **Do not** flip the gate alone — `ConwayBlockBody.java:174-175` does `segments.get(1)` and throws on magic-164’s one-segment body → composite rollback loop.

**Impact:** On Dijkstra/Leios nets, live governance / DRep / proposal state freezes at the Conway→Dijkstra boundary.

---

### HIGH-04 — EB-carried governance transactions never reach GovernanceTracker

**Severity:** High · **Branch:** No (composition)  
**Location:** `FullNodeMain.java:2130-2165` (only UTxO/σ wrapped in `EbFoldingBlockSink`); `NodeBootstrap.java:207-222`; `BlockSink.java:41-43`

Follow composition fans governance as a bare sibling. CertRB application goes through each `EbFoldingBlockSink`’s 2-arg `applyBlock`, which then calls **its own** delegate’s `applyCertifiedBlock`. Governance never sits behind that decorator, and has no 3-arg / `applyCertifiedBlock` override → default drops EB bodies.

**Impact:** Governance txs carried only in certified EBs (common on Linear Leios) are invisible to `GovState` while UTxO/σ track them.

---

### MEDIUM-01 — Failed refold marker permanently disables automatic repair

**Severity:** Medium · **Branch:** Yes  
**Location:** `LeiosClosureRepair.java:149-178`, `LeiosRefoldMarker.java:56-76`

On recovery: fault removed from `pending` → `refoldRequested` CAS to `true` → `LeiosRefoldMarker.request()` swallows I/O failures (logs ERROR, no throw). Later recoveries skip `refoldNeeded`; restart sees no `REFOLD_REQUIRED` file.

**Impact:** Diverged ledger with status claiming refold was requested; automatic rebuild never runs. Operator must notice the ERROR log.

---

### MEDIUM-02 — Documented 45 s stall does not bound CertRB wall-clock under real obtain + sweep

**Severity:** Medium · **Branch:** Yes  
**Location:** `FullNodeMain.java:137-145, 2135` (`closureWaitMillis=10_000`); `LeiosEbFollower.TARGETED_REPLY_TIMEOUT_NANOS=10s`; `LeiosClosureSources.sweep`

Before stall, `obtainClosure` runs up to 3 × (dial + 10 s await). Each dial is a serial `sweep` with 10 s per source; the stall deadline is checked only between rounds. With N sources, one in-flight sweep can overrun the stall window by ≈ N × 10 s. Total CertRB hold can exceed `STALL_PEER_AHEAD_RECOVERY_MILLIS` (45 s) and approach / exceed `ADOPT_STUCK_WINDOW_MILLIS` (120 s) while the single chain-select thread is frozen.

**Impact:** Force-reconnect / false adopt-stuck alarms during the path meant to avoid ledger divergence; documentation overclaims alignment with the 45 s watchdog.

---

### MEDIUM-03 — DijkstraLedgerValidator.validate() omits validity-interval check

**Severity:** Medium · **Branch:** No  
**Location:** `DijkstraLedgerValidator.java:313-341`; `LedgerValidator.applyTransaction` (no interval); contrast `applyBlockTransaction` at `LedgerValidator.java:501`

`validate()` calls `conwayValidator.applyTransaction()`, which never calls `requireValidityInterval`. Mempool and block paths check intervals; `LedgerHandleTxApplier` (has slot context for layers) does not thread slot into validation.

**Impact:** Direct Dijkstra validation callers can accept txs outside `[invalid_before, invalid_hereafter)` that cardano-node rejects (`OutsideValidityIntervalUTxO`).

---

### MEDIUM-04 — MultiForkUtxoSink silent same-slot skip (no DEF-3)

**Severity:** Medium · **Branch:** No  
**Location:** `MultiForkUtxoSink.java:189-192` vs `SnapshotUtxoLsm.java:500-514` / `LedgerStateTracker.java:314-328`

```189:192:node-app/src/main/java/com/zw3rk/bean/node/MultiForkUtxoSink.java
    if (at != null && point.slot() <= at.slot()) {
      return;
    }
```

No same-slot different-hash fail-loud. Production live UTxO often sits behind this sink.

**Impact:** A same-slot fork folded without `rollbackTo` can be silently ignored at the multi-fork seam while LSM/σ would alarm.

---

### MEDIUM-05 — CompositeBlockSink does not fan out 3-arg / applyCertifiedBlock

**Severity:** Medium (landmine) · **Branch:** No  
**Location:** `CompositeBlockSink.java:36-50` (2-arg only); contract note at `BlockSink.java:62-65`

Production follow uses 2-arg apply into per-sink `EbFoldingBlockSink`, so today’s path works. Any future caller that invokes `composite.applyBlock(point, raw, ebTxs)` or `applyCertifiedBlock` inherits the default that **strips** EB bodies / authority — silent downgrade across every child.

**Impact:** Maintenance hazard; easy to reintroduce the from-genesis-utxo-eb-gap class of bug at the composite boundary.

---

### MEDIUM-06 — ImmutableDb Segment.read never verifies payload against stored hash

**Severity:** Medium · **Branch:** No  
**Location:** `Segment.java:581-591`; append stores hash without read-side recompute

**Impact:** Same-size bit-rot (or torn payload that still parses lengths) can be served under the original hash until a peer re-validates.

---

### MEDIUM-07 — EbTxStore.get() does not re-verify CRC-32

**Severity:** Medium · **Branch:** No  
**Location:** `EbTxStore.java:231-241`, `429-447` (CRC in scan/prune only)

**Impact:** Post-index corruption of EB tx bodies returned as valid closures to the fold path.

---

### MEDIUM-08 — AdaptivePeerPool constructor bypasses MAX_CANDIDATES

**Severity:** Medium (Low if seeds are always small) · **Branch:** No  
**Location:** `AdaptivePeerPool.java:57-59` vs `add()` at `:77-87`

`new AdaptivePeerPool(initial)` does `pool.addAll(initial)` with no 512 cap. Subsequent `add()` respects the cap but never shrinks an oversized seed.

**Impact:** An oversized initial list permanently defeats P-MED-02 flood defence.

---

### LOW-01 — Stall sleep not clamped to remaining deadline

**Location:** `EbFoldingBlockSink.java:847-849`  
Backoff sleep can overshoot the stall deadline by up to ~8 s after the last in-window round.

---

### LOW-02 — VolatileDb FD leak if rebuildIndex throws after open

**Location:** `VolatileDb.java:49-64`  
Confirmed actionable in the 2026-08-25 verification memo (legacy path). Close the channel before rethrow.

---

### LOW-03 — LeiosClosureSourceResolver silently drops IPv6 / multi-colon specs

**Location:** `LeiosClosureSourceResolver.java:105-107`  
`split(":")` rejects bracketed IPv6. Operators get fewer sources than configured.

---

### LOW-04 — Repair worker sleeps a full interval before the first sweep

**Location:** `LeiosClosureRepair.java:121-128`  
Up to 60 s before first post-concession repair dial.

---

### LOW-05 — ProtocolVersionEnactor Conway-only gate

**Location:** `ProtocolVersionEnactor` (Conway header PV only)  
Dijkstra header PV signalling skipped; latent on magic-164 if PV changes ride Dijkstra headers.

---

### LOW-06 — Production Leios wire lives under `…leios.demo` package names

**Location:** `network-protocols/.../leios/demo/*` consumed from `FullNodeMain` / consensus  
Mislabeling / publish surface: “demo” is the live prototype wire. Architectural clarity debt, not a runtime bug by itself.

---

## 3. Areas Reviewed With No New Verified Defects

| Area | Notes |
|------|--------|
| Uncommitted `fetchUnbudgeted` + UTxO-only stall | Correct for stated intent; closes Aug-27 HIGH-01/02 |
| Mux SDU / ingress caps | Bounds appear enforced |
| BlockFetch / TxSubmission2 caps | Present |
| Ed25519 require at node entry points | Already shipped (Aug-25 C1 false) |
| Blake2b/Ed25519 backend latch | Synchronized + CAS |
| ChainDb APPEND-THEN-REMOVE / settle fencing | Consistent |
| LeiosClosureSources rotating dialer / one-source-per-rung | Verified; do not change rung offsets |
| Repair uses raw `targetDial` (not shared budget) | Intentional |
| Monitor/enforce header & producer postures | Deliberate ladder |

---

## 4. Test Gaps (enabling defects)

| Gap | Enables |
|-----|---------|
| No composite test: UTxO body-only then store deposit during σ `awaitClosure` | HIGH-01 |
| No stall test: deposit during final backoff sleep → must still fold | HIGH-02 |
| No marker-write-failure → refold still retried | MEDIUM-01 |
| No stall under N>1 sources vs 45 s / adopt-stuck windows | MEDIUM-02 |
| `GovernanceTrackerTest` has no Dijkstra / EB vectors | HIGH-03/04 |
| `fetchUnbudgetedDoesNotLetTheSecondSinkStartANewBudgetedCampaign` never calls `fetchUnbudgeted` | weak unit coverage |

---

## 5. Remediation Checklist

Ordered by priority. Items marked **SEPARATE** must not land on this branch without their own design.

### P0 — Before treating this branch as production-ready for Leios

- [ ] **R-01** Share the **fold/concede decision**, not only the dial verdict. Options: (a) after UTxO obtains or concedes, publish a per-CertRB fold decision that σ must honour; (b) skip σ’s `awaitClosure` when the shared budget already decided “miss” and UTxO already applied body-only; (c) hoist obtain-once above the composite. Do **not** reset the dial budget.
- [ ] **R-02** Final `heldClosure` check at end of `stallForClosure` before returning `null` (mirror `awaitClosure`).
- [ ] **R-03** Regression: UTxO concedes → deposit mid σ obtain → **both** body-only (or both fold — pick one policy and lock it).
- [ ] **R-04** Regression: deposit during final stall sleep → fold WITH, no UNOBTAINABLE.
- [ ] **R-05** Commit the uncommitted `fetchUnbudgeted` + UTxO-only stall + 45 s + backoff + composed budget×stall test (already implemented in the working tree).

### P1 — Repair durability & stall accounting

- [ ] **R-06** Do not latch `refoldRequested` / remove fault until marker write succeeds; or re-queue marker write on later sweeps.
- [ ] **R-07** Clamp stall sleep to remaining deadline; consider counting obtain awaits + sweep time against the same wall-clock budget as the stall, or document that 45 s is stall-only.
- [ ] **R-08** Run `runOnce()` once before the first repair sleep (optional latency win).

### P2 — Governance Dijkstra/EB (SEPARATE branch)

- [ ] **R-09** **SEPARATE:** Rewrite `GovernanceTracker.applyBlock` to use `ConwayShapedBody.of` + `isParsed()`, with try/catch containment — **never** bare `isParsed()` + `ConwayBlockBody.decode`.
- [ ] **R-10** **SEPARATE:** Wrap governance in `EbFoldingBlockSink` or override 3-arg / `applyCertifiedBlock` so EB gov/DRep fold.
- [ ] **R-11** **SEPARATE:** DEF-3 same-slot fail-loud + Dijkstra/EB regression tests in `GovernanceTrackerTest`.
- [ ] **R-12** **SEPARATE:** Optional `govStateReady()` / enforce gate for permanent drops (parity with σ census).

### P3 — Validation & sink hardening

- [ ] **R-13** Thread `slot` into `DijkstraLedgerValidator.validate()` → `requireValidityInterval`.
- [ ] **R-14** Add DEF-3 fail-loud to `MultiForkUtxoSink.applyForwardDiff`.
- [ ] **R-15** Override `CompositeBlockSink.applyBlock(3-arg)` and `applyCertifiedBlock` to fan out with the same atomicity as 2-arg.

### P4 — Storage / pool integrity

- [ ] **R-16** Verify Blake2b-256(header) against stored hash on `Segment.read`.
- [ ] **R-17** Re-verify CRC-32 on every `EbTxStore.get()` decode path.
- [ ] **R-18** Cap `AdaptivePeerPool` constructor seeds at `MAX_CANDIDATES`.
- [ ] **R-19** `VolatileDb`: close channel if `rebuildIndex` throws after open.

### P5 — Edge / clarity

- [ ] **R-20** Bracketed IPv6 parse + WARNING on dropped peer specs in `LeiosClosureSourceResolver`.
- [ ] **R-21** Consider renaming or documenting `leios.demo` as the live prototype wire.
- [ ] **R-22** Audit `ProtocolVersionEnactor` for Dijkstra header PV.

---

## 6. Summary Table

| ID | Sev | Area | Finding | Branch? |
|----|-----|------|---------|---------|
| HIGH-01 | High | Leios | Budget shares dials, not fold decision — σ await can fold WITH after UTxO body-only | Yes |
| HIGH-02 | High | Leios | Stall expires without final heldClosure re-check | Yes |
| HIGH-03 | High | Consensus | Governance skips Dijkstra (fix ≠ one-line isParsed) | No |
| HIGH-04 | High | Consensus | Governance never sees certified EB txs | No |
| MED-01 | Med | Leios | Failed refold marker latches repair off | Yes |
| MED-02 | Med | Leios | 45 s stall doc vs real CertRB wall time | Yes |
| MED-03 | Med | Ledger | Dijkstra validate omits validity interval | No |
| MED-04 | Med | UTxO | MultiForkUtxoSink no DEF-3 | No |
| MED-05 | Med | Arch | Composite missing 3-arg / certified fan-out | No |
| MED-06 | Med | Storage | Segment read no hash verify | No |
| MED-07 | Med | Storage | EbTxStore get skips CRC | No |
| MED-08 | Med | Sync | PeerPool ctor bypasses 512 cap | No |
| LOW-01–06 | Low | Various | Stall overshoot, VolatileDb FD, IPv6, repair delay, PV enactor, demo naming | Mixed |

---

## 7. Conclusion

The uncommitted stall fix (`fetchUnbudgeted`, UTxO-only stall, 45 s, backoff, composed test) is the right repair for the Aug-27 production wiring bugs and should be committed. **Do not merge the branch as “Leios closure repair complete” until HIGH-01 and HIGH-02 are closed** — otherwise UTxO/σ can still diverge when a closure lands in the store after one half has already conceded.

Governance Dijkstra/EB gaps (HIGH-03/04) are real and important for magic-164 correctness, but they require a dedicated branch with `ConwayShapedBody` and EB wrapping — applying the naive gate flip would wedge the node.
