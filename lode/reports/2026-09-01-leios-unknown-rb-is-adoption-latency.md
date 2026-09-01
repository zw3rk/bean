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
