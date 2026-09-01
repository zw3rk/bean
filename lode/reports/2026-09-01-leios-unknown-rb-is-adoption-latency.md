# The Leios "34% follow gap" is adoption latency, not a follow gap

**Date:** 2026-09-01 · **Network:** magic-164 "musashi" (1-second slots, 6-hour epochs)
**Node:** `aarch64-darwin-2.lan`, deployed tip `c28c679fc`, branch `work/leios-closure-integration`

## Summary

Bean was believed to be missing roughly a third of announced ranking blocks, and therefore unable
to vote on them. **That is false.** Two investigations run independently — one reading only source,
one reading only measurement, neither aware of the other's findings — both put the genuine
awareness gap at **1-2%**, consistent with the fork rate.

What the `unknown-rb` counter actually records is a **race**: a peer's vote for an RB arrives
before bean has finished ingesting that RB. The counter is real; the interpretation was not.

Underneath the mislabelling sits a defect that does matter, and is getting worse: **bean's vote
latency has drifted from 4 to 6 slots against a hard 7-slot deadline.** One slot of margin remains.

## How the premise was falsified

| | source-only reading | measurement-only reading |
|---|---|---|
| RBs genuinely never seen | 37 of 839 = **1.7%** | 25 of 2085 = **1.2%** |
| distribution of misses | uniform, ≈ fork rate | overdispersion **0.78** (tighter than a coin flip) |
| bean vs. canonical announced | — | r = **+0.9957**, mean ratio 1.027, hour by hour |

The measurement side additionally killed the connectivity explanation on arithmetic alone.
Producing 27.8% blindness requires **279 minutes** of blackout in the window. Observed: rotation
blackouts totalling 229 s (four rotations at +7/57/114/52 s) plus PARTITION windows of 890 s =
**1.9%**; 4.4% even if every one of the 40 zero-vote minutes is counted, and those produced zero
unknown RBs. **Short by 6-15×.** Correlation of misses against rotation, the half-quiet watchdog,
STALL, PARTITION, reorg and epoch boundary gives near/far ratios between 0.85 and 1.29 — nothing.
Cross-correlation with known-RB discovery spikes at lag 0 (+0.58) and is |r| < 0.08 at every other
lag: misses track *activity*, not outages.

The measurement side could not identify *what* the ~828 unknown ids were. The source side answers
exactly that: **802 of 839 (95.6%) share an `rb_hash` with a real row in the same run**, and bean
went on to vote on 354 of them. It saw those RBs. It just saw them late.

## Mechanism

Bean learns "RB X announced EB Y" only when it **applies** the block:

- `LeiosAnnouncementBlockSink.java:134-149` → `LeiosProducerService.onRbAnnouncement:2135-2151`
- `byRbHash` is the structure `unknown-rb` is counted against; a vote for a missing key is counted
  and **discarded with no buffer** (`LeiosProducerService.java:2441-2447`)

But the announcement is already present in the ChainSync header (field 11), several slots earlier,
where `MultiPeerFollower.java:4164` decodes the header — and throws the announcement away.

The grace buffer that exists to absorb this race is too short:

```java
// LeiosVoteLedger.java:129
static final long UNKNOWN_RB_GRACE_SLOTS = 3;
```

Its own comment states the design assumption plainly: *"votes propagate over a different wire than
headers, so a peer vote arriving 1-2 slots before our announcement observation is NORMAL, not a
follow gap."* Sized for 1-2 slots; the real lag is 4-6. `onAnnouncement` never retro-cancels a row
already written, so every expiry is permanent.

## The deadline, and why the margin is thin

From `LeiosParams(lHdr=1, lVote=4, lDiff=40, …)` (`FullNodeMain.java:5333`):

- `votingOpensAt(announce)` = `announce + 3·lHdr` = **announce + 3** (`LeiosParams.java:76-78`)
- `voteDeadlineSlot(announce)` = `votingOpensAt + lVote` = **announce + 7** (`LeiosParams.java:92-94`)

The vote window is `[announce+3, announce+7]`. Bean's observed vote latency has moved **4 → 6
slots**. At 7 it loses every vote at once — not gradually. `catchup` exclusions rise in step,
17% → 35%, on a node reporting `network 0` whose tip sits 13-26 s behind wall clock.

