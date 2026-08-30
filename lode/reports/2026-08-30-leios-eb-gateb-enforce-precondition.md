---
type: Report
title: "Leios EB Gate B enforce-flip precondition (w35-readiness action 4)"
date: 2026-08-30
---

# Leios EB Gate B enforce-flip precondition

**Status: NOT MET. Do not flip.** This is a gate definition, not a flip decision — it exists so
the next time someone proposes flipping `-Dcardano.bean.leios.eb.enforce` the answer is "check
these numbers," not a fresh argument from scratch. See
`lode/reports/2026-06-27-phase2-enforce-flip-hec6.md` for the sibling gate this mirrors (the last
time this repo staged an enforce flip behind a written, checkable precondition) and
`lode/plan/m9.2-authoritative-leios-eb-validation.md` for how Gate B itself was built.

## What Gate B is, and why it is MONITOR today

`LeiosEbValidatingGate` (wired into `EbFoldingBlockSink`) re-runs phase-1 (`DijkstraLedgerValidator`)
over a certified EB's closure before folding it. Two modes:

- **MONITOR (default, `-Dcardano.bean.leios.eb.enforce=false`)** — fold the certified closure
  regardless of the verdict; a disagreement is counted and logged
  (`LeiosClosureDivergence.Kind.DISAGREEMENT`, the `LEIOS GATE-B DISAGREEMENT` line in
  `EbFoldingBlockSink`) but never acted on. This mirrors upstream's own posture exactly —
  `applyLeiosClosure`/`Forker.hs` fold with `ValidateNone` too (see the 2026-08-29 witness-bypass
  disclosure) — so MONITOR is not bean being timid, it is bean matching the network's actual
  contract: a certificate wins.
- **ENFORCE (owner-gated)** — a phase-1-failing certified EB **parks** the CertRB
  (`LeiosCertRbParkedException`) instead of folding it. The historical blocker on this flip was a
  no-recovery wedge (a genuinely-invalid certified EB would park forever); that is now closed —
  `LeiosParkFallbackTracker` auto-falls back to the MONITOR behaviour (fold + loud banner) once the
  same CertRB has blocked the follow for a bounded wall-clock window
  (`-Dcardano.bean.leios.eb.park.fallback.millis`), so ENFORCE can no longer wedge a live node
  permanently. That specific condition from the original build-out is discharged; it is **not**
  the gate this report is about.

The gate this report is about is a different, harder question: **should bean start treating its
own Gate B verdict as authoritative over the network's certificate at all**, given the 2026-08-29
disclosure (a real, systematic class of phase-1-invalid certified EBs on magic-164 today) and the
2026-08-30 w35 compatibility assessment (upstream fixed the vote-time gap, not the apply-time
one).

## The originally proposed precondition — and why, as worded, it cannot be met

The 2026-08-30 compat assessment (`lode/reports/2026-08-30-leios-prototype-2026w35-compat-assessment.md`,
"Gate B posture") proposed:

