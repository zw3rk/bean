# Leios signing shortfall: root cause is our own tx flood

**Date:** 2026-09-01
**Branch:** `work/leios-closure-integration`
**Status:** root cause identified and removed; effect measurement in progress

## Summary

The Leios signing shortfall (~47%) and adoption shortfall (~70%) have a single
root cause: **a load generator we were running against our own producer at 600
tx/s**. It pinned the mempool at its 10,000-tx cap. At the cap every accepted
admission costs an O(pool) scratch replay, which produces forge-blind windows
that are *wider than the entire Leios vote window*.

This was not a network problem, a peer problem, a closure problem, or a
diffusion problem. We were measuring our own load test.

## The measurement chain

### 1. Vote success is determined by one variable

The ingest probe decomposes each RB into `noticed → fetched → applied →
registered → tip → clos-gate → voted`. Across 32 samples, `noticed` (the
ChainSync header decode on the follow thread) is the *sole* determinant:

| outcome | `noticed`, slots after slot-start |
|---|---|
| voted (n=25) | 1.19 – 7.27 |
| no-vote (n=7) | 18.86, 19.43, 29.86, 41.99, 105.43, 121.42, 137.42 |

The gap between 7.27 and 18.86 is **empty**. A continuous latency story would
populate 8–16; nothing does. Two mechanisms, not one distribution.

Everything downstream of `noticed` is fast: closure gate `d0–5 ms`, vote cast
`d0–3 ms`, body fetch `d64–168 ms`. The vote gate is behaving exactly as
specified — every RB noticed inside `[announce+3, announce+7]` votes, and
everything outside does not.

### 2. Every skip is one gate

```
vote-skips: tip-not-announcer=10  no-closure=0  window-missed=0  no-local-seat=0
```

`no-closure=0` is worth stating plainly: the closure work earlier in the day
(SERVED 8.7% → 98%) **held**, and closure is no longer any part of the loss.
The entire remaining loss is that bean's selected tip is not the announcing RB
during the window.

### 3. The late RBs are a backlog, not late delivery

The no-vote samples arrive in **ascending slot order** at 3–9 s intervals, each
progressively less late:

```
19:01:55  slot 2228014  noticed 137.42 slots late
19:01:59  slot 2228030  noticed 121.42
19:02:08  slot 2228046  noticed 105.43
19:02:45  slot 2228132  noticed  19.43
```

That is a queue being drained. The headers were not delivered late; bean was
not reading them.

### 4. What bean was doing instead

Over 16:44:19Z–19:10:48Z (8789 s, blocks 97728 → 98082 = **354 blocks**) there
were **378 forge-readiness withdrawals of ≥2000 ms** — more than one per block.

```
n=378  min=2022  p50=4484  p95=5772  max=10107   (ms)
```

Note the 2000 ms log threshold: p50 is the median *of the long windows*, not of
all blocks. The unbiased statistic is the rate — 378 windows for 354 blocks.

Back-to-back in the burst at 19:01–19:02: 3612 + 2030 + 3410 + 3561 + 3617 ms
inside a 17 s span, i.e. **~95% of wall-clock forge-blind**.

**The Leios vote window is 4 slots = 4000 ms.** The median long window (4484 ms)
exceeds it.

### 5. Why the mempool made it expensive

```
mempoolSize=10000                                    (9198 samples, pinned)
REVALIDATE(incremental) kept=10000 dropped=0
EVICT(at-cap-oldest) evicted=1 size→9999
mempool=10000 packed=413 body=90044B ebOverflow=9587
```

Our own supervisor already documents the cost, from a prior RCA:

> At the txcount cap EVERY ACCEPTED admission takes `admitWithEviction`: an
> O(pool) scratch replay… Benched at 10k depth: admit-at-cap **60.1 ms** vs
> admit-fits **0.15 ms (410×)**, **89 MB allocated per admission**… Proven live:
> windows were 25–60 s only while depth was pinned at 10000, and fell to 2–4 s
> the moment TTL age-outs took depth below the cap, on the SAME build and flags.

### 6. What was filling it

```
/tmp/leios-flood-loop.sh                                   ← hourly restart loop
bean-wallet flood --rate 600 --duration 3600 --n2n-connections 24 --independent
```

600 tx/s, sustained, in a loop, aimed at our own producer.

## Why this explains what nothing else did

- **Our six pools miss together** (0/6 in 15 certs, 6/6 in 17, variance ratio
  4.14×; when BEAN1 misses the others average exactly 0.00/5). One node, one
  stall — every seat on it misses simultaneously.
- **Reliability clusters by operator, not stake.** Nobody else is flooding
  themselves.
- **24 other seats sign 100%**, including ~1M-ADA pools. Their mempools are normal.
- **Adoption and signing fall together.** Same forge-blind windows: the log line
  says *"any leader slot inside it was lost."*
- **39 distinct peers knew RBs we did not.** They were not ahead; we were stalled.

## Corrections to earlier conclusions from this session

- **"Broad follow-path learning lag across 39 peers, upstream of the Leios vote
  pipeline."** The direction was right, the cause was not. There was no delivery
  lag — the follow thread was blocked behind at-cap mempool admissions. The 39
  peers were a symptom of our own stall.
- **"Bean learns of the failing RBs 13-25 slots late."** They were not learned
  late; they were *read* late, off a backlog, in slot order.

## Action taken

Stopped the flood at **2026-09-01T19:20:53Z** — loop first (PID 37235), then the
generator (PID 87715), each killed individually.

No tuning constant changed, no image redeployed, no supervisor edited, no
database touched. This ends an experiment we started; it does not alter the
node's configuration.

## Pre-registered prediction

With inflow stopped there are no further at-cap admissions, so the O(pool) cost
disappears **before** depth drains. Therefore:

1. Forge-blind windows ≥2000 ms should fall well below 1 per block within minutes.
2. `tip-not-announcer` should stop accruing at its current rate.
3. `noticed` should collapse into the voted band (<7 slots).
4. Signing should rise materially above the 42.9% measured at 19:10Z.

**Revert rule:** if (1) does not hold within 30 minutes, the flood was not the
cause and this conclusion is wrong — say so rather than reaching for the next
hypothesis.

## Open, unchanged

- Bean rejects a certified EB on phase-1 (`input not found in UTxO`),
  `DISAGREEMENT since slot 2210919` (2026-09-01T14:08:39Z). This is the known
  2026-08-29 orphan-run RCA and is **independent** of the above — bean's chain is
  current (`behind wall-clock 8s, network 0`).
- ~16% of *successful* votes are cast at +7.5 to +7.9 slots. Bean's own window
  check is `now <= announce+7` on integer slots, so these are legal locally, but
  they still have to diffuse before peers apply the same deadline. Worth
  measuring whether they are counted.

---

## FALSIFIED — prediction #1 failed (2026-09-01T19:41Z)

The revert rule fired. Reporting it rather than reaching for the next hypothesis.

**Predicted:** forge-blind windows >=2000 ms fall well below 1 per block within
minutes of stopping inflow.