Note also that `UNKNOWN_RB_GRACE_SLOTS = 3` coincides exactly with `votingOpensAt`, so the grace
expires at the moment voting opens.

## The headline metric is flattering itself

`CATCHUP_EXPIRED` is exactly `{seen_slot − announce_slot ≥ 8}`. Measured: n≈500, min 8, max 83,
spread uniformly across all 18 hours — on a node that has been following live for 17 hours with
`pending=0`. **No replay is occurring.** These are live vote windows lost to bean's own latency,
and the label removes them from the denominator.

```
reported: voted 1576/1629          = 96.7%
honest:   voted 1576/(1629 + 500)  = 74.0%
```

A ~23-point overstatement, and rising. The dashboard currently cannot see this getting worse.

## Fix

1. **Metric honesty — zero risk, do first.** Stop excluding `catchup` from the denominator, or
   report both figures. Without this, no other change can be evaluated.
2. **Register the announcement from the ChainSync header** at `MultiPeerFollower.java:4164`, where
   it is already decoded, instead of waiting for block application. Collapses the latency and the
   race disappears with it. *Medium risk — hot path.*
3. **Alternative: a hard-bounded early-vote buffer.** Low risk, but buffers unverified votes.

## Open, and deliberately not patched over

- **`certs ready=0` is only partly explained.** Bean discards 35.5% of incoming votes, but even at
  full capture the best tally projects to ~42% — still short of τ=75%. A second, larger shortfall
  exists that neither investigation isolated. *Inferred, not established.*
- **The 0.20 → 0.42 drift in unknown fraction is unexplained.** A 2.17 h run at 05:38 showed
  frac 0.026 against 0.194 at identical age in the long run, which breaks a pure run-age
  explanation. `node.log` spans only 25 h, so there is no older history to test against.
- **Where inside the 4-6 slots the latency actually sits** was not determined.
  `MultiPeerFollower.tipDelivery:4199` may already hold it without a restart.

**The measurement that would settle the remaining ambiguity:** emit
`rb=<hash12> voter=<pool> t=<ts>` on the unknown branch, sampled 1-in-20. Neither investigation
could go further without it, because the counters print per minute and no log line carries the hash.

## Provenance note

Two earlier readings of this same data were wrong, and both were confidently held:

- The certificate bitfield was decoded MSB-first over the raw field, which reads the constant CBOR
  byte-string header (`0x4f`) as seats 0-7 and makes seats 4, 5, 7 appear to sign *nothing* in
  every certificate ever issued. That produced a convincing but entirely false "BEAN1/BEAN2 never
  sign" finding. Correct decode: strip the leading header byte, then MSB-first.
- The "35% follow gap" was reported independently by an adoption-focused analysis and by this
  session's own reading of the vote ledger. Both were reading the same mislabelled counter.

`scripts/leios-vote-table.py` now aborts if any certificate decodes below τ or if a padding bit is
set past the committee size — either condition proves the decode wrong. Both earlier errors would
have been caught by those two assertions.

---

## Validation: armed on the live producer 2026-09-01T03:55:57Z

`-Dcardano.bean.leios.announce.fromHeader=true` on `cardano-bean-c1a21504ab6a-darwin-arm64`
(c28c679fc + 85f0a036d only; hand-swapped `node-app` jar, because the verified dist path is
fail-closed here — `BEAN_SPLIT_TOOL_*` unbound — so the running bundle carries **no
distribution-closure evidence** and must be re-cut before it counts as a release artifact).

**Announce→vote delay** (the pre-registered criterion — window is `[announce+3, announce+7]`):

| | +3 | +4 | +5 | +6 | +7 |
|---|---|---|---|---|---|
| baseline (n=7613) | 1.1% | 19.7% | 43.2% | 25.0% | 11.0% |
| armed (n=330, 55 RBs) | **81.8%** | 7.3% | 1.8% | 5.5% | **3.6%** |

The distribution collapsed to the protocol floor. Median +5 → +3; the at-risk +7 bucket fell by
two thirds. This is the mechanism, and it is not in doubt.