> The enforce flip becomes attractive once (a) magic-164's voting quorum is demonstrably on w35
> (Gate B disagreements on *newly certified* EBs should fall to zero on their own — that is the
> observable), and (b) the open orphan-run RCA (bean's fold divergence, BadInputsUTxO refolds) is
> closed.

Condition (a) is unfalsifiable as worded, for a reason the assessment's own stake-distribution
data (surfaced the same day, see the witness-bypass disclosure update) already rules out:

- **Quorum is not reached today, at all — by bean's own local tally.** τ = 3/4 of
  stake-weighted committee votes is the certification threshold; the best tally bean itself
  converges to, watching votes arrive over the wire for a candidate EB, is **68.3%** — short of
  τ, not close to it. (EBs visibly do certify on-chain regardless — the disclosure's 233
  `DISAGREEMENT` events are all against real certifying blocks — so somewhere a tally does cross
  τ; bean's local view of that tally does not. That gap is consistent with, and may share a root
  cause with, bean's own `closure_path=NONE` vote-visibility problem below — not independently
  confirmed here, flagged for whoever picks up (4).)
- **Reaching τ structurally depends on a handful of specific pools.** Four pools hold **55.07%**
  of total active stake; the single largest pool alone holds **18.21%**. Whether *any* quorum
  forms — on w34, w35, or any future prototype — is dominated by whether those four pools happen
  to vote, which is a participation/liveness fact about musashi's current operator set, not a
  software-version fact.

So "is the voting quorum demonstrably on w35" conflates two independent questions: (1) *does a
quorum form at all* (participation — largely outside bean's control, and evidently not
guaranteed), and (2) *if* a quorum forms, *is it running validated (w35) vote-time checking*
(correctness — the thing we actually want to know). A precondition phrased over the compound
question inherits whichever of the two is worse, and today that is (1): as long as those four
pools do not both vote **and** cross τ, no EB ever certifies, and the compound observable "Gate B
disagreements on newly certified EBs fall to zero" is trivially, permanently true **for the wrong
reason** — zero disagreements out of zero certifications is not evidence the network validated
anything; it is the absence of the event being measured. A gate that can be satisfied by nothing
happening is not a gate. Symmetrically, if quorum *never* forms, the gate can never even be
*asked* the real question, and would block the flip forever on a fact (pool participation) that
has nothing to do with w35 adoption.

## A reformulation that is actually checkable

Split the compound claim into the two questions it conflates, and make each one an
event-conditioned metric bean already has (or can cheaply add) the raw counters for, rather than
a network-wide claim bean cannot observe directly (bean cannot see what software a remote pool
runs — it can only see the *effect*, a certified EB's contents).

1. **Participation precondition (does the metric even apply?):** a minimum sample size of
   certified EBs must have occurred in the observation window before the disagreement rate counts
   for anything. Concretely: **N ≥ 50** certified EBs Gate B actually evaluated (fold or park,
   either mode) since the observation window opened. Below N, report the precondition as
   **`INSUFFICIENT DATA`** — never as met, never as "0 disagreements" — so a quiet network cannot
   be misread as a validated one. (`LeiosClosureDivergence` already counts `DISAGREEMENT`
   distinctly per certifying RB; the total-evaluated denominator is not currently a named counter
   and should be added alongside it — same class as `frontierSkips` in `EbFoldingBlockSink` — so
   the rate has a real denominator instead of an inferred one.)
2. **Correctness precondition (given quorum forms, is it validating?):** over the most recent N
   (≥ 50) certified EBs, the `DISAGREEMENT` rate is **0**. This is the part of the original
   proposal worth keeping — it is exactly what a w35 quorum running `validateEbClosure` predicts
   (an invalid closure can no longer collect enough validating votes to certify) — it just needs
   the sample-size guard from (1) so a lucky quiet stretch cannot pass it.
3. **Orphan-run RCA (unchanged from the original proposal, status not reverified here).** The
   compat assessment's condition (b) stands: bean's own fold-divergence RCA (BadInputsUTxO
   refolds) must be closed before ENFORCE, because ENFORCE turns any bean-side false reject into a
   parked follow. This task did not re-verify that RCA's current status (it is tracked on a
   different branch/workstream) — do not treat it as closed without checking that workstream
   directly.
4. **bean's own vote-path gap (new, not in the original proposal, and load-bearing).** The
   witness-bypass disclosure's 2026-08-30 update found bean casts **76% of its own votes
   (165/216 recent) with `closure_path=NONE`** — i.e. without holding the closure at all. A
   quorum that includes bean's own non-validating stake is not "on w35" no matter what every other
   pool runs. **Add: bean's own `closure_path=NONE` vote rate must itself be at (or near) zero
   before ENFORCE is coherent** — otherwise bean would be enforcing a standard on incoming
   certificates that its own outgoing votes do not meet. This is Part C action 1 of the compat
   assessment (`LeiosProducerService`, owned by a separate workstream) — flagged here as a
   precondition, not undertaken here.

**Net formulation:**

> Flip `-Dcardano.bean.leios.eb.enforce` to `true` only when **all** of: (1) N ≥ 50 certified EBs
> observed in the current window (else `INSUFFICIENT DATA`, not a pass); (2) the `DISAGREEMENT`
> rate over that window is 0; (3) the orphan-run fold-divergence RCA is confirmed closed on
> whatever branch currently owns it; (4) bean's own `closure_path=NONE` vote rate has been driven
> to (or near) zero by vote-time closure validation landing in `LeiosProducerService`. Re-evaluate
> periodically (e.g. alongside the existing periodic Leios status line) rather than once — a
> window that passes and later regresses (a new disagreement appears) un-meets the gate again.

None of (1)–(4) are shown met today: (2) visibly fails — the disclosure's 233 `DISAGREEMENT`
events over real certifying blocks are the disagreement rate this precondition needs at zero;
(4) visibly fails — 76% `closure_path=NONE`; (3) was not re-checked by this task; and bean cannot
currently even compute (1)/(2)'s denominator (no "certified EBs Gate B evaluated" counter exists
yet — see "What this report deliberately does not do"). **The correct action right now is to keep
MONITOR** — which, per the section above, is not a compromise; it is bean matching the network's
own `ValidateNone` apply-path contract while the real gate remains unmet.