**Measured, 21 minutes after the flood stopped:**

| | before | after |
|---|---|---|
| windows per block | 378/354 = **1.07** | 36/~40 = **0.90** |
| p50 duration | 4484 ms | 3215 ms |
| max duration | 10107 ms | 3892 ms |
| mempool depth | 10000 | **10000** |

Durations improved and the variance collapsed, but **the rate did not move**,
which is what was predicted. The prediction fails.

### What this falsifies

That the flood was *sustaining* the pinned mempool. Depth held at exactly 10000
through 21 minutes of **zero inflow**. Inflow was therefore never what kept it
full — the flood filled the pool originally, but stopping it does not drain it.
I fixed the wrong end.

### What survives as measurement

- Forge-blind windows are 2.8-3.9 s against a 4.0 s vote window. The arithmetic
  that explains the signing ceiling is unchanged.
- The mempool is pinned at 10000.
- Every vote-window skip is still `tip-not-announcer` (59 and accruing).

The *mechanism* (deep pool -> slow reconcile -> blown vote window) stands. The
*cause of the depth* was wrong.

### Corrected reading

The pool does not stay full because transactions keep arriving. It stays full
because the transactions in it **can never leave**: they fail phase-1 with
`input not found in UTxO`, no producer can mine them, and `maxAgeSlots=3600`
means TTL is the only exit at a one-hour horizon.

That is the open 2026-08-29 orphan-run RCA (`BadInputsUTxO`, bean's fold
diverged from a network that is right). Earlier in this report I listed the
`DISAGREEMENT since slot 2210919` as **independent** of the signing shortfall.
That was wrong: it is upstream of it. The same undrainable tx set that produces
the disagreement is what pins the mempool that blows the vote window.

### Not done, deliberately

No flag was toggled in response to this. Six producer restarts on 2026-09-01
each cost signing, and three hypotheses have now been falsified in production
(closure-ladder reorder, closure defer, and this one). The flood stays stopped —
it was synthetic load with no reason to restore — but that is not a fix.

The next step is the orphan-run RCA, not another producer flag.

---

## CONFIRMED — the mechanism, by natural experiment (2026-09-01T20:40Z)

The flood's last TTL cohort aged out at 20:27Z (`kept=0 dropped=7925`), giving
a depth-zero regime on the **same build, same flags, no restart**. That is the
controlled comparison neither hypothesis test could produce.

| regime | depth | blocks | windows >=2000 ms | per block |
|---|---|---|---|---|
| at cap | 10000 | 354 | 378 | **1.07** |
| post-drain | **0** | 49 | **0** | **0.00** |

Zero forge-blind windows across 49 consecutive blocks.

**The reconcile cost is O(pool depth), and the forge-blind window is entirely a
function of it.** Deep pool -> multi-second window -> the 4000 ms Leios vote
window is blown -> `tip-not-announcer` -> no vote, and any leader slot inside
the window is lost.

### What this does and does not vindicate

The earlier prediction **failed as written** and that falsification stands: it
said windows would collapse *within minutes* of stopping inflow. They did not,
because stopping inflow does not drain a pool — TTL did, an hour later. The
timescale was wrong.

What is now confirmed is the mechanism underneath it. Stopping the flood was the
correct action, argued from a correct mechanism, with an incorrect prediction
about how fast it would show up.

This is worth separating carefully: being right about a mechanism after being
wrong about its prediction is not the same as having been right all along.

### Forward signing

One certificate has landed since the drain: 4 of our 6 seats signed (66.7%)
against a 45.6% cumulative. **n=1 — that is not evidence.** Certificates arrive
at ~5/hour; a usable sample is hours away. Recorded so the next session can
extend it, not as a result.

### The operational rule this yields

Do not run a sustained tx flood against a Leios producer that is expected to
vote. At the mempool cap the admission path costs 60 ms and 89 MB per accepted
tx, and the resulting forge-blind window is wider than the entire vote window.
The producer will miss votes and leader slots for reasons that look like network
faults and are not.

---

## The load dilemma, and where this converges (2026-09-01T21:45Z)

Stopping the flood revealed something the flood had hidden: **we are magic-164's
only meaningful transaction source.** When the mempools drained, Leios activity
stopped network-wide — not just ours.

```
EBs forged=11 received=126     flat across 5 status lines
votes cast=288 received=3215   flat
RBs announced=901              flat
best-tally=none
```

`received=126` flat means no node anywhere was producing EBs. The chain kept
advancing; no RB carried an announcement, because there was nothing to endorse.

    no txs -> no EBs -> no RB announcements -> no votes -> no certs

### The bracketing experiment

| rate | mempool | forge-blind windows | Leios activity |
|---|---|---|---|
| 600 tx/s | pinned at 10000 | 1.07/block, p50 4484 ms | flowing, ~50% of our votes lost |
| 0 tx/s | empty | **0** across 49 blocks | **none at all** |
| 12 tx/s | pinned at 10000 in ~14 min | 30 windows, p50 3950 ms | resumed (EBs 11->16, votes 288->324) |

The 12 tx/s run was stopped at 21:38:42Z by its own pre-registered stop rule
(depth > 5000). It restored EB and vote production exactly as predicted, and
pinned the pool anyway.

**The drain estimate behind it was wrong.** It assumed ~16 tx/s of EB inclusion
(413 txs per EB, one per ~25 s block). With certificates stalled, EB inclusion
drains *nothing*, so drain was ~0 and any sustained rate walks to the cap.

### What this converges on

There is no rate that gives both. Above the (near-zero) drain rate the pool
reaches the cap and every admission costs 60 ms / 89 MB, producing forge-blind
windows wider than the 4000 ms vote window. At or below it there are no
transactions, so there are no EBs to vote on.

That is not a tuning problem. It is the O(pool) admission path, and our own
supervisor notes already named the fix before tonight:

> The real answer is an O(1) shed (evict oldest without the O(pool) replay);
> until that exists, TTL is the throttle.

**A Leios producer cannot both carry transaction load and vote reliably until
the at-cap admission path is O(1).** That is the finding, and it points at code
rather than at another flag.

### Status

- Signing 49.1% cumulative; goal of 100% not met.
- Post-drain sample n=2 at 16.7%, contaminated by the 21:18 load restore.
  Not evidence; recorded only so it is not mistaken for a clean window later.
- Generator stopped; pool draining; canary 0/0 throughout.

---

## CORRECTION — the O(1) shed already exists and is already armed

The previous section concluded that the fix is "an O(1) shed ... that points at
code rather than at another flag." **That is wrong**, and it is wrong in the
direction that wastes the next session's time.

The O(1) shed **exists**, is **I6** (`-Dcardano.bean.mempool.atCapShedOldest`),
has a regression suite
(`Regression_at_cap_shed_oldest_is_bounded_and_incremental`), and is **already
armed in production** — the running producer carries
`-Dcardano.bean.mempool.atCapShedOldest=true`, and the log shows it working:

