# Leios signing deficit: reconcile off the follow thread

**Status:** planned 2026-09-02, implementing in order (c) -> (b) -> (a).
**Author:** independent analysis agent; brief and verification by the session.
**Evidence base:** `lode/reports/2026-09-01-leios-signing-root-cause-self-inflicted-flood.md`

## What this can and cannot achieve — read first

**Can:** remove the measured 2.8-4.5 s per-block reconciliation from the
follow/ticker thread, so adoption of the NEXT header — the announcing RB the
vote gate needs as selected tip — is no longer serialized behind an O(pool)
pass. Name the real R1 discriminator with counters instead of hypotheses. Turn
`shadowDiv` into a trustworthy soundness alarm.

**Cannot:** fix stage two. 37/37 epoch-103 certificates contain an exact prefix
of this bean's cast order, per-position counts `[29,20,12,10,7,6]`, mean **2.27
of 6 seats**. That is the certifier's tau-close cutting the suffix of a single
node's six-seat batch whenever that batch is pivotal. Earlier arrival means the
cut lands deeper, but whenever bean's batch CROSSES tau the overshoot seats are
cut by construction. **6/6 on every certificate is unreachable from this plan.**

**Pre-registered success bar for (a):** mean counted seats per cert rises 2.27
-> >= 3.3 within two epochs of arming, and `TooLate`-class misses collapse. A
flattened-but-short histogram is stage-two residue, not failure of (a).

**(a) does not make the pass cheaper** — the O(pool) rebuild still runs, on
another thread. Only (b), if it finds a defect, reduces the pass count.

## Order: (c) -> (b) -> (a)

(c) is tiny and produces the trusted instrument that soaks the others. (b) is
diagnosis whose counters are also (a)'s measurement, and may deliver a large win
alone. (a) proceeds regardless — even a perfect R1 cannot help blocks that
confirm held txs — but should land on instrumented ground.

---

## (c) Make the shadow verifies name and classify their divergences

**Goal / measurement.** A non-zero shadow divergence must identify WHICH held txs
the full pass dropped and WHY, and a wall-clock TOCTOU (an interval or TTL
tripping between the fast-path decision and the shadow pass) must count
separately from a genuine wrong-removal. Measured by `shadowDiv=` (now soundness
only) and a new `shadowClockDiv=` on the `REVALIDATE(incremental)` line, plus
ERROR lines carrying dropped ids and structured reasons.

**Files.** `ledger-conway/.../Mempool.java`: `shadowVerifyBounded` (~3496),
`shadowVerifyNoOp` (~3559), `revalidateIncremental` drop loop (~2980-3010),
counters near `revalShadowDivergences`, trace line (~3020-3037).

**Change.** A `DropReason` enum (`STALE_TTL`, `INTERVAL_EXPIRED`,
`INTERVAL_NOT_STARTED`, `INPUT_MISSING`, `ACCOUNT_RULE`, `OTHER`);
`revalidateIncremental` optionally records `(idHex, reason)` into a
caller-supplied list, null in production so the hot path pays nothing. Both
shadows pass a recorder; on divergence they recompute the decision predicates at
the shadow's own `now` and, if the path would have been refused there AND every
dropped reason is a clock reason, count `revalShadowClockDivergences` at WARNING;
otherwise count `revalShadowDivergences` at ERROR with up to 16 `(shortId,
reason)` pairs. Add the missing wall-clock caveat to `shadowVerifyBounded` —
its R1 twin documents the race and the bounded twin does not.

**Invariants.** Shadow never mutates differently from the full pass. `shadowDiv`
monotone, and 0 means every sampled verdict agreed. Recorder null off the shadow
path.

**Tests first.** `aLyingCallerDivergenceNamesTheDroppedTx` (incomplete spent-set
=> `INPUT_MISSING` named); `aWallClockExpiryBetweenDecisionAndShadowIsBenign`
(=> `shadowClockDiv=1`, `shadowDiv=0`); `shadowStateStillEndsInTheFullPassOutcome`.
**Shape requirement:** multi-input, chained parent/child, and withdrawal-bearing
txs — NOT only `standaloneTx`. The R7 suite documented its own poverty at
lines 55-61: every case one-input/one-output, so its 40-round matrix varied
counts and never shapes, which is how a green suite coexisted with an unsound
path.

**Rollout.** No flag; inert unless a shadow is armed. No revert condition — it is
instrumentation, and a misfiring classifier now logs the evidence to show it.

**Would not:** use the classifier to auto-re-arm R7. R7 stays condemned until its
counterexample is characterised, and it measured no benefit anyway.

---

## (b) Name the real R1 discriminator before touching anything

**Goal / measurement.** Replace the contradiction — the R7 javadoc claims
"essentially every block confirms held transactions" while the live trace showed
`kept=10000 dropped=0`, i.e. `ids INTERSECT held = 0` — with per-reason decline
counters. Success: within one epoch, one reason accounts for >=90% of declines.

**Change.** An `EnumMap` of decline reasons (`DETECTOR_OFF`, `SPENT_NULL`,
`NO_BASE_OR_RELAXED`, `PPARAMS_CHANGED`, `NEGATIVE_SLOT`, `ACCOUNT_RELEVANT`,
`TTL_MIN_TRIPPED`, `EXPIRY_MIN_TRIPPED`, `START_MAX_TRIPPED`, `CONFIRMED_HELD`,
`WATCHED_SPENT`), each mapping 1:1 to an existing `return false`. Plus
`confirmedHeld=` on the trace line — that single number settles the contradiction.
Sink-side: six counters for the `spent == null` causes in
`blockSpentInputsOrNull` and `addCertifiedEbSpentInputs`. Plus a gated
`auditIndexIntegrity()` that either catches the stale-bucket hypothesis live or
excludes it.

