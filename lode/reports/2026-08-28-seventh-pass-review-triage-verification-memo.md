# Adversarial triage — `2026-08-28-full-codebase-ultra-deep-adversarial-review-seventh-pass.md`

**Triaged:** 2026-08-28 · **Tree:** `feat/leios-closure-multisource-repair` @ `fca32b08c` + the 4 uncommitted files
**Method:** every claim re-read at `file:line` in the working tree; 3 parallel verification agents for the
non-Leios findings; the two Leios HIGHs reproduced with a standalone probe compiled against the working
tree's own classes (`scratchpad/High02Probe.java`, no repo edits); the affected test classes actually run.

**Note on the report's own arithmetic:** it declares 18 findings (4 HIGH + 8 MED + 6 LOW), not 24.

---

## Verdict table

| ID | Verdict | My severity | One line | Evidence |
|----|---------|-------------|----------|----------|
| HIGH-01 | **CONFIRMED** (reproduced) | **HIGH** | σ folds WITH after UTxO conceded body-only; the uncommitted edits shrank the window ~150 s→~30 s but did not close it | probe output; `EbFoldingBlockSink.java:774-792`, `:873-890`; `FullNodeMain.java:2156` |
| HIGH-02 | **CONFIRMED** (reproduced) | **MEDIUM-HIGH**, P0 anyway (1-line fix) | `stallForClosure` returns `null` with no post-loop `heldClosure` check; **amplified 8× by the uncommitted backoff** (1 s → 8 s) | probe output; `EbFoldingBlockSink.java:822-861` |
| HIGH-03 | **CONFIRMED** | **HIGH on Dijkstra only**, none on Conway nets | `GovernanceTracker` gates on `isConway()`; naive flip really does wedge | `GovernanceTracker.java:233-242`; `BlockView.java:57-64,80-82,92-94`; `ConwayBlockBody.java:174-175`; `ConwayShapedBody.java:63-70` |
| HIGH-04 | **REAL BUT MISPRIORITISED** | **not independently actionable** — a corollary of HIGH-03 | Governance skips *all* Dijkstra blocks already, so "EB txs don't reach it" is unobservable; fixing B alone changes nothing | `NodeBootstrap.java:212-214`; `BlockSink.java:41-43,67-70` |
| MED-01 | **CONFIRMED** | **LOW-MEDIUM** | Marker write fails → fault already removed from `pending`, `refoldRequested` already CAS'd → repair permanently off | `LeiosClosureRepair.java:151-152,168`; `LeiosRefoldMarker.java:70-75` |
| MED-02 | **CONFIRMED** — and the overclaim was **introduced by the uncommitted edits** | **LOW-MEDIUM** (doc), MEDIUM (thrash) | Real CertRB hold ≈ 3×(N×10 s sweep + 10 s await) + 45 s + N×10 s overrun + σ's 30 s — the new javadoc claims alignment with a 45 s watchdog it cannot honour | `FullNodeMain.java:136-145` (new text), `:2135`, `:2154`; `LeiosClosureSources.sweep`; `LeiosEbFollower.java:326`; `MultiPeerFollower.java:478,512` |
| MED-03 | **CONFIRMED** | **MEDIUM-LOW** | `validate()` never checks the validity interval; live caller is Gate B, which is monitor-only by default | `DijkstraLedgerValidator.java:313-345`; `LedgerValidator.java:498-501,1428-1460`; `LedgerHandleTxApplier.java:76,199` |
| MED-04 | **CONFIRMED, and the report UNDER-states it** | **MEDIUM** | `MultiForkUtxoSink` *displaces* `SnapshotUtxoLsm` in the live composite, so the DEF-3 guard an earlier review installed is **dead code on the production off-heap path** | `MultiForkUtxoSink.java:185-192`; `FullNodeMain.java:1845-1863`; `SnapshotUtxoLsm.java:501-514` |
| MED-05 | **REAL BUT MISPRIORITISED** | **LOW (latent)** | No production caller passes 3-arg/certified into a composite; safe to fix, but it is a landmine not a defect | `CompositeBlockSink.java:35-67`; call sites `NodeFollower.java:1643`, `ReorgCoordinator.java:208,356`, `SettledSinkReplay.java:152` |
| MED-06 | **HARMFUL IF APPLIED** (fact true, remedy wrong) | **LOW** | The stored hash is the **header** hash, so R-16 would not verify the body it claims to protect — and it puts a blake2b on the whole from-genesis replay walk | `Segment.java:581-599`; `ChainDb.java:814-815`; `ImmutableDb.java:517-525` |
| MED-07 | **CONFIRMED** (report's "does verify" line cite is wrong) | **LOW** | `get()`→`read()`→`decode()` checks magic+slot only; CRC lives in `scan()` at `:519-534`, not `:429-447` | `EbTxStore.java:209-255,429-447,519-534` |
| MED-08 | **REAL BUT MISPRIORITISED**; remedy mildly harmful | **INFO/LOW** | Impact claim refuted — no attacker-influenced seed path exists; routing `initial` through `add()` would *silently drop* operator roots | `AdaptivePeerPool.java:52,57-59,77-87`; `FromGenesisSync.java:184`; `PeerDiscovery.java:101` |
| LOW-01 | **CONFIRMED** | **LOW** | Backoff sleep unclamped; harmless once HIGH-02's post-loop check exists | `EbFoldingBlockSink.java:847-849` |
| LOW-02 | **CONFIRMED** | **INFO** | Legacy/one-shot path; one FD in a process about to exit | `VolatileDb.java:49-65,138-165`; only users `Main.java:83`, unused `NodeFollower.java:196` |
| LOW-03 | **CONFIRMED** | **LOW** | `split(":")` drops bracketed IPv6; genuinely inconsistent with every other peer parser in the repo, which uses `lastIndexOf(':')` | `LeiosClosureSourceResolver.java:105-108`; cf. `PeerEndpoint.java:42-58`, `MultiPeerFollower.java:244`, `FullNodeMain.java:303-312` |
| LOW-04 | **FALSE POSITIVE** | — | `pending` is provably empty at `start()`, and `targetDial` is inert until `demoLeiosStoreRef` is set ~440 lines later | `FullNodeMain.java:2020` vs `:2144`, `:2164`, `:2461`; `LeiosClosureRepairTest.java:171` |
| LOW-05 | **FALSE POSITIVE as a defect** | **below LOW** | `ProtocolVersionEnactor` is monitor-only: `observe()` emits one INFO line and writes nothing. Real PV enactment is `GovernanceEnactor`, which is era-agnostic — and is broken on Dijkstra by HIGH-03, not by this | `ProtocolVersionEnactor.java:30-46,68-73,87-103`; `GovernanceEnactor.java:164-171` |
| LOW-06 | **CONFIRMED as fact — DROP** | — | 84 files, zero behaviour change, against a wire that genuinely is a prototype | 12 classes under `network/protocols/leios/demo/` |
| **NEW-01** | **CONFIRMED (report missed it)** | **LOW** (reachability unverified) | A certified EB with **zero tx references** is indistinguishable from an unobtainable closure: full stall + false `UNOBTAINABLE` + a permanently-pending repair fault | `LeiosEbFollower.java:545-547`; `EbFoldingBlockSink.java:867-870`; bean's own producer is safe (`LeiosProducerNotifier.java:171-178`) |

**Counts:** CONFIRMED 11 (+1 new) · REAL BUT MISPRIORITISED 3 · FALSE POSITIVE 2 · HARMFUL IF APPLIED 1 · DROP 1
No finding was **introduced** by the uncommitted edits, but two were **amplified** by them (HIGH-02 8×, MED-02's doc claim).

---

## Detail

### HIGH-01 — CONFIRMED, reproduced

Not theory. The probe wires the exact production shape — one shared `LeiosSharedClosureBudget`, UTxO sink
with a stall, σ sink with stall 0, both behind a `CompositeBlockSink` — and gets:

```
HIGH-01 probe: utxo{folded=0,bodyOnly=2} sigma{folded=1,bodyOnly=1} dials=6
  -> *** CONFIRMED SPLIT VERDICT: UTxO body-only, sigma folded WITH ***
```

Mechanism, exactly as the report says: after the UTxO half concedes, σ's `obtainClosure`
(`EbFoldingBlockSink.java:769-793`) still runs `CLOSURE_FETCH_ATTEMPTS` rounds of
`awaitClosure(closureWaitMillis)`. The budgeted `fetch` returns the cached miss without dialling
(`LeiosSharedClosureBudget.java:137-141`), but `awaitClosure` polls the **store** every 200 ms
(`:873-890`), and the budget cannot intercept a store read. With `closureWaitMillis = 10_000`
(`FullNodeMain.java:2135`, `:2154`) that is a **~30 s window** in which any concurrent depositor makes σ
fold what UTxO dropped. Two such depositors run on their own threads: the `leios-closure-repair` worker
(60 s tick, `FullNodeMain.java:2007-2020`) and the `leios-eb-fetch` follower (`FullNodeMain.java:2545`).

**The uncommitted edits did NOT reopen this.** Before them both sinks had a 120 s stall, so σ's fold-WITH
window was ~150 s. Confining the stall to `utxoFoldSink` shrank it to ~30 s. The edit is a strict
improvement; it is just not a closure.

**On the remedy.** R-01(a)/(b) both mean "σ honours UTxO's concession", i.e. deliberately discarding a
closure that is now available to keep the two halves consistent. That is a real policy choice and the
report is right to say "pick one and lock it". The cheapest correct implementation is **not** R-01(c)
(hoist obtain above the composite — a real architectural change, wrong for this branch): extend
`LeiosSharedClosureBudget` to memoize the *fold decision* (`Optional<List<byte[]>>`) against the `Scope`
it already owns, and have `EbFoldingBlockSink` consult it before `heldClosure`. The class already has the
right identity and the right `rollbackTo` discard. ~20 lines, one regression.

**Do not** take the report's option of resetting or re-arming the budget during the stall — its harmful-fixes
table is right about that.

### HIGH-02 — CONFIRMED, reproduced, one-line fix

```
[probe] closure deposited at t=4.5s (during the final stall sleep)
HIGH-02 probe: folded=0 bodyOnly=2 elapsed=7564ms
  -> *** CONFIRMED: conceded a HELD closure ***
```

`stallForClosure` (`EbFoldingBlockSink.java:822-861`) checks `heldClosure` at `:843`, sleeps at `:848`,
then re-tests only the **deadline** at `:822`. On expiry it logs STALL EXPIRED and returns `null`
unconditionally (`:855-861`). `awaitClosure` does re-check before returning a miss (`:876-878`); the stall
does not. The window is the final sleep — and the uncommitted backoff took that from a fixed 1 s to
**8 s** (`CLOSURE_STALL_POLL_MAX_MILLIS`, `:269-270`), so the edits made this finding 8× more likely. That
is a fair "amplified by the uncommitted change" call and the single best catch in the report.

Fix: `List<byte[]> held = heldClosure(parent); if (held != null) return held;` before the expiry log.
Free, no downside, and it also renders LOW-01 harmless.

### MED-02 — CONFIRMED; the overclaim is in text the uncommitted edit added

Constants verified: `STALL_PEER_AHEAD_RECOVERY_MILLIS = 45_000` (`MultiPeerFollower.java:478`),
`ADOPT_STUCK_WINDOW_MILLIS = 120_000` (`:512`), `TARGETED_REPLY_TIMEOUT_NANOS = 10 s`
(`LeiosEbFollower.java:326`), `sweep` is serial over N sources.

The fold runs on the dedicated **`chain-select` platform thread** (`MultiPeerFollower.java:1689-1720`);
the watchdogs tick on a *different* thread (the reconcile loop at `:1903`, firing at `:2083`). So a frozen
fold genuinely can trip `forceReconnectAll()` at 45 s. Worst-case hold with N=3 sources:
3×(30 s sweep + 10 s await) + 45 s stall + up to 30 s sweep overrun + σ's 30 s ≈ **225 s** — past both
windows. The behaviour predates the edits (and was far worse at 120 s × 2 sinks); what is new is the
javadoc at `FullNodeMain.java:136-145` asserting alignment the code cannot deliver. Cheapest honest fix:
correct that javadoc to say 45 s bounds the *stall phase only*, and clamp the sleep (LOW-01).

### MED-04 — CONFIRMED and under-stated

The quoted code is exact (`MultiForkUtxoSink.java:185-192`). The part the report missed is that
`MultiForkUtxoSink` **replaces** `SnapshotUtxoLsm` in the live composite
(`FullNodeMain.java:1862-1863`, with `:1845-1848` explaining the LSM "becomes the query view only"),
so `SnapshotUtxoLsm.java:501-514`'s DEF-3 guard — installed by an earlier review — no longer runs on the
production off-heap path. Mitigation that keeps this below HIGH: `LedgerStateTracker.java:315-329` still
throws one sink later, so the class is only silent when the tracker is null or the era is unparsed.

Fix is safe and self-healing (`ReorgCoordinator.java:208-230` / `NodeFollower.java:1643-1660` roll every
sink back to the parent and retry), and is strictly better than today because a throw at sink index 0
leaves nothing partially applied. One caveat: put the throw **after** the `diff == null` early return
(`:193-195`) so a same-slot pre-Conway pair does not newly throw where the tracker returns early.

### MED-06 — HARMFUL IF APPLIED

The fact is true — `Segment.read` (`:581-599`) verifies nothing. But the hash appended alongside is the
**header/block hash** (`ChainDb.java:814-815`), so R-16 as written ("verify Blake2b-256(header) against
the stored hash on read") would not detect the body bit-rot the impact statement describes; body integrity
is the header's `blockBodyHash`. And the cost lands on the from-genesis replay walk
(`SettledSinkReplay.java:175`, `FromGenesisCertStateReplay.java:190`, `ParallelSettledReplay.java:167`),
not just on serve. Proportionate alternative if anything is done: a per-record CRC-32 in the segment
format checked at open/scan — the shape `EbTxStore` already uses — or an offline fsck. Not a hot-path hash.

### LOW-04 — FALSE POSITIVE

Three independent reasons the "up to 60 s of first-repair latency" does not exist:
`pending` is empty at `start()` (`FullNodeMain.java:2020` precedes `setClosureRepairQueue` at `:2144`/`:2164`,
and the repo's own `LeiosClosureRepairTest.java:171` asserts the empty-queue no-op); `targetDial` returns
`false` immediately while `demoLeiosStoreRef.get() == null`, and the store is not published until
`FullNodeMain.java:2461`; and for any post-boot concession the wait is 0–60 s either way because the loop
is periodic. Sleeping first is correct. Drop it.

### LOW-05 — FALSE POSITIVE as a defect

`ProtocolVersionEnactor.observe()` (`:87-103`) emits one INFO line and writes no pparams; its own javadoc
(`:30-46`) says the header major is signalling, not authority. Enactment is `GovernanceEnactor`, which
never decodes a block (`:164-171`). The only Dijkstra loss here is a log line — and the reason PV
enactment is actually broken on a Dijkstra chain is HIGH-03 (`GovernanceEnactor` reads
`governanceTracker::govState`, `FullNodeMain.java:1804-1805`, which is frozen at its seed there).

### NEW-01 — a finding the report missed

`pullClosure` returns early for a zero-reference EB without ever calling `putTxs`
(`LeiosEbFollower.java:545-547`), so `haveTxs` never contains the point and `fetchClosure` reports
`false` forever. `heldClosure` separately conflates "resolved to empty" with "not held"
(`EbFoldingBlockSink.java:867-870`). A certified 0-ref EB therefore burns the full obtain+stall budget on
the chain-select thread, logs a **false** `LEIOS CLOSURE UNOBTAINABLE`, and leaves a permanently-pending
repair fault that can never recover. Body-only is the semantically *correct* fold for an empty closure —
only the cost and the false alarm are wrong. bean's own producer never announces one
(`LeiosProducerNotifier.java:171-178`), so reachability depends on other Leios implementations:
**unverified**. Cheap guard: treat a zero-reference EB as a complete (empty) closure at the resolver seam.

---

## Answers to the five questions

### 1. Worth doing on THIS branch, before merge

| Do | Why |
|---|---|
| **R-02** — post-loop `heldClosure` in `stallForClosure` | One line; empirically demonstrated; the edits made it 8× likelier |
| **R-04** — (−)/(+) regression: deposit during the final stall sleep | TDD policy; the exact reproduction is in the probe |
| **R-01** via a fold-decision memo on `LeiosSharedClosureBudget`, **not** a hoist | The split is reproducible and is the branch's whole reason for existing |
| **R-03** — (−)/(+) regression: UTxO concedes → deposit mid-σ-obtain → both halves agree | Locks the policy |
| Correct the `DEFAULT_CLOSURE_STALL_MILLIS` javadoc (part of MED-02) | The edits introduced an overclaim; fixing text is free |
| **LOW-01** — clamp the sleep to the remaining deadline | One line |
| Fix `fetchUnbudgetedDoesNotLetTheSecondSinkStartANewBudgetedCampaign` to actually call `fetchUnbudgeted` | Today it is a strict duplicate of `theSecondSinkIsServedTheSpentBudgetsVerdictWithoutDialling` (`LeiosSharedClosureBudgetTest.java:94-112`) and tests nothing its name promises |
| **R-05** — commit the working tree | Reviewed here: correct for its intent, strictly improves both the HIGH-01 window and the "stall performed zero dials" bug. All 28 tests in the affected classes pass |

P1, not merge-blocking: **MED-01** (don't latch `refoldRequested` or drop the fault until the marker write
succeeds — needs `LeiosRefoldMarker.request` to return a boolean).

### 2. Separate branch — the report's scoping is right, with one correction

HIGH-03 and HIGH-04 are genuinely separate work, and the report is right that the naive fix wedges.
**Correction:** they are not two findings. Governance skips *every* Dijkstra block, so HIGH-04 is
unobservable until HIGH-03 is fixed, and fixing HIGH-04 alone changes nothing. Track them as one change:
`isParsed()` + `ConwayShapedBody.of` + try/catch containment + wrap governance in `EbFoldingBlockSink`,
with the Dijkstra/EB vectors `GovernanceTrackerTest` (687 lines, zero matches for
dijkstra/leios/endorser/eb) does not have. MED-03 also belongs there. Neither touches Conway networks.

Worth noting for that branch: `CertStateTracker.java:81` and `LedgerDbBlockSink.java:48` carry the
identical Conway-only gate but are unwired; `MempoolPruneBlockSink.java:135-146` is the precedent where
this exact bug class was already found and fixed.

### 3. Drop entirely

- **LOW-04**, **LOW-05** — false positives.
- **LOW-06** — 84 files of churn for zero behaviour, against a wire that is honestly a prototype.
- **R-16 (MED-06)** as specified — verifies the wrong thing at real cost.
- **R-18 (MED-08)** — the impact claim is refuted and the remedy would silently drop operator-configured
  roots. At most cap-and-WARN; better, nothing.
- **LOW-02** — one FD in a one-shot process; only if it is free.

### 4. Is the "Harmful fixes (do not apply)" section correct?

**Yes, all four rows, and the GovernanceTracker one is precisely right** — I verified each link in its
chain: `BlockView.isNonSegregatedDijkstra()` is `isDijkstra() && bodySegments.size() == 1`
(`BlockView.java:80-82`); `ConwayBlockBody.decode` does an unguarded `segments.get(1)`
(`:174-175`, while `get(2)`/`get(3)` *are* size-guarded); `CompositeBlockSink.java:52-66` rolls back and
rethrows; `NodeFollower.java:1643-1660` rolls back and rethrows into the reconnect loop at `:879-897`,
which re-fetches the same block forever. Nothing in that table is actually the right fix.

What the table **misses**: two of the report's own remediation items are in the same class —
R-16 (wrong hash, hot path) and R-18 (drops operator roots). R-15 is safe only because the report
remembered to say "with the same atomicity as 2-arg"; a naive 3-arg override without the rollback of
`CompositeBlockSink.java:52-66` would be worse than the default. (`EbFoldingBlockSink` itself is fine as a
composite child — it overrides both 3-arg and `applyCertifiedBlock` as pass-throughs at `:657-672`.)

### 5. Test gaps that genuinely matter

| §4 row | Verdict |
|---|---|
| Composite: UTxO body-only then deposit during σ `awaitClosure` | **Real and the most substantive item in the report** — the new `Regression_closure_stall_unbudgeted_composite_budget` covers only the success path |
| Stall: deposit during the final backoff sleep | **Real — and it is not a test gap, it is HIGH-02** |
| Marker-write-failure → refold still retried | **Half wrong.** A containment test exists (`LeiosRefoldMarkerTest.java:75-82`). The *latching* behaviour of MED-01 is genuinely untested |
| `GovernanceTrackerTest` has no Dijkstra/EB vectors | **Real** — belongs to the separate branch |
| `fetchUnbudgeted…` test never calls `fetchUnbudgeted` | **Real and fair** — one-line fix |

Both HIGH regressions need the (−)/(+) pair project policy requires; the probe in
`scratchpad/High02Probe.java` is a working skeleton for both.

---

## Merge recommendation

**Not as-is — but it is close, and the gap is small.** The uncommitted work is sound and should be
committed; it fixes real Aug-27 wiring bugs and strictly shrinks the divergence window. What blocks
"Leios closure repair complete" is that the split verdict the branch exists to prevent is still
reproducible in ~30 s of σ store-polling, and that the stall can concede a closure it already holds.
Both are demonstrated above, both fixes are small (one line and ~20 lines), and both need the (−)/(+)
pair. Everything else in the report is either separate-branch work, cheap hygiene, or noise.