```
EVICT(at-cap-oldest) evicted=1 size->9999      (78 occurrences)
```

So at-cap **admission** is already bounded by the closure, not the pool. The
supervisor note I quoted ("the real answer is an O(1) shed; until that exists,
TTL is the throttle") predates I6 and is stale.

### Where the O(pool) cost actually remains

Not admission — **per-block reconciliation**:

```
REVALIDATE(incremental) kept=10000 dropped=0 (full=true)
```

`dropped=0` with `full=true` is the R1 pathology verbatim: rescan the whole pool
to drop nothing. R1 measured it at p50 3.4 s / max 7.5 s and 17% of wall-clock
forge-blind — which matches tonight's 2.8-4.5 s windows far better than
admission cost does.

R1's mitigation (`-Dcardano.bean.mempool.reval.noop`) **is armed** on the
producer. Its fast path requires six conditions
(`Mempool.pruneConfirmed:3256`); any miss takes the full pass. Both call sites
(`MempoolPruneBlockSink:338,508`) do pass `blockSpentInputs`, so the likely
discriminators are `fullValidation`, `validationBase`,
`pparamsChangedSinceRebuild`, or `reconciliationIsNoOp` itself returning false.

### The blocking gap: no observability

`revalNoopVerdicts()` and `revalShadowDivergences()` exist as accessors, but
**nothing logs them**. There is no way to tell from a running node whether the
armed R1 mitigation ever engages. That makes the single most likely remaining
explanation for the forge-blind windows **untestable in production**.

Closing that gap — emitting both counters on the periodic status line — is the
concrete next step, and it is a small, test-backed change rather than a guess.

### Revised standing conclusion

The signing ceiling is set by per-block reconciliation cost, not by at-cap
admission. Whether R1 is failing to engage, or engaging and still leaving a
3 s pass, is unknown and currently unmeasurable. Do not re-derive the O(1)
shed: it is built, armed, and working.

---

## Orphan-run RCA: the recorded suspect is eliminated

The 2026-08-29 orphan-run RCA (`leios-orphan-run-poison-bench`) is recorded as
open with "reuse-set suspect". **That suspect is eliminated.**

`LeiosEbReuseSet`'s lifecycle is correct. `BODY_ONLY` — the divergent-EB route —
folds on the certificate's authority via `foldOnCertificate` and **does** call
`markFolded` (`EbFoldingBlockSink:1058,1087`). Only routes that fold *nothing*
(an unobtainable closure, a park inside its window) leave the set untouched, and
that is the correct behaviour: those transactions genuinely were not applied.

Live state confirms no divergence:

```
DISAGREEMENT: one anchor (slot 2210919), never advances — a sticky first-marker
eb-closure: folded-on-cert=54  unobtainable=0
canary: UNOBTAINABLE=0  closure-gap=0
tip: current, network 0
```

The 4,986 distinct `input not found in UTxO` lines are **Gate B monitor
verdicts**, not fold failures. Bean folds the closure anyway, on the
certificate's authority, and its chain stays current. Earlier in this report I
called the DISAGREEMENT "upstream of the signing shortfall" — that was also
wrong. It is a monitor verdict that costs nothing; the signing shortfall is the
reconciliation cost, unrelated to it.

`Leios reuse:` never fires (0 occurrences). Under a high-rate unique-dust flood,
consecutive EB closures need not overlap, so this is consistent with correct
behaviour and is **not** evidence of a defect. Recording it as an observation
only — the next session should not chase it without first checking whether
closures actually overlap under normal load.

### Net effect on the RCA

The mempool did not stay full because of a ledger bug. It stayed full because a
600 tx/s generator filled it and nothing drained it fast enough — TTL emptied it
completely at 20:27Z once inflow stopped, which a diverged ledger could not have
done. The orphan-run RCA and tonight's signing shortfall are **separate
problems**; conflating them cost part of this session.

---

## ANSWERED — the R1 fast path is armed, sound, and dead (2026-09-01T22:08Z)

`489144bba` deployed to the leios producer at 21:56:38Z (bundle
`cardano-bean-489144bba-darwin-arm64`, ledger-conway jar swapped in place, every
other jar byte-identical to 8e57ff3fe; canary 0/0). First post-restart output:

```
REVALIDATE(incremental) kept=142 dropped=0 (full=true) size->142 noopVerdicts=8 shadowDiv=0
REVALIDATE(incremental) kept=139 dropped=0 (full=true) size->139 noopVerdicts=8 shadowDiv=0
REVALIDATE(incremental) kept=319 dropped=0 (full=true) size->319 noopVerdicts=8 shadowDiv=0
REVALIDATE(incremental) kept=146 dropped=0 (full=true) size->146 noopVerdicts=8 shadowDiv=0
```

**`noopVerdicts` is frozen at 8 across all 31 post-restart full passes.** The R1
fast path fires 8 times during boot and then never again.

- It is **armed** (`-Dcardano.bean.mempool.reval.noop` on the command line).
- It is **sound** — `shadowDiv=0`, so it never disagreed with the full pass.
- It is **inapplicable** in steady state.

### Why it cannot fire here

The fast path requires `reconciliationIsNoOp`: no confirmed id is held, no
block-spent input is held, no TTL/validity bound trips. Its own regression names
the qualifying case — *"a foreign block advances the slot with NO rescan"*.

On magic-164 **we are the transaction source**, so essentially every block
confirms transactions bean holds. The no-op predicate is false by construction,
and the O(pool) full pass runs on every block.

R1 optimises precisely the case that does not occur on this network. That is not
a bug in R1 — it is a mitigation whose precondition our workload violates.

### The chain, now measured end to end

    we are the tx source
      -> every block confirms held txs
      -> reconciliationIsNoOp is false, always
      -> the O(pool) full pass runs per block
      -> at depth 10000 that pass is 2.8-4.5 s
      -> wider than the 4000 ms vote window
      -> tip-not-announcer
      -> missed votes and lost leader slots

Every link is now observed rather than inferred.

### Corroboration in the same output

With the pool small (142-319 txs) after the restart, **no `unreconciled` window
>= 2000 ms was emitted at all** — the same result as the depth-zero regime, on
the same build and flags. Cost tracks depth, exactly as the mechanism predicts.

### What would actually fix it

Not another flag. The full pass must stop being O(pool) when it has nothing to
do: `kept=10000 dropped=0` is the pathological shape, and the useful work is
proportional to the *confirmed set*, not the pool. Either

1. widen the no-op predicate so a block confirming held txs can still fast-path
   the untouched remainder (drop the confirmed set, keep the rest without
   re-resolving every input), or
2. index held txs by confirmed-id / spent-input so the pass touches only the
   affected closure — the same shape I6 already applies to admission.

I6 did this for admission and it worked. Reconciliation is the remaining
O(pool) surface.

---

## R7 FALSIFIED AND DISARMED (2026-09-01T23:49Z)

Both pre-registered stop rules fired. Acted on the soundness one first.

### 1. Unsound

Armed at 22:24Z with `reval.shadow=20`; at 23:47Z the counter read **`shadowDiv=1`**.
The full pass disagreed with a bounded verdict on a shape the 40-round
randomised matrix never generates. The shadow ends in the full pass's outcome,
so this is evidence and not damage — but the removal set was wrong at least
once. Disarmed at 23:49Z: supervisor restored from
`leios-supervisor.sh.bak-20260902-preR7`, bundle back to `489144bba`, verified
absent from the running process args.

### 2. No benefit at matched depth

| at depth 10000 | pre-R7 | R7 |
|---|---|---|
| windows/block | 1.07 | **1.06** |
| p50 | 4484 ms | **4729 ms** |
| max | 10107 ms | 5635 ms |

The earlier 30 → 8 window improvement was **starting depth** (empty pool vs
~9572), exactly the confound flagged at the time and deliberately not claimed.
At equal depth R7 does nothing, and is marginally worse on p50.

### What this means

Removing the confirmed set is **not** where the O(pool) cost lives. The removal
loop was always O(|ids|); the cost is the overlay rebuild, and bounding *which
transactions get removed* does not shrink it. The next attempt must make the
rebuild itself proportional to the change, not the pool — or accept that the
pool must stay shallow.

### The test-suite lesson

The suite passes and the path is unsound, which is worth more than the path was.
Every case is built from `standaloneTx`: one input, one output. The randomised
matrix varies **counts**, never **shapes** — no multi-input, no multi-output, no
intra-block parent/child, no repeated id. Hand-tracing the obvious shapes shows
refusal 1 covers them, so the counterexample is something less obvious and needs
shape-diverse builders the suite does not have.

`Transaction.Input` was checked and is content-equal (`Arrays.equals` /
`Arrays.hashCode`), so the `watchedInputRefs` lookups are not the bug.

Code and tests are retained, default-off, annotated **KNOWN UNSOUND — DO NOT
ARM** at both sites so a green suite cannot be mistaken for correctness.

### Session tally on this thread

Eight hypotheses falsified: closure-ladder reorder, closure defer, flood as
sustaining cause, reuse set, the prediction timescale, the load-rate middle
ground, R1 as an active mitigation, and now R7. What survives is measurement:
reconcile cost tracks pool depth, R1 cannot fire on a node that is the
network's transaction source, and the vote window is lost whenever a pass
exceeds 4000 ms.

---

## The per-seat spread — the loss is not (only) node-wide (2026-09-02T00:05Z)

Per-seat signing across all 37 epoch-103 certificates, ranked by stake weight:

```
rank  seat  weight(T)  signed%
   0     0     51.16    100.0
   1     1     34.81    100.0
   2     2     34.48    100.0
   3     3     34.45    100.0
   4     4      5.51     54.1   <-- ours (BEAN2)
   5     5      5.32     78.4   <-- ours (BEAN1)
   6     6      2.56    100.0
  ...
  36    36      1.07     18.9   <-- ours
  37    37      1.06     27.0   <-- ours
  48    48      1.05     16.2   <-- ours
  49    49      1.05     32.4   <-- ours
 115   115      1.00    100.0
 118   118      1.00    100.0
```

### Two hypotheses refuted

**Quorum truncation** — that the aggregator stops once tau=75% is reached and
drops marginal-weight seats. It would have explained both the spread and the
network mean sitting at 75.85–75.99% all night, never higher. **Refuted:** seats
115 and 118 at 1.00T sign 100% while ours at 1.05–1.07T sign 16–32%. Lower
weight, perfect record. The certificate is not weight-truncated.

**Seat-index ordering** — refuted by the same rows: seats 115/118 are near the
end of the committee and sign every time.

### What it establishes instead

Our seats underperform seats of *lower* stake that sign perfectly, so the
deficit is ours rather than structural. But the decisive number is internal:

    seat 4 (BEAN2, 5.51T)  54.1%
    seat 5 (BEAN1, 5.32T)  78.4%

**Two adjacent seats, one node, one mempool, one tip, one vote gate — 24 points
apart.** Every mechanism investigated tonight is node-wide: reconcile cost, the
4 s vote window, closure availability, tip-not-announcer. All six pools
experience those identically and would move together. They do not.

Earlier in this session the six were observed missing *together* (0/6 in 15
certs, 6/6 in 17). Over the full epoch that is no longer true. Whatever
separates seat 4 from seat 5 is **per-pool**, and nothing in tonight's chain of
investigation can explain it.

### Where to look next

Per-pool state on the vote path: the BLS operator key per pool, the per-(pool,
RB) at-most-once guard, vote egress ordering/rate-limiting per pool, and whether
a per-pool failure is counted as a skip or silently dropped. `votes cast` is a
node-wide counter and would hide a per-pool loss entirely — it needs a per-pool
breakdown before anything here can be measured.

This does not overturn the reconcile finding, which is separately measured
(378 windows/354 blocks at depth 10000 versus 0/49 at depth 0). It bounds it:
node-wide cost is real and is not the whole deficit.

---

## THE FINDING — signing rate is determined by POSITION IN OUR VOTE BATCH (2026-09-02T00:15Z)

Extracted every `🗳 vote cast` line (846 of them, 141 distinct RBs) from the
producer log:

```
distinct RBs voted : 141
batch size         : 6  in 141 of 141
cast order         : (5, 4, 49, 37, 36, 48)  in 141 of 141
```

**The node casts all six votes, every time, in a fixed order.** Nothing is
skipped locally. Now against the per-seat signing rate over epoch 103's certs:

| batch position | seat | weight (T) | signed |
|---|---|---|---|
| 1 | 5  | 5.32 | **78.4%** |
| 2 | 4  | 5.51 | 54.1% |
| 3 | 49 | 1.05 | 32.4% |
| 4 | 37 | 1.06 | 27.0% |
| 5 | 36 | 1.07 | 18.9% |
| 6 | 48 | 1.05 | **16.2%** |

**Strictly decreasing with batch position. Rank correlation −1.0, no exceptions.**

And it is position, not stake: the cast order `(5,4,49,37,36,48)` is NOT weight
order (`4,5,36,37,49,48`). Seat 4 carries the MOST stake of our six, sits
SECOND, and signs 24 points below seat 5 which carries less and goes first.

### What this means

Our votes are not missing, late, or ungenerated. They are **cast — all six, on
every RB we vote for** — and the network counts the early ones in the batch
while progressively dropping the later ones. The loss is positional, in vote
diffusion, downstream of everything this session investigated.

Every mechanism chased tonight is node-wide (reconcile cost, the 4 s vote
window, closure availability, tip-not-announcer) and applies identically to all
six pools. None of them can produce a monotone gradient across positions inside
a single batch published by a single call.

### Why this is the highest-value lead of the session

Turnout is 38% while the node already casts 100% of its votes. If the batch
survived diffusion intact, turnout would approach the rate of position 1 (78%+)
for all six seats — without any change to reconciliation, the vote window, or
the mempool.

### Where to look

All six votes leave in ONE `MsgLeiosVotes` batch via
`LeiosProducerService.tryVoteRespin` → `LeiosRelayStore.publishOwnVotes`.
Candidates for positional truncation, in order of suspicion:

1. **`LEIOS_VOTE_CARRY_MAX_BYTES = 131072`** on the relay swarm — a byte budget
   on vote carriage would cut the tail of a batch deterministically.
2. A per-message vote cap or byte budget on the RECEIVING side (`onDemoVotes`
   locks per vote; a bounded reader would take a prefix).
3. `publishOwnVotes` / `drainRemainder` — whether the whole batch is always
   appended to the notification log, or a partial append is possible.

### Measurement to run first

There is no per-pool egress counter. `votesCast` is node-wide and reads 6 per
RB, which is exactly why this was invisible: the node's own metrics say it did
everything right. Before changing anything, count votes ACCEPTED per seat at a
peer, or instrument the relay to report how many votes of each received batch it
carried.

### Mechanism — leading hypothesis, NOT established

`publishOwnVotes` appends the whole batch atomically (`new
DemoLeiosNotify.Votes(votes)`) with no cap or truncation, so our side emits all
six. The relay byte budget is also ruled out by arithmetic: a vote is ~140 bytes
(32-byte RB hash + BLS signature), so six ≈ 840 bytes against
`LEIOS_VOTE_CARRY_MAX_BYTES = 131072`. That cap cannot cut a 6-vote batch.

What remains is the receiver. Our own log gives the number:

```
vote-validate: mode=MONITOR checked=3 invalid=0 unavailable=0 avg-ms=70.48
```

**BLS verification is ~70 ms per vote.** Six verified sequentially in batch order
is ~420 ms, so our position-6 vote is admitted ~350 ms after position 1. If a
tally crosses tau during that walk, the tail of our batch arrives too late to be
counted — which, averaged over many certificates, is exactly a monotone gradient
by position, and is consistent with the network mean sitting at 75.85–75.99%
(certificates closing as soon as they clear tau) and with mean 53.9 signers of
121.

It also explains the otherwise-awkward rows: seats 115 and 118 at 1.00T sign
100% not because of stake but because their single vote is early; a node
presenting SIX votes is inherently last in its own queue for five of them.

**This is a hypothesis with one supporting datum, not a finding.** The positional
correlation is established; this explanation of it is not. Distinguishing tests:

1. Per-seat accepted-vote timing at a peer — does our position-6 vote arrive
   before or after the certifying tally closes?
2. Does a seat's rate depend on how many OTHER seats the same node presents?
   Compare against an operator running one pool versus several.
3. If verification order is the cause, splitting our six across separate
   messages (or nodes) should flatten the gradient — a cheap, reversible test
   and the natural first experiment.

If it holds, the implication is uncomfortable and worth stating: **running six
pools behind one node is itself the handicap.** Five of the six are structurally
disadvantaged versus a single-pool operator, regardless of stake or node health.

### First test of the timing mechanism — it survives, and sharpens

Across the 37 epoch-103 certificates:

```
small certs (<54 signers, n=18) : our mean 3.94 / 6
big   certs (>=54 signers, n=19): our mean 0.68 / 6
Pearson(total signers, ours in cert) = -0.838
ours-in-cert distribution: {0:8, 1:9, 2:8, 3:2, 4:3, 5:1, 6:6}
```

**The negative correlation is stake arithmetic, not evidence.** Our six carry
5.01% of total stake, so a certificate that includes us needs fewer other seats
to clear tau and one that excludes us needs more. It says nothing about why we
are excluded, and should not be quoted as if it did.

**The joint distribution is the real result, and it is bimodal.** 8 certificates
contain none of our seats, 6 contain ALL SIX, and the remaining mass sits at
1-2. Independent positional loss would produce a smooth spread; it does not.
All-or-nothing plus a 1-2 tail is what "the batch arrived well before the tally
closed" versus "it arrived near the close, and only the first one or two were
verified in time" looks like. The per-seat gradient (78/54/32/27/19/16) is the
AVERAGE of those two regimes, not a per-seat property.

This also reconciles the earlier observation in this session that the six missed
TOGETHER (0/6 in 15 certs, 6/6 in 17). That was not superseded — it is the same
bimodality, seen over a smaller sample.

**Method note.** The first version of this analysis printed per-position
inclusion of 0.00 for every small-cert position, which contradicted its own
Pearson value. The small/big split was mislabelled and the guard against an
empty bucket was reporting as data. Caught by the contradiction between two
outputs of the same script, not by inspection — worth remembering that a
plausible table and a plausible correlation disagreeing is itself the signal.

### Second test — cast lateness does NOT predict inclusion (hypothesis weakened)

If our batch were racing a closing tally, RBs we voted on LATE in the window
should land fewer of our seats. Joining cast lateness (from the vote-cast line's
own `announce slot` / `now`) against certificate membership:

```
cast lateness across 141 voted RBs: min=3  p50=4  max=7 slots after announce
  (distribution 3:53  4:38  5:23  6:14  7:13 — always inside the [+3,+7] window)

+3 slots: n=4  our seats in cert = 2.50/6
+4 slots: n=3                     2.67/6
+5 slots: n=3                     3.33/6
+7 slots: n=1                     2.00/6
```

**No monotone relationship, and the sign is wrong** — +5 lands more of our seats
than +3. The join is small (n=11: 141 RBs voted, 37 certified, only 11 overlap),
so this weakens rather than kills the timing mechanism, but it is the opposite
of what that mechanism predicts.

A fair caveat: cast lateness is measured at OUR node, and what matters is
arrival at the certifier relative to ITS tally. Our cast time is a weak proxy
for that. But it is the only timing signal available without instrumenting a
peer, and it does not support the story.

### Standing state of this thread

- **Established:** the node casts all six votes, every time, in fixed order
  (141/141). Per-seat inclusion is strictly monotone in batch position (rank
  correlation -1.0). The joint distribution is bimodal (0 of six in 8 certs, all
  six in 6 certs).
- **Ruled out:** stake weight, seat index, quorum truncation, the relay byte
  budget, our own publish path (atomic, uncapped).
- **Weakened:** BLS-verification timing racing the tally close — the one
  available test points the wrong way.
- **Open:** why a monotone gradient by batch position exists at all. Nothing
  measured so far explains it, and no node-side change should be attempted
  until something does.

The next measurement has to be at a PEER — per-seat accepted-vote counts and
arrival times for one of our batches — because every signal available on the
casting side now says the node did its job.

---

## Batch-split A/B and the placement instrumentation (2026-09-02T02:05Z)

Deployed `e49128a21` (per-seat own-vote placement + the split, both measurement-
first) and ran both arms at a FIXED 600 tx/s — the load the original gradient was
measured under — varying only the split.

| metric | split OFF (01:40Z) | split ON (02:05Z) |
|---|---|---|
| placement (all six seats) | 19/19 | 25/25 |
| depth | 9790 | 9793 |
| unreconciled p50 | 4996 ms | 5070 ms |
| votes cast | 114 | 150 |
| vote-ledger voted | 19/42 = 45.2% | 25/40 = 62.5% |
| canary | 0/0 | 0/0 |

**Nothing the split could plausibly move, moved** — matched depth, unchanged
windows, placement still 100%. The predicted null result, recorded as such.

The 45.2 → 62.5 difference is NOT attributed to the split: `voted%` measures
whether a vote is CAST, which happens strictly before publication, and the split
only changes how cast votes are published (if anything it should slightly reduce
casting by making this node the drain owner more often). Window-to-window
variation.

### The placement result — the informative half

```
own-vote-in-cert(seat:before/total)= 4:25/25  5:25/25  35:25/25  39:25/25  47:25/25  49:25/25
```

**Every own vote, on every seat, reached this bean's own tally BEFORE its own
certificate closed. Zero late arrivals, across both arms.** So the
"sequential BLS verification races the closing tally" mechanism does NOT
reproduce locally, and the per-seat gradient cannot be a local timing race.
Caveat: our own votes take the local ordered-delivery path rather than the wire,
so this is an imperfect proxy for a peer — but it is the arm that was supposed
to reproduce the mechanism, and it does not.

### Two losses, now cleanly separated

1. **First stage, node-wide and load-dependent.** At depth ~9790 the reconcile
   pass is p50 ~5000 ms against a 4000 ms vote window, and this bean votes on
   only 45–62% of votable RBs. This is the reconcile pathology, real and
   measured, and it is the LARGER of the two.
2. **Second stage, per-seat.** Of the RBs it does vote on, later batch positions
   are absent from peers' certificates (78.4/54.1/32.4/27.0/18.9/16.2). Not
   local — placement proves the local tally never drops one.

Conflating these two cost much of this session.

### Still open

Whether the split flattens the CERTIFICATE gradient is a peer-side outcome and
needs hours of certificates through the roll-call, not a 20-minute local window.
The split is left ARMED for that measurement; it is safe (canary clean, casting
normal) and reverts with `leios-supervisor.sh.bak-20260902-presplit`.

### Split DISARMED on a suspected regression (2026-09-02T02:13Z)

The first roll-call spanning a substantial post-split window (split armed
01:42Z, roll-call 02:10Z):

```
epoch 104: 351 blocks, 62 certified, mean 39.2 signers
turnout 3%   BEAN0 1.6  BEAN1 8.1  BEAN2 4.8  BEAN3 1.6  BEAN4 1.6  BEAN5 1.6
vote-ledger 28/47 = 59.6%   unknown-rb 16 (was 5)
```

Turnout fell 11% -> 3% while certificates rose 11 -> 62, and every pool
collapsed. Locally we were voting normally (28/47, placement 25/25 — the node's
own tally never dropped a vote), yet almost nothing reached a certificate. That
is the signature the split would produce if six separate `MsgLeiosVotes`
messages diffuse WORSE than one batch.

**This inverts the prediction.** It was written into the code, the test and the
commit that the split should change nothing. It may instead be actively harmful.

Disarmed rather than left running: a suspected-harmful change does not get to
keep collecting data. Reverted from
`leios-supervisor.sh.bak-20260902-presplit`; instrumentation bundle retained.

**Not yet a conclusion, and it must not be quoted as one.** Confounds:
epoch 104 opened at 9–11% turnout BEFORE the split was armed; mean signers is
39.2 here versus 53.9 in epoch 103, so the network itself is in a different
regime; and the counters reset across two restarts inside this window. The
honest statement is that turnout regressed during the split window and the split
is a plausible cause, so it was withdrawn pending a clean post-disarm
measurement.

The next roll-call, entirely post-disarm, is the comparison: if turnout recovers
toward 9–11% the split is implicated; if it stays at 3% the regression is the
epoch-104 regime and the split is exonerated.

---

## DECISIVE: every certificate contains an exact PREFIX of our cast order (2026-09-02T02:40Z)

Verified per-certificate over all 37 epoch-103 certificates, against the cast
order `(5, 4, 49, 37, 36, 48)` observed in 141/141 batches:

```
certs: 37
EXACT PREFIX of cast order : 37/37
violations                 : 0
per-position counts        : [29, 20, 12, 10, 7, 6]
predicted by prefix model  : [29, 20, 12, 10, 7, 6]
```

**Zero violations.** Every certificate that contains any of our seats contains an
unbroken run from the FRONT of the publication order — never a gap, never an
out-of-order subset, across 37 independent certificates.

### What this eliminates

Every *independent* per-seat mechanism. Per-pool BLS keys, seat resolution,
σ-drift recovery, dedup, stake weight — none can produce a strict prefix 37
times out of 37. What remains is an **order-preserving suffix truncation**
between this bean's publication and certificate assembly.

It also retires the earlier framing of the gradient
(78.4/54.1/32.4/27.0/18.9/16.2) as six per-seat rates. It is one truncation
process, and those six numbers are its survival curve.

### Note on magnitude

The per-position counts are contaminated by stage one: certificates for RBs this
bean never voted on contribute 0/6 to every seat, so position 1's 78.4% is
approximately "fraction of certified RBs bean cast on at all", not a diffusion
loss rate. The pure positional loss GIVEN a cast is the normalized curve
(~100/69/41/34/24/21). The prefix STRUCTURE is unaffected by this.

### Relay tier is argued against, not for

The bean relay tier's loss modes — drop-oldest ring eviction, lag fast-forward —
cut PREFIXES, i.e. the wrong end. A suffix cut points at a chunked reply
boundary or the certifier's tau-close, not at relay buffering.

### What produces the suffix cut — the tau-close at the certifier

Buffer limits rule out the relay tier, in the right direction:

- `MAX_VOTES_PER_INGEST_BATCH = 512` — a 6-vote batch is never truncated by it.
- `MAX_VOTES_PER_REPLY = 64` — `sliceFrom` advances the cursor; a split reply
  continues on the next one.
- ring capacity = `LEIOS_VOTE_CARRY_MAX_BYTES / VOTE_HEAP_BYTES` = 131072/160 =
  **819 votes**, evicted **drop-oldest** — a FRONT cut. Were that the mechanism,
  position 1 would suffer most. It suffers least.

What fits without positing any bug: our six votes arrive at a certifier
**contiguously and in publication order**, and its certificate **freezes when the
tally crosses tau**. Everything after the crossing is absent, which is
necessarily a SUFFIX of our six — a prefix in the bitfield, every time, 37/37.

Bean's own certifier does exactly this (`finalizeIfQuorum` caches the
certificate and later votes cannot enter it), and the network mean sitting at
75.85–75.99% against tau=75 all night is consistent with certificates closing as
soon as they clear the threshold.