**Vote ledger, normalised per votable RB** (load comparable: 95.2 vs 101.6 votable RBs/hour):

| | pre-arm | post-arm | change |
|---|---|---|---|
| unknown-rb / votable | 52.9% | 7.4% | **−45.5 pts** |
| catchup / votable | 30.8% | 7.4% | **−23.4 pts** |
| too-late-closure / votable | 2.8% | 1.1% | −1.7 pts |
| honest voted % (catchup in the denominator) | 73.8% | **91.2%** | +17.4 pts |

`unknown-rb` collapsing from 52.9% to 7.4% is the direct confirmation: it was never a follow gap,
it was our own ingestion lag, and removing the lag removed the counter.

**Network-confirmed signing** — epoch 100 certificates split at the arming restart, same seat
table, same committee:

| pool | pre (n=24) | post (n=12) | Δ |
|---|---|---|---|
| BEAN1 | 83.3% | 91.7% | +8.3 |
| BEAN2 | 66.7% | 91.7% | +25.0 |
| BEAN3 | 41.7% | 83.3% | +41.7 |
| BEAN4 | 37.5% | 50.0% | +12.5 |
| BEAN5 | 29.2% | 41.7% | +12.5 |
| BEAN0 | 16.7% | 33.3% | +16.7 |
| **overall** | **45.8%** | **65.3%** | **+19.5** |

**This last table is not yet significant and should not be quoted as settled.** Our six seats miss
together (variance ratio 3.71×), so the unit of observation is the certificate, not the
seat-observation: 2.75 → 3.92 of our seats per cert, n=24 vs 12, **z=1.65, p≈0.10**. The direction
is consistent across all six pools and the mechanism is independently confirmed above, but the
downstream effect needs more certificates before it is more than suggestive.

## The next ceiling, once this is banked

Certificates close at τ: mean stake signed is 75.85-75.87% against τ=75, with ~48-49 of 116 seats
included. The aggregator stops as soon as quorum is met, so seats compete for a bounded number of
places and 100% is not obviously reachable for a 1M-ADA pool. Post-arm, our two ~5.5M pools sit at
91.7% while the four ~1.05M pools sit at 33-50% — consistent with stake influencing inclusion once
timing is no longer the binding constraint. That is a different problem from this one and should be
measured before anything is changed for it.

---

## Follow-on: why our pools are still only ~52% included (2026-09-01)

Timing was one constraint. It is fixed. A second, independent one remains, and it is not stake.

**Inclusion clusters strictly by OPERATOR, not by stake** (epoch 100, 36 certs, 116 seats):

| family | pools | always | sometimes | never | mean inclusion |
|---|---|---|---|---|---|
| IOG | 3 | 3 | 0 | 0 | 100.0% |
| OYSTR | 3 | 3 | 0 | 0 | **100.0%** |
| PIR | 11 | 10 | 1 | 0 | 99.7% |
| KIWI | 2 | 1 | 1 | 0 | 98.6% |
| BIKES | 3 | 1 | 2 | 0 | 94.4% |
| HYPER | 3 | 1 | 2 | 0 | 63.0% |
| **BEAN** | **6** | **0** | **6** | **0** | **52.3%** |
| GRCM | 3 | 0 | 3 | 0 | 15.7% |
| NONSE, MRO | 6 | 0 | 0 | 6 | 0.0% |

**OYSTR runs three ~1.07M-ADA pools at 100%**, and 13 small pools always sign. Small stake is
categorically not the barrier — an earlier note in this report suggesting a tau-related ceiling for
1M pools was wrong and is withdrawn. Every family is internally uniform, which is what a
per-node/per-path property looks like; our six vote in the same millisecond, so nothing about the
individual pools can differ.

**Two things that are NOT the cause, each checked and rejected:**

- *Quorum truncation.* If the aggregator stopped on crossing tau, every certificate would be
  minimal. Removing any single signer drops it below tau in **0 of 36** certs; mean slack is 0.87
  points against a smallest seat of 0.34%, i.e. 2-3 spare small signers per cert. Votes are not
  discarded at quorum.