## Sibling gate — the vote-time closure check (`-Dcardano.bean.leios.vote.validate`)

Landed 2026-08-30 (commits `449fe2dc6`..`f5b7640f2`), **MONITOR by default**, `off|monitor|enforce`.
MONITOR validates *after* the vote has already been cast, from `sweepMissedWindows`, so it is
structurally incapable of delaying or suppressing a vote; it exists to measure what ENFORCE would
refuse. Its ENFORCE flip is gated here for a reason that only emerged from the participation
diagnostic, and which is easy to get backwards:

**Do NOT flip vote-validate to ENFORCE before the closure-acquisition work lands.**

Closure possession *already* gates voting (the upstream rule, mirrored at
`LeiosProducerService.tryVoteRespin`'s closure gate), so acquisition is *already* the participation
ceiling — 12–16% of votable windows fail it today (`NO_CLOSURE_TIMEOUT` + `TOO_LATE_CLOSURE` +
`LADDER_EXHAUSTED`). Measured on the live producer, when acquisition succeeds the closure lands at
announce+1 (p50) / +4 (p90) against a +7 deadline, so vote-time *validation* has 3–6 s of slack in
the common case and will convert almost no additional misses on its own.

The consequence: enforcing validation first converts today's ~16% acquisition misses into a **hard**
participation ceiling and adds a new too-late class (validation overrun) on large EBs, while buying
close to nothing — because the closure was already required. Land the acquisition improvements
(this branch's multisource closure fetch + repair, and the follow-under-load fix) **before or with**
the enforce flip, not after.

Preconditions for the vote-validate ENFORCE flip, in addition to the Gate B ones above:

1. >= 7 days of MONITOR data on darwin-2 (`vote-validate:` status block + the `closure-check=` notes
   in `vote-ledger-leios.csv`'s detail column).
2. Every `would-refuse` row cross-checked against Gate B's certify-time verdict for the same EB — a
   would-refuse that Gate B later folded as FOLD is a vote-time false positive and must be
   root-caused before any flip.
3. p99 check duration < 1000 ms (else a validated-tx cache comes first).
4. Closure-acquisition misses materially reduced from the 12–16%-of-votable baseline; otherwise the
   flip trades correctness for a participation cliff.

## What this report deliberately does not do

- It does not flip anything. `-Dcardano.bean.leios.eb.enforce` stays `false`.
- It does not re-derive the τ=3/4 tally or the stake-concentration numbers from raw chain data —
  they are taken from the 2026-08-30 compat assessment / today's vote-ledger read, as directed.
  A future check of this gate should re-measure them fresh rather than trust this snapshot.
- It does not implement metric (1)'s missing denominator counter, or the vote-path fix in (4) —
  both are separate, scoped pieces of work (the former a small addition to `EbFoldingBlockSink`;
  the latter Part C action 1 of the compat assessment, explicitly owned elsewhere).