**This resurrects the timing race, which was never actually refuted.** The
placement instrumentation reads 25/25 locally because this bean's own votes
reach its own tally with ZERO wire latency and no relay hop — exactly what you
would see even if the identical race truncates the tail at every peer. The
earlier claim "stage two is not a local timing race" over-read that data.

### The implication, now supported

**Presenting six votes from one node is intrinsically disadvantaged.** Each
additional vote sits further back in one queue racing a tau-crossing, so seats
2-6 are structurally penalised regardless of stake, keys, or node health. This
was floated earlier in the session and could not be supported; 37/37 supports it.

Testable consequences, in order of cost:
1. A single-pool operator should show no gradient. Compare a peer known to run
   one seat against our six — the roll-call data already contains this.
2. Publishing our six EARLIER cannot help (we already cast at +3, the window
   floor), but publishing to MORE distinct certifiers might, by increasing the
   chance some certifier sees us before its tau crossing.
3. Splitting the six across separate NODES would remove the queue entirely —
   not possible here, we have one node.

Note this makes the batch-split experiment's null result expected rather than
surprising: splitting one node's six votes into six messages does not change
their arrival order or their position in the certifier's queue.

---

## STAGE ONE DOES NOT EXIST (2026-09-02T04:10Z) — from the per-RB vote ledger