- *Certifying forger.* IOG1/2/3 forge 40 of 71 certs across epochs 99-100 and include a
  statistically indistinguishable 2.58-3.00 of our six. The wide cells are all n=1-2 noise.

**What IS true: our vote egress is a single point.** `leios-supervisor.sh:1027` sets
`--relay 149.248.207.219:4003` — one anycast address, so bean opens one authenticated backhaul
session, it lands on one machine, and only that machine can pull our votes:

| relay | external peers | leios votes |
|---|---|---|
| fra | 18 | in=42,105 out=393,535 |
| iad | 6 | in=0 out=0 |
| sjc | 2 | in=0 out=0 |
| nrt | 1 | in=0 out=0 |
| gru | 1 | in=0 out=0 |
| sin | 1 | in=0 out=0 |

Five of six relays carry zero votes, and the 11 external peers they hold between them never see a
BEAN vote. The mirror image shows on the receive side: bean's own best-tally caps at 72.1-72.7%
(44-45 signers) while the network's certs carry 47-55 signers at ~76% — bean sees fewer votes than
the aggregators do, and falls just short of tau, which is why `certs ready=0`.

**Verified vs inferred.** The counters, peer counts, single anycast target, operator clustering and
the two rejected hypotheses are all measured. That single-path egress *causes* the 52% is
**inferred** — plausible and consistent, but not proven: no measurement here times our vote's
arrival at a peer, and with a 40-slot L_diff there is nominally ample time for one relay to serve
everyone. Pull-versus-push may matter more than fan-out.

**The measurement that would settle it:** timestamp a BEAN vote leaving the producer and observe
when it arrives at an independent peer, or compare our vote's arrival at a certifying forger against
an OYSTR vote for the same EB. Until then, do not treat relay fan-out as the confirmed fix.

**Candidate remedy, if it is confirmed:** the relays already hold `int=5` sibling connections, so
fanning votes from fra to its siblings is contained and needs no change to the anycast ingress. That
is a `bean-ops` (`relay-runtime`) change, not a node change.

---

## The closure regression the fix caused, and the fix for it (2026-09-01)

Header-time registration moved the first closure dial from ~announce+3.7s to ~+0.6s. That is before
the announced EB exists at any peer, so the peer answered with a different one — `EB_MISMATCH`
("EB body served but its hash does not match the announced point") — and the retries ate into the
`announce+7` vote deadline. First-attempt SERVED collapsed **70.9% -> 8.7%**.

**A wrong hypothesis, deployed and falsified.** A peer x offset table showed `--target` serving
1-21% at announce+0..2s while `63.182.190.184` served 63-88%, so `targetLast` (22788dda5, fixed by
e1bfa7eea) demoted `--target` off rung 1. Deployed and measured: **5.9% SERVED, indistinguishable
from `--target`'s 8.7%**. The peer had only looked good because, as rung 2, it was dialled about a
second later. Peer and offset were confounded; the confound was named when the table was built and
then under-weighted. Reordering is inert and is NOT the fix.

**What was actually true** is the offset, and it holds across every source:

| first-dial offset | +0..1s | +1..2s | +2..3s | +3..4s | +4..5s |
|---|---|---|---|---|---|
| pre-arm SERVED | 12.8% | 64.3% | 76.0% | **88.9%** | 66.1% |
| post-arm SERVED | 0.3% | 53.5% | 43.2% | 46.8% | 31.2% |

**The fix** (7577c13ea) gives the announcement-triggered ladder its own defer —
`-Dcardano.bean.leios.closure.announceDeferMillis`, armed at 2500. `escalate()` still fires
immediately on the offer path, where the signal was already consumed and the EB is known to exist.
Measured after arming:

| | before | after |
|---|---|---|
| first-attempt SERVED | 8.7% | **15/15 (100%)** |
| `EB_MISMATCH` | 86.2% | **0** |
| `vote-skips: no-closure` | 27 | **0** |
| `window-missed` | — | **0** |
| votes at +7 (deadline edge) | 3.4-11% | **0** |

n=15 is small. What is not small is 15/15 against a prior 86% failure rate, with two independent
skip counters going to zero.