**Decision tree, pre-registered, at most one fix, red-first:** `SPENT_NULL` +
invalid-tx dominant -> report an `is_valid=false` tx's COLLATERAL inputs as its
spend set (the ledger rule, not a guess). Closure-unresolved dominant ->
investigate CertRB closure retention. A bucket reason dominant while full passes
drop nothing -> stale bucket; the audit names the leaking funnel.
`CONFIRMED_HELD` dominant -> R1 is structurally inapplicable here; do NOT widen
it, (a) is the fix.

**Invariants.** Counters never change a verdict. Funnel exclusivity — any fix goes
through `putAccepted`/`removeAccepted`/`clearAccepted`/stamp funnels, never a
side channel. `blockSpentInputsOrNull` stays fail-closed; collateral reporting
completes the set, it does not relax the contract.

**Would not:** assume any hypothesis — including the `spent==null` lead — before
the counters run one live epoch.

---

## (a) MempoolReconcileQueue — take the reconcile off the follow thread

**Goal / measurement.** The follow thread's `applyBlock` returns in O(decode),
not O(pool). Measured by `voted/votable` and the `miss_reason` mix in the vote
ledger, per-pool `pct` in the roll-call TSV, adoption latency, and a new
`queueDepth=` gauge staying under capacity/2.

**Why it works.** The vote gate reads `chainDb.tip()`, which
`persistFollowedBlock` updates BEFORE the sinks run; `publishReadiness` feeds
only the forge gate, which `tryVoteRespin` never reads. So reconcile costs votes
only by serializing the follow thread and delaying adoption of SUBSEQUENT
headers. `MempoolPruneBlockSink` is the last sink; only the forge needs
reconciliation currency and that is already fail-closed by
`revalidatedAtMatches`.

**Change, in three parts.**

1. **Split resolve from apply.** `resolve(point, rawBlock) -> Resolved(point,
   ids, spentOrNull)`, pure, run at ENQUEUE time on the follow thread — the EB
   closure lookup must happen at the same instant it does today, or a closure
   evicted between adoption and consumption silently misses the certified drain.
   Decode cost is microseconds against a multi-second pass.
2. **Readiness base-point qualifier (#204-preserving).** Publish a point only if
   the live UTxO base still equals it; otherwise publish null. Sound because the
   UTxO sink runs strictly before the prune captures data and `currentPoint`
   advances monotonically. A no-op on the synchronous path, pinned by a test.
   Prevents a forge passing `revalidatedAtMatches` on a snapshot partially
   reconciled against a later point.
3. **The queue.** One `ArrayBlockingQueue` (default 4096) and one daemon consumer.
   Strict FIFO; `Rollback`/`Begin`/`End` are barriers, never reordered or
   coalesced across. Coalescing is REQUIRED, not an optimisation — passes are
   slower than block arrival — and reuses the delegate's existing, regression-
   covered batch machinery. `reorgInFlight` is published SYNCHRONOUSLY on the
   producer thread (it describes the chain, not the queue) with the delegate's
   own publications suppressed so the flag cannot flap. Readiness is withdrawn at
   intake. Backpressure blocks the producer, degrading to today's behaviour —
   never unbounded memory, never dropped events. `close()` drains then stops,
   5 s budget, daemon thread so a hard exit never hangs.

**Invariants.** The `pruneConfirmed` caller contract (spends cover every base
mutation, or null). Readiness truth (#204). Defect-B re-admit ordering.
`reorgInFlight` truthfulness at the forge. Single-writer producer.

**Tests first**, including `Regression_async_prune_reorg_equivalence`: drive the
identical reorg-shaped sequence through sync and async against two identically
seeded mempools and assert identical held sets, drained buffers and readiness at
quiescence — with multi-input, chained, withdrawal, CertRB-with-closure and
`is_valid=false` shapes, explicitly not the standaloneTx-only matrix that let
R7's counterexample through.

**Rollout.** `-Dcardano.bean.mempool.reconcile.async`, default false, zero delta
when off. Arm on the leios producer with (b)'s counters and (c)'s shadow live.
**Revert on any of:** a real `shadowDiv` > 0 while armed; any network-side
refusal of a bean-forged RB/EB attributable to stale held state; sustained
`queueDepth` > capacity/2; or mean counted seats/cert not risen by >= 1.0 after
two full epochs — in which case (a) is not the binding constraint and the
analysis is wrong.

**Stated uncertainties.** The qualifier's base-point source is unverified on the
`MultiForkUtxoSink` path — pin it with the sync-no-op test before arming
anywhere but the devnet producer. The stale-held-set window lengthens by queue
latency; that is the accepted, stated cost. The true turnout ceiling is
unknown and only the post-arming histogram can give it — this plan buys
measurement, not a promised number, beyond the +1.0 seats/cert bar.

**Would not:** rewrite `revalidate` lock-free inside the monitor; publish
readiness optimistically; touch the single-peer inline prune; attempt
certifier-side stage-two changes; re-arm R7.