`~/bean/leios/vote-ledger-leios.csv` has 383,337 per-RB rows and was never read
during this session. Its columns are exactly what the whole night needed:
`ts_iso, announce_slot, rb_hash, eb_hash, seen_slot, in_window, closure_path,
closure_at_slot, votable, voted, seats_signed, miss_reason, detail`.

Last 20,000 rows, 16,111 distinct RBs:

```
votable/voted : (true,true) 4533   (true,false) 294   (false,false) 11284
                => 93.9% of votable RBs are voted on
miss_reason   : CATCHUP_EXPIRED 10934  (voted) 4533  CHAIN_MOVED_PAST 349
                TOO_LATE_CLOSURE 177  NO_CLOSURE_TIMEOUT 74  LADDER_EXHAUSTED 22
seats_signed  : by epoch — 92-93:{2}  94-97:{3}  98-104:{6}
lag for VOTED : min=-1  p50=2  p90=5  max=7
the 294 misses: TOO_LATE_CLOSURE 177, NO_CLOSURE_TIMEOUT 74,
                LADDER_EXHAUSTED 22, OTHER 21 — ALL closure, none reconcile
```

### Three corrections, all against claims made earlier in this report

1. **We vote on 93.9% of votable RBs, not 45-62%.** The status line's cumulative
   `voted/votable` counts `CATCHUP_EXPIRED` rows — historical backlog with
   `in_window=false` and lags up to 425,487 slots — as failures. They are not
   live misses. Every "we only vote on half of votable RBs" statement in this
   report is an artifact of that counter.