**Two mutants survived and both were right to.** `Math.max(0, deferMillis)` was dead — 
`runDeferThenLadder:306` already guards its wait on `> 0`. `extras.subList(1, size)` was dead —
`LeiosClosureSources.of` de-duplicates. Both removed rather than defended with a new assertion.

**Still open:** `unknown-rb` and `tip-not-announcer` are now the dominant miss categories, and
network-confirmed signing (73-78%) has not yet been re-measured across a full epoch with both the
relay vote gossip and this defer live.

---

## `RBs announced` is not a denominator (2026-09-01)

Three wrong conclusions today came from ratios whose denominator moved. Recording the shape so it
is not repeated.

`EBs received / RBs announced` read 78% on one node and 12% on another, which looked like a 6x
collapse in EB intake and prompted rolling back two live changes. Measured properly:

| | EB/min | RB announced/min | ratio |
|---|---|---|---|
| control (`fromHeader` only) | 2.00 | 2.57 | 78% |
| + defer | 1.42 | 7.85 | 18% |
| defer reverted | 1.57 | **12.85** | 12% |

**EB intake never moved.** The denominator quintupled. Ground truth from the explorer: the chain
produces **2.38 blocks/min**, so a node registering 8.7-12.9 RB announcements/min is registering
3.6-5.4x more RBs than exist.

The cause is `fromHeader` interacting with peer count. Registration happens on every validated
ChainSync header from every peer's fragment, and bean was following **40 consumers**. Fork headers
that never get adopted each register an announcement. It is idempotent per RB hash and losing forks
simply expire, so it is not a correctness problem — but it makes `RBs announced` a count of
*observed fork headers*, not of chain blocks, and it scales with how many peers happen to be
connected. In the same 10-minute window bean voted on **5 distinct RBs** while `RBs announced` grew
by 87.

**Consequences.** Any metric normalised by `RBs announced` is uninterpretable across nodes with
different peer counts or ages. Use the chain's own block rate, or an absolute per-minute rate, or
`votable` from the vote ledger. The `unknown-rb` percentage is inflated the same way: votes arrive
for RBs across every fork, so the ratio rises with peer count even when nothing has degraded.

**Cost of the error.** The defer was switched off for ~20 minutes and two extra restarts were spent,
on the strength of a ratio nobody had validated — the same class of mistake as the confounded
peer x offset table that produced the falsified ladder reorder, made again within the hour.

---

## The largest miss category is unattributed, and four mechanisms are ruled out (2026-09-01)

**The finding.** `OTHER` is 23 of 49 votable rows (47%) in the vote-ledger CSV since 16:55Z — the
single largest loss. Every one of those rows has `in_window=true`, a `closure_path` of `LADDER_0`
or `OFFER`, a `closure_at_slot` inside the deadline, and `seen_slot - announce_slot` of 0-5. Bean
held the RB and the closure, inside the window, and did not vote. The `detail` column, whose stated
purpose is *"the service sweep's label (svcReason, in detail) names it for the RCA"*, is **empty**
on all 23.

`OTHER` is the terminal `else` of `LeiosVoteLedger.finalizeRow` (~:646), reached only after
`inWindow`, closure-held-and-on-time, not-closure-invalid, and `isChainMovedPast(svcReason)` have
all been passed. With `svcReason` null, `CHAIN_MOVED_PAST` cannot fire either — which is why that
bucket shows 8 rows while `vote-skips: tip-not-announcer` counted 46. The counters increment
(separate `AtomicLong`s); the per-RB attribution never arrives.

**Ruled out by source, so nobody re-checks them:**

1. *`onMissClassified` is never called.* False — 7 call sites, `LeiosProducerService:2334-2375`.
2. *The ledger finalizes before the sweep classifies.* False. `onVoteTick:2225` calls
   `sweepMissedWindows(now)` first and `voteAccounting.onSlot(now)` after, with a comment saying
   exactly why: *"the slot tick AFTER the sweep, so a same-tick miss classification ... reaches the
   row before its write."*
3. *An off-by-one between the two thresholds.* False. The ledger finalizes at
   `slot >= deadline + 1`; the sweep classifies at `now > deadline`. Identical.
4. *The context is pruned before the sweep sees it.* False. `CONTEXT_RETENTION_SLOTS = 600`
   against a deadline of `announce + 7`.

**Still open:** the `lastSweptSlot` guard (`onVoteTick:2227` runs the sweep only when
`now > previous`), and `ctx.classified.compareAndSet(false, true)` making classification
once-per-context. Neither can be separated from the outside.

**This needs runtime data, not more reading.** Four hypotheses were falsified today; the last two
came from source inspection and were confidently wrong. The right instrument is
`feat/leios-instrumentation-rebased` (commit `08a5059ff`, 2549 tests green, probes default-off),
which stamps the missing per-stage reasons. It should ride the NEXT restart, not an extra one.

**Context for whoever picks this up.** 100% IS attainable: 24 of 121 seats sign every certificate
in epoch 102, including ~1M-ADA operators, so this is not a protocol ceiling. Our six seats miss
TOGETHER (0/6 in 15 certs, 6/6 in 17, variance ratio 4.14x against the independent model; when
BEAN1 misses the other five average exactly 0.00/5), so it is one gate decision, not six failures.
And the closure path — where most of 2026-09-01 was spent — is demonstrably NOT the bottleneck:
these rows show it succeeding.

---

## Where the loss actually is, and five hypotheses that were not it (2026-09-01, final)

**Bean votes on essentially every RB it registers.** With the ingest probe at 1-in-1 sampling and
`maxTracked=24` (so the map turns over every ~3 min and eviction definitely runs), 20 minutes
produced **24 `out=voted` and zero `out=no-vote`**, where a `no-vote` line is emitted for any
*announcing* RB that was registered and never voted. Median notice is **3.53 slots** (min 1.19,
max 7.27) against a window opening at +3, and the entire pipeline downstream of notice costs
~180 ms (`registered` 3379ms -> `voted` 3561ms).

So the vote gate is not the problem and neither is the closure path. **The loss is in RBs bean
never registers as live contexts at all** — it learns of them too late. Retro-resolution measures
exactly that population: announcements arriving **avg 13.1, max 25 slots late** for RBs peers had
already voted on. That is a learning/propagation failure, and it fits the all-or-nothing shape
(0/6 of our seats in 15 certs, 6/6 in 17, variance ratio 4.14x): one late header loses all six
seats together.

**Falsified in production or by measurement, in order:**

1. *Closure-ladder reorder* — deployed on a peer x offset table where peer and dial-time were
   confounded. 5.9% SERVED as rung 1, indistinguishable from the target's 8.7%.
2. *Closure defer (2500ms)* — fixed the proxy completely (SERVED 8.7% -> 98%, EB_MISMATCH 86% -> 0,
   no-closure 27 -> 0) and made the objective WORSE: signing 74.4% -> 32.3% over 16 certs with the
   producer frozen 71 minutes. Reverted by a pre-registered rule.
3. *EB intake collapse* — an `EBs/RBs announced` ratio fell 78% -> 12%. EB intake never moved
   (2.00 -> 1.57 EB/min); the denominator quintupled. Cost two rollbacks.
4. *Ledger ordering bug* — `onVoteTick` sweeps BEFORE it finalizes, deliberately, with a comment
   saying so. Thresholds match exactly (`> deadline` both sides). Context retention is 600 slots
   against a 7-slot deadline.
5. *A uniform ~7-slot header lag* — read off ONE probe sample that was near the maximum. The median
   is 3.53.

**The instrument had a bias worth recording.** A voted RB emits immediately; a miss is reported only
on eviction past `MAX_TRACKED`. At the 256 default that is ~30 minutes, so every early sample reads
100% `out=voted` and says nothing about failures. Fixed in `8e57ff3fe`
(`-Dcardano.bean.leios.probe.maxTracked`), documented in the source.

**100% is attainable** — 24 of 121 seats sign every certificate in epoch 102, including ~1M-ADA
operators — so this is an operational deficit specific to this node, not a protocol ceiling.

**Next.** The question is why announcements reach bean 13-25 slots late for the failing set, which
is the multi-peer follow path, not the Leios vote path. Nothing in the Leios vote pipeline is worth
tuning further; the evidence says it is already fast.