2. **`seats_signed` is exactly the per-epoch seat count, every time.** Never a
   partial. When this bean votes, it signs 100% of the seats it holds. This
   confirms the placement instrument (58/58) from a completely independent
   record.
3. **Lag for voted RBs is p50=2, max=7 — never outside the window.** The
   reconcile pass is NOT pushing announcing RBs past `announce+7`.

### What this does to the plan

**Plan item (a) — moving the mempool prune off the follow thread — should NOT
proceed for vote yield.** Its entire justification was that reconcile serializes
the follow thread and delays adoption past the vote window. The ledger says
adoption is not late: max lag 7, exactly the window bound. The most (a) could
recover is the 6% of votable RBs we miss, and every one of those is a CLOSURE
failure (`TOO_LATE_CLOSURE`, `NO_CLOSURE_TIMEOUT`, `LADDER_EXHAUSTED`), which
moving the prune does not touch.

Items (b) and (c) were built against the same framing but survive it: they are
instrumentation, they cost nothing when unarmed, and (b)'s decline counters are
now the cheapest way to test whether R1 matters at all — which, given stage one
is not the constraint, is a much lower-stakes question than it looked.

### The deficit is stage two, essentially in full

~19,000 seat-votes cast locally across 4,533 RBs, against 4% on-chain turnout.
Local voting is near-complete and per-seat-complete. Everything lost is lost
after publication, which is exactly where the 37/37 prefix result already
pointed and where no instrument we own can follow.

### Method note

The single most expensive mistake of this session was reading aggregate status
counters for twelve hours while a per-RB CSV with the answer sat unread on the
same host. Two of the three corrections above are things the status line
actively misled on. Prefer the per-event record; if one does not exist, that is
the instrument to build first.

### (b) answered live: CONFIRMED_HELD dominates, no fix to make (2026-09-02T04:10Z)

First 15 minutes of the instrumented bundle (`5578f1a01`):

```
r1Decline     = CONFIRMED_HELD:8, TTL_MIN_TRIPPED:1
confirmedHeld = 0, 60, 3, 20, 10   (routinely non-zero)
noopVerdicts  = 17    shadowDiv = 0    shadowClockDiv = 0
```

**`SPENT_NULL` never fired.** The leading suspect from the analysis — that a null
spent-set was freezing the detector — is refuted. `CONFIRMED_HELD` dominates,
which is exactly what the original R7 javadoc asserted.

**The analysis's contradiction argument was itself wrong.** It read
`kept=10000 dropped=0` as implying `ids ∩ held = ∅`. But `kept`/`dropped`
describe the REVALIDATION pass — survivors kept versus survivors dropped — and
the removal loop runs BEFORE it. `dropped=0` means no survivor was dropped; it
says nothing about how many confirmed ids were removed. `confirmedHeld` was
added precisely to settle this and settles it against the analysis: blocks do
confirm held transactions, frequently, up to 60 at a time.

`noopVerdicts=17` also shows R1 firing rather than frozen at 8 — that freeze was
a property of the earlier bundle's conditions, not a standing defect.

**Both decision-tree branches now close.** `CONFIRMED_HELD` dominant means, per
the plan, "R1 is structurally inapplicable here; do not widen it — (a) is the
fix" — and (a) was refuted by the vote ledger an hour earlier. Item (b) is
complete with no fix to make, which is the correct outcome for a diagnostic.

Worth recording as a pattern: two independent analyses (mine, then the agent's)
each built a confident causal story on a counter whose meaning they had not
checked. The cheap counter that names the branch settled both in fifteen
minutes.

## 2026-09-02 — the offer seed starved every direct-peer vote link

Two measurements landed today that together identify a real defect and rule out the
explanations we had been carrying.

### Stake is not the constraint (falsified)

The committee seat map is ordered by stake. Epoch 105, 81 certified blocks:

| seat | pool | stake | signing rate |
|-----:|------|------:|-------------:|
| 0 | PIR0 | 51.2T | 98.8% |
| 1 | IOG1 | 34.9T | 98.8% |
| 2 | IOG2 | 34.5T | 98.8% |
| 3 | IOG3 | 34.5T | 98.8% |
| **4** | **BEAN2** | **5.50T** | **24.7%** |
| **5** | **BEAN1** | **5.29T** | **33.3%** |
| 6 | PIR2 | 2.56T | 98.8% |
| 7 | PIR10 | 2.56T | 96.3% |
| 8 | PIR3 | 2.56T | 97.5% |
| 9 | PIR4 | 2.56T | 95.1% |

Seats 0-3 hold 155T of ~277T = 56%, so every certificate needs them plus ~19% from the
tail — and our two seats are the LARGEST tail contributors in the committee, at more than
double seat 6's stake. Pools with less than half our stake sign at 95-99% while we sign at
25-33%. The deepest seat still at >=90% is seat 92. Stake cannot explain this.

There IS a real stake gradient (decile means fall 97.8% -> 16.8%, and 50 of 92 non-bean
seats are below 40%), so "other pools get 100%" was never the whole story. But every bean
seat underperforms its OWN decile, and the top-decile pair miss by ~70 points.

Also falsified, by direct measurement rather than argument:
- **premature casting**: we cast at `announce+3` — the earliest legal slot — in 324 of 400
  samples, tail to +7. `withinVoteWindow` matches upstream `LeiosVoting.hs`
  (`aw + lHdrWaitSlots + lVoteWindowSlots`).
- **internal spread**: all six seats carry an identical cast millisecond.
- **swarm loss or delay**: `drop=0`, `lagged=0` on all six relays; `in` is 5-9x
  duplicate-inflated by sibling re-offers, real unique carriage is the `admitted` figure.

### The defect: `votes-served=0`

The producer's new egress counter read `subs-open=0 opened=8 votes-served=0`. The producer
had never served a single vote to any peer that dialled it, on a path one hop SHORTER than
producer -> relay -> peer.

`notificationSource()` seeds a fresh subscription with a `BlockOffer`, plus a
`BlockTxsOffer`, for EVERY retained EB — up to `2 x MAX_RETAINED_EBS` = 16 384
notifications. `DemoLeiosNotifyServer` sends ONE notification per `RequestNext`, so each
seeded offer costs the subscriber a wire round trip BEFORE it reaches the live log where
votes are published. A vote is only useful inside its 4-slot window, so a peer that
connected could never vote on anything current — it disconnected long before draining the
seed, which is why `subs-open` sat at 0.

`votesOnlyLayer()` drains that seed LOCALLY at zero wire cost. That is exactly why the
swarm backhaul carried votes and the direct-peer path did not, and it is why the bug hid:
the path that worked was the one that bypassed the seed.

### Fix and result (`ef4234b86`)

Seed only the newest `SEED_OFFER_EBS` = 32. Everything retained stays fetchable via
`block()`/`txs()`; past `3.L_hdr + L_vote + L_diff` an EB can no longer be certified, so an
older offer cannot lead to participation and only costs a round trip.

Log ORDER is deliberately untouched. Serving votes AHEAD of the seed also fixes the latency
and was implemented first, but it breaks the one-order-for-every-subscriber invariant pinned
by `Regression_leios_vote_observer_off_the_store_monitor` — three existing tests went red.
Those tests are right: in steady state the seed is empty and votes already flow at once, so
the cost was only ever paid on (re)connect. Bounding the seed keeps the invariant.

Measured within minutes of deploy:

```
before:  subs-open=0   opened=8    votes-served=0
after:   subs-open=11  opened=23   votes-served=3120   (2395 -> 2727 -> 3120, climbing)
```

Subscribers now hold their links open instead of dropping. Canary 0/0.

`serveFull` deliberately stays FALSE so the bounded seed is the only variable: the swarm
keeps its fast votes-only backhaul, and the direct path is what changed. Note that turning
`serveFull=true` earlier the same morning had put the swarm BEHIND this same seed; that was
rolled back on discovery.

**Not yet shown:** whether this moves the roll-call. Turnout is a certificate-side outcome
and needs epochs to register. The claim proven here is narrow and mechanical — the direct
vote path went from carrying nothing to carrying thousands.

### CORRECTION (same day, 08:15Z) — the 0 -> 3120 result was a sampling artifact

The section above claims the producer "had never served a vote" and that bounding the seed
took `votes-served` from 0 to 3120. **Both numbers are wrong and the claim is withdrawn.**

The wait-loop used to time the measurement tested whether the string `vote-egress:` appeared
anywhere in a 40 MB log tail. That was already true from the PREVIOUS process, so the loop
returned at once and the reads straddled two different node processes.

Per-process progression, from timestamped egress lines:

```
07:36:32 start (serveFull=TRUE):   07:38 -> 0     07:42 -> 527    07:47 -> 3199
07:48:25 start (serveFull=false):  07:53 -> 259   07:57 -> 1954
08:01:52 start (bounded seed):     08:04 -> 0     08:09 -> 1178
```

The `0` was a sample 2.5 minutes into a cold process; the same UNFIXED build reached 3199 on
its own. The `3120` credited to the bounded seed came from the preceding process. There was
no dead direct-peer path and therefore no outage for the seed bound to have fixed.

What survives: the offer seed genuinely did cost one wire round trip per retained EB, up to
16 384 of them, which is real waste on every (re)connect. `SEED_OFFER_EBS = 32` is a sound
efficiency change with passing tests, and at equal process age (~7 min) the bounded build
served 1178 votes against 527 for the unbounded one. That is suggestive, n=1, and NOT a
demonstrated fix.

Method note: never compare a counter across a restart, and never gate a measurement on a
string that the previous process also emits.

### What the roll call actually shows (epoch 105, 108 certified blocks)

**Our batch reaches certifiers truncated to a strict prefix of cast order — 49/49, zero
exceptions.** When k of our seats appear it is always the same k:

```
k=1 BEAN1 | k=2 +BEAN2 | k=3 +BEAN3 | k=4 +BEAN4 | k=5 +BEAN5 | k=6 +BEAN0
```

Certificates close barely over threshold (e.g. `42 sig, 75.8%` against tau=75.0), so
inclusion is a pure arrival race and the tau crossing lands INSIDE our batch — before it
entirely in 60 of 109 blocks.

Inclusion is bursty, not per-block random: 29 runs against ~54 expected under independence,
runs of presence up to 14 blocks and absence up to 18. Depth persists across a session.

Sub-slot cast timing (n=300), measured from the window opening at announce+3:

```
p0 4ms | p10 45ms | p25 58ms | p50 149ms | p75 238ms | p90 2062ms | p100 4752ms
```

Cast is fast for three quarters of blocks and has a heavy tail: 60 of 300 later than 500 ms,
about 30 later than 2 s. Nothing casts before the window opens.

**Presence is climbing steeply within the epoch**, so the 25% headline is an average over a
changed regime, not the current rate:

| certified blocks | presence | mean seats/cert | first block time |
|---|---|---|---|
| 99722-99806 | 26% | 1.15 | |
| 99807-99892 | 22% | 0.63 | ends 07:11:40Z |
| 99897-99968 | 56% | 1.52 | 07:13:15Z |
| 99969-100033 | **78%** | **2.70** | 07:43:01Z |

Attribution is NOT clean: that window spans serveFull=true (to 07:48), serveFull=false
(after), and three restarts. The correct next step is a QUIET window with no restarts to
establish the steady-state rate.
