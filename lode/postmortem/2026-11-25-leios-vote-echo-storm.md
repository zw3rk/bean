---
type: Postmortem
title: "Postmortem: Leios vote echo storm — relay gossip re-admitted evicted votes (2026-11-25)"
---

# Postmortem: Leios vote echo storm — relay gossip re-admitted evicted votes

- **Date:** storm confirmed 2026-11-25; mitigated 21:00–21:07Z; onset under
  investigation (see Action A5).
- **Severity:** high for Leios testnet certification. Our 20 pools (~10.3% of
  committee weight) were absent on 69–71% of missed quorums and 37% of
  certified EBs at IOG's `leios1-rel-a-1` (epochs 152–154, 608 certifiable
  EBs, 173 missed quorum). 46 of 83 uncertified EBs we voted on would
  plausibly have crossed τ=0.75 with our votes.
- **Status:** Mitigated and VALIDATED (round 4, window closed): gossip off
  fleet-wide since 01:42:54Z 11-26 (re-affirmed after the gru+sjc canary
  re-ignition); delivery 99.2% ever / 97.1% before-cert over the full ≥6 h
  window. Owner policy: gossip stays OFF — re-enable only if a controlled
  A/B beats the gossip-off baseline (~98.8% ever-arrived). Relay guard
  (owner design "Bloom + exact hybrid"): Fable APPROVE WITH NITS, shipped
  fleet-wide as image sha256:26d2c703… with gossip OFF (kill switch
  05:49:44Z 11-26; see A1). Root cause established from code + relay
  heartbeats; ignition order still open. Guarded-image gossip-off
  validation (2026-11-27 14:00–20:00Z): no regression — see A1.
- **Components:** cardano-bean `LeiosVoteBuffer` (ring eviction forgets dedup),
  bean-ops `SwarmVoteGossip` (sibling re-admit; `LEIOS_VOTE_GOSSIP=1`), relay
  vote-ingest seam. Producer casting is exonerated.

## What was reported

IOG (2026-11-25): our pools missing from the vote sets arriving at
`leios1-rel-a-1` far out of proportion to our weight, while IOG's own pools
sit at ~0–1% absent on certified EBs. Owner question: where does the vote go,
and how did we miss this degradation?

## Impact (measured 2026-11-25, block-2 arm unless noted)

- Producer casts 20/20 on 89.8% of EBs; seen2cast p50 2.9 s (window +3/+7 s).
  Casting is healthy and identical across closure-defer arms (2689 vs 2740 ms).
- ~22.8% of cast votes never reach the second observer (darwin-5); loss is
  all-or-nothing per 20-vote batch (per-RB arrived counts of 19 seats:
  0→83 RBs, 19→284). 52/286 certified RBs (18.2%) had ZERO of ours at quorum.
- Relay heartbeats (5-min marginals, all 6 Fly machines, pre-21:07Z):
  in 6.7–8k votes/s, admitted ~6k/s, drop ~6k/s, lagged up to ~60/s/machine.
  Real input is the whole committee via our producer (~4.5 distinct votes/s) — ~10^3× amplification.
- Ring: `LEIOS_VOTE_CARRY_MAX_BYTES=131072` (~819 votes at 160 B/vote) ⇒ a
  vote lives ~0.14 s in the ring at storm rates; slow subscribers lag out and
  skip whole batches.
- Post-mitigation (gossip off 21:00–21:07Z, same image digest): landing relay
  in ~10.6/s, drop 0, lagged 0; other machines in=0.

## Timeline (UTC, evidence-linked)

- 2026-09-01: gossip feature lands (bean-ops `ffb12b37`; `LEIOS_VOTE_GOSSIP=1`).
  Ring env `LEIOS_VOTE_CARRY_MAX_BYTES=131072` (~819 votes).
- 10-20 / 10-27: `deploy/darwin2-leios` tags (dcw-ci).
- 11-03: upstream credit-drop diagnosed; pipeline LeiosNotify requests (bean-side).
- 11-18 01:52Z, 11-22 03:18Z: darwin-2 Leios deploys (`df164e13f`, `b4a5d9ed2`).
  Available logs start 11-23 (d5) / 11-24 20:27Z (producer) — a step at
  either deploy can neither be ruled in nor out (needs on-chain decode, A5).
- 11-22 13:48+0900: `leios/w47-vote-window` merges (relay a peer's vote only
  for the newest 8 blocks, once) — narrows N2N re-relay, not the gossip path.
- 11-24 ~01:40Z → 11-25 01:40Z: 23.7 h false-reject freeze
  (`BodyRefScriptsSizeTooBig` on RBs `c0c61bbc`/`3ac09f8`; unwedge `b55c6a314`
  kill-switch). Excluded as cause: no votes could be cast, and the loss
  signature is identical immediately post-unwedge (05:00 hour).
- 11-25 01:40Z: unwedge, closure-defer A/B block 1 (2000); 07:55–08:15Z block 2
  (500). A/B exonerated by measurement (identical fetch/ready/cast/loss).
- 11-25 10:30–11:30Z, ~19:2xZ: network-wide overlay stalls (all-nets, both
  producers; self-resolve 44–90 min — known signature, no action).
- 11-25 ~13:55Z: MEASURE checkpoint — dominant bucket is cast-but-not-delivered
  (whole-batch death downstream of a COMPLETE producer serve onto the single
  backhaul link; backhaul steady, no reconnect/drop in window).
- 11-25 21:00–21:07Z: OWNER decision — `LEIOS_VOTE_GOSSIP=""` on all 6 relay
  machines (same image digest). Storm gone (see Impact). Revert documented:
  `--env LEIOS_VOTE_GOSSIP=1`. Live image `relay-renamed-8c4dea78-b`
  (provenance verification: votestorm worker, action A1).
- 11-26 ~01:17–01:43Z: stage-1 canary re-ignition (fail-open on full
  generation; gossip off both relays 01:42:54Z; see What was done).
- 11-26 01:34–03:59Z: ntfy delivery dead (SIGABRT in the launchd context;
  fixed in-process, test notice ~04:04Z; lesson in Detection gap).
- 11-26 02:54–04:01Z: outage (network-wide EB drought + darwin-2-local
  partition; vote path healthy; see A11).
- 11-26 05:25–05:32Z: guarded rollout (image sha256:26d2c703…, all 6
  relays, gossip off; see A1).
- 11-26 05:49:44Z: kill switch trip (ring-capacity lag-outs, no
  amplification — adm==new; gossip stays OFF; see A1).

## Root cause

`LeiosVoteBuffer.put` (`network-protocols/.../leios/demo/LeiosVoteBuffer.java`,
lines ~180–189): when the ring evicts the oldest vote under pressure it
removes that vote's key from the dedup set (`dedup.remove`, `headIndex++`,
`droppedCount++`). `SwarmVoteGossip` (bean-ops, enabled by
`LEIOS_VOTE_GOSSIP=1`) makes every relay drain each sibling's fan-out into its
own ring. The gossip javadoc claims "no amplification … terminates after one
round" — true only while ring lifetime exceeds mesh round-trip time. Once
rings diverge (lag-outs, reconnect replays), an evicted vote comes back from
a sibling as new and circulates forever: evict-forget + re-admit = unbounded
echo. At storm rates the ring holds ~0.14 s of votes, so EVERY vote is
re-admitted many times; subscribers that fall behind snap forward
(`reclaim()`/lag-out path, counted `laggedOut`) and skip whole batches —
which is why producer-complete 20-vote batches arrive 0/19 downstream.

## What this was not (ruled out with numbers)

- Closure-defer A/B: seen2cast 2689 vs 2740 ms, clos-gate 2.93 vs 3.06 slots,
  loss in both arms. Exonerated.
- 11-24 freeze: exclusion, not cause (above).
- Tip-not-announcer 8.8%: benign tip rule, ~10% of EBs unvoted, orthogonal to
  the 22.8% downstream batch death.
- Haskell-mesh credit-drop: Haskell consumers hold 100 outstanding; bean's own
  Notify server is request-driven (never drops for no credit).

## Contributing factor (confirmed during the fix review)

The producer forwards PEER votes to the relay store without BLS
verification (`LeiosFollowMain.java:709`, confirmed 11-25; intake
`LeiosEbFollower.java:2217`, `LeiosOfferIntake.java:490`). This is what made
the Fable-blocker real: a relay-only seen-key of (RB, voter) would let a
malicious relay censor by forging one vote per key — the fix keys the seen
cache on the signature digest instead. The deeper repair (verify peer votes
at the producer before relaying them) is a backlog action item below: the
relay guard bounds amplification, but unverified peer votes remain the
cheapest injection point into the vote path.

## Detection gap (how we missed it)

1. No chain-anchored inclusion tracking existed. `own-vote-in-cert` is
   self-referential (own tally ~99.6%) while chain-absent ran 17–37%. The
   canary counts status lines and degrades into a log-volume measure — exactly
   the failure mode that hides a delivery fault.
2. The 23.7 h freeze went unalerted: no "no block adopted for N minutes" alert
   watched ADOPT-STUCK lines.
3. Votes-served/votes-cast marginals look healthy (we cast 20/20, egress
   serves) — the loss is invisible without a downstream join
   (serve-vs-echo, producer-vs-observer), which no job computed until 11-25.
4. The gossip javadoc claimed "no amplification" with no test; canary metrics
   were counters read as vibes, never rates with alerts.
5. The 48 h baseline gate demoted the only storm-shaped signal to INFO while
   `lagged` stayed 0 (guard images drop re-offers without lagging), so the
   01:17–01:43Z re-ignition paged nothing: drop-floor WARNs only, ratio
   INFO pre-baseline. The watchdog's gentle (3x) tier keeps the baseline
   gate; the unambiguous storm signature (`unrec` marginal > 0,
   admitted/network ≥ 20, admitted≈drop > 50/s, two consecutive ticks)
   now ALERTs with no baseline gating (round 3; 66-fixture `--self-test`).
6. ntfy delivery was dead 01:34–03:59Z 11-26: every daemon send failed —
   `/usr/bin/curl` spawned from the launchd-run dashboard process dies
   with SIGABRT (rc -6) — while the route had been tested only from an ssh
   session, where curl works. Fixed on darwin-1 (in-process urllib POST,
   plus a one-shot `data/ntfy-test.flag` daemon-context test that returned
   sent-http-200 at ~04:04Z). Lesson: test an alert route from the process
   that sends it, not from a shell next to it. An `alert-route` health
   check now rides the snapshot (failed sends → panel WARN, retry next
   tick) with a fixture self-test of the send path.

## What was done

- 21:00–21:07Z: gossip off on all 6 relays (mitigation, storm gone).
- Relay fix + staged rollout (bean-ops `fix/relay-vote-storm`, owner GO
  'after 00:43Z, 2 then 6'): `70e3d8dd` (sig-digest `LeiosVoteSeenCache`
  at both ingest seams, fail-open stale drop, heartbeat `leios-guard`
  suffix) → Fable CHANGES REQUIRED (seen key without signature = censor
  vector) → `3af40942`+`ece6b7b2` (sig-digest key, 5k/generation 30k cap
  fail-open, heap holder, chunked ingest at both seams, catch-up rotation)
  → Fable r2 APPROVE WITH NITS → `5997e2eb`+`250361e6` (rotation re-anchor,
  digest seed, `unrec` counter) → Fable r3 APPROVE (3rd approval).
  Image `registry.fly.io/bean-relays:relay-voteguard-250361e6`
  (sha256:55ae4059…): stage 1 gru+sjc 2026-11-26 ~00:58/~01:02Z with
  `LEIOS_VOTE_GOSSIP=1`. Stage-1 15-min watch (01:03–01:17Z): no storm
  (admitted ≈ landing-relay rate, lagged 0, gru `seen_hit` 14795) — but
  `seen_size` hit the 5000 cap with `unrec`=267 (sizing assumed our votes
  only vs the real ~4.5 distinct committee votes/s). Stage 2 HELD for
  re-sizing (target ~60 min retention, ≥2x headroom); gru+sjc keep gossip
  on. Round 5 rebuilt the guard fail-closed exact (sibling seam; stopped,
  uncommitted), redesigned by round 6 (`31e23308`+`fd8391aa`, owner hybrid);
  round 7 (`7badbc83`+`c372ed2c`) folded the round-6 review (notably the
  policy catch: the hand-written SipHash-2-4 replaced by JDK HmacSHA256).
  Final rollout state under A1 below.
- 2026-11-26 ~01:17–01:43Z: STAGE-1 CANARY RE-IGNITION (the incident this
  round records). Between the two gossiping relays the echo loop restarted:
  01:21–01:22Z admitted≈drop≈500→4500/s on gru (sjc mirroring),
  `unrec` climbing past 150k; 01:41–01:42Z `unrec` ~630k with
  admitted≈drop ebbing to ~7/s as the capped ring stopped admitting.
  `lagged` stayed 0 throughout (new guard images drop re-offers without
  lagging). Gossip turned off on both 01:42:54Z; the storm stops
  (relay counters reset on restart). Cause: when the current generation is
  full, markSeen admits WITHOUT recording (fail-open). Every unrecorded
  vote is re-offered by the sibling after ring eviction and re-admitted —
  the loop is back. Compounded by the ~7x sizing error (per-generation cap
  sized for our 20 votes/EB vs ~4.5 distinct committee votes/s, so
  generations filled in minutes). Lesson: the sibling seam must fail
  closed; the producer seam may stay fail-open (own carriage), but gossip
  is optional carriage — refusing a sibling vote costs at most one extra
  hop. Fix direction (votestorm worker, round 5): fail-closed sibling seam
  (`sib_refused`), prefer early rotation while the retained window still
  exceeds 10x the ring lifetime (`early_rot`), both exposed on the
  heartbeat suffix.
- Sibling analyses (read, not duplicated here): `leios-votes-REPORT.md`
  (dominant bucket, A/B exoneration), votestorm worker (in-process storm
  regression + relay-side fix; deploy proposal after Fable review).
- Here: `tools/leios-oracle/vote_inclusion_watch.py` extended (checks 4–8:
  relay amplification admitted/network>3/10 min baseline-gated + lagged/s>0.5
  ALERT, producer vote-buffer wipe ALERT, EB-cert rate, relay presence,
  freeze window with overlay-stall signature, on-chain cert inclusion
  consumer) with 66-fixture `--self-test` green (storm + freeze + Leios-stall
  + buffer-wipe + stale-producer positives; healthy-fra + trickle + restart +
  pre-baseline-INFO + d5.tsv + split-hour negatives);
  `lode/runbooks/leios-vote-delivery-monitor.md` rewritten to the deployed
  daemon-thread system (ntfy.sh transition alerting, launchd restart path).

## Validation

- Coordinator gossip-off validation, 21:15Z 11-25 → 00:35Z 11-26 (~3.3 h,
  same MEASURE method, seats 14–31 + 147; `muse/leios-votes-AFTER.md`):

  | quantity | before (block 2, 373 EBs) | AFTER (211 EBs, 4009 votes) |
  |---|---|---|
  | votes ever arrived at d5 | 77.2% (22.8% never) | 98.8% (1.2% never) |
  | arrived before quorum/cert | 80.2% | 95.1% |
  | per-RB arrival count (of 19) | {0:83, 19:284} | {0:2, 9:1, 18:1, 19:207} |
  | certified RBs, zero of ours at quorum | 52/286 = 18.2% | 7/182 = 3.8% |
  | certified RBs, all ours at quorum | 218/286 = 76.2% | 168/182 = 92.3% |
  | arrival delay (arrived only) | p50 2.50, p90 3.13 s | p50 2.28 s, p90 2.52 s, p99 9.64 s |

  Caveats recorded there: one ~3.3 h window, no A/B time-matched control,
  4 imperfect RBs + 6 unjoined EBs look like forks/edges.
- Round-2 rerun, 21:15Z 11-25 → ~01:40Z 11-26 (~4.4 h, same method, same
  19-seat set, d5 clock +2.02 s; extended run): cast 6840 votes / 360
  joined EBs — ever-arrived 99.0% (never 1.0%), before-cert 96.9%, per-RB
  {0:3, 9:1, 18:1, 19:355}, zero-at-quorum 7/308 = 2.3%,
  delays p50 2.26 / p90 2.54 / p99 6.62 s. The same imperfect-RB shape and
  the same 7 zero-quorum RBs as AFTER, plus ~150 more perfect RBs; delay
  percentiles reproduce to the decimal. Overlap 21:15–00:35Z vs the
  coordinator AFTER run (same ~212-RB sample): SUPERSEDED interim
  (97.8% vs 98.8%, 94.2% vs 95.1%, 1.7% vs 3.8% via the non-reproducible
  `analyze2.py` variant) — replaced by the round-4 overlap below
  (98.75% vs 98.8%, 94.8% vs 95.1%, 7/177 vs 7/182); independent method,
  same conclusion.
- Full ≥6 h rerun, 21:15Z 11-25 → 03:15Z 11-26, window closed (round 4,
  same method, same 19-seat set, d5 clock +2.02 s; surviving turnkey on
  darwin-1 `/tmp/r4`: `bash /tmp/pull-d2.sh`, `bash /tmp/pull-d5.sh`,
  `bash /tmp/r2/pull-nt2.sh`, `python3 /tmp/r2/analyze.py`; d2 rotation
  ruled out, d5 has no archive — single live log): 8860 cast lines (span
  21:16:06Z → 02:54:43Z — RESOLVED by the 02:54–04:01Z outage RCA (A11):
  network-wide EB drought + darwin-2-local partition; vote path healthy) →
  8189 ours-votes / 431 joined EBs — ever-arrived 99.2%, before-cert 97.1%,
  per-RB {0:3, 9:1, 18:1, 19:426}, zero-at-quorum 7/371 = 1.9%, delays p50
  2.27 / p90 2.54 / p99 6.58 s. The 3 zero-arrival EBs: 1 certified
  storm-tail (`c42bf74…`, cert 21:16:47Z, 112 other pools' votes present;
  interim, commit-message only, no analyzer output cited) +
  2 uncertified orphans (21:39Z storm-tail edge, 01:37Z canary window) with
  NO d5 votes from ANY pool — never propagated, not a delivery failure.
  Overlap 21:15–00:35Z vs the coordinator AFTER run (same ~206-RB sample):
  ever 98.75% vs 98.8%, before 94.8% vs 95.1%, hist {0:2, 9:1, 18:1,
  19:202} vs {0:2, 9:1, 18:1, 19:207}, zero-at-quorum 7/177 vs 7/182 (the
  SAME 7 storm-tail RBs, all cert 21:16–21:36Z), delays agree to the
  decimal — independent method, same conclusion (d99 is tail-noisy: the
  known ~130 s post-stall-recovery late vote). SUPERSEDES the interim
  figure (8417/443, 3/378 via the non-reproducible `analyze2.py` variant):
  AFTER, round-2, and round-4 reruns all agree on the 7 zero-quorum RBs.
  Post-stall zero-at-quorum is ZERO. Hourly ever: 21:xx 97.5% (storm tail)
  → 22/00/01/02:xx 99.3–100%. Verdict: CONFIRM, validation closed.
- Alarm proof: `--self-test` 66/66 green (positive: pre-21:07Z storm,
  freeze, 22:05 Leios-stall, buffer-wipe, stale-producer replays, plus the
  11-26 canary re-ignition onset — all three storm rules — and its saturated
  tail — unrec rule only — both ALERTing on the second consecutive stormy
  tick with no baseline; negative: healthy fra 00:12–01:09Z 11-26, healthy
  canary 01:03–01:17Z 11-26, post-fix shape + trickle + restart,
  pre-baseline ratio INFO, advancing tip, healthy cert weeks, d5.tsv format)
  incl. the EB-based stall check added after the slot-based check missed a
  live stall (slots advance on wall clock during a freeze).
- Live validation 11-25 21:16–22:04Z (active window, MEASURE method, 119 EBs;
  interim, commit-message only, no analyzer output cited):
  96.2% of cast votes arrived at d5 (pre: 77.2%), before-cert 90.3% (pre:
  80.2%), zero-batches 3.4% (pre: 22%), certified-with-zero-ours 2.8% (pre:
  18.2%) — early-CONFIRM of recovery, superseded by the two wider reruns
  above. Window ends at a network-wide Leios stall: no EBs announced after
  22:04:56Z while blocks advance (~2.8/min) — the monitor now ALERTs on
  exactly this shape. The stall ran 22:04:56Z (last EB-ann) → 00:00:56Z
  (first post-stall EB-anns; cert gap 22:04:58 → 00:01:00Z) = ~116 min;
  chain healthy throughout — a Leios-layer stall with a healthy chain,
  same class as 10:30–11:30 and ~19:2x. 02:54–04:01Z producer-silence/d2-dark
  window: RESOLVED by the 02:54–04:01Z outage RCA (A11): network-wide EB
  drought + darwin-2-local partition; vote path healthy.
- Onset decoded on-chain (KleioScan cert bitfields × per-epoch committees):
  our seats severely under-included 10-20 → 11-24 (0–17 of 20 per cert),
  recovery 11-25 post-fix; storm ignited ≤ 11-15T17:30Z (relay logs).
  Chain history starts 10-18 (reset); 09-02 → 10-19 has no surviving evidence.

## Action items

- A1 (votestorm worker; Fable APPROVE WITH NITS; DEPLOYED, GOSSIP OFF): relay-side fix
  shipped as `70e3d8dd` → `3af40942`+`ece6b7b2` → `5997e2eb`+`250361e6`
  (sig-digest seen cache, per-generation cap, chunked ingest, `leios-guard`
  counters, with storm regression) → `3acbd229`+`e59fa4cc` (r4 resize) →
  `31e23308`+`fd8391aa` (r6 owner-hybrid redesign); stage 1 (gru+sjc, gossip re-enabled,
  image sha256:55ae4059…) was quiet 01:03–01:17Z but re-ignited ~01:17–01:43Z
  (fail-open on full generation + ~7x sizing error; gossip off 01:42:54Z).
  Rounds 5–7 rebuilt the guard per the owner "Bloom + exact hybrid"
  direction (exact sig-digest tier + 2 rotating keyed Bloom tiers, sibling
  seam fail-closed with `sib_refused`, early rotation `early_rot`) and
  folded Fable's round-6 review (`7badbc83`+`c372ed2c` on bean-ops
  `fix/relay-vote-storm`: JDK HmacSHA256 keying, producer Bloom-hit admit,
  re-based rotation window, honest reclaim, `prod_bloom_admit` gauge).
  Image `registry.fly.io/bean-relays@sha256:26d2c703…` rolled to all 6
  relays 05:25–05:32Z 11-26 via guarded Machines API posts. Canaries: gru
  alone 15 min clean; gru+sjc run 1 tripped on a single lag-out (stop rule
  too strict — recalibrated against the fra gossip-off baseline); run 2
  30 min clean (adm==new 7087/7087 each, ~29k repeats caught, all guard
  counters 0, fill 62‰). Fleet-wide gossip on 05:32Z → kill switch tripped
  05:49:44Z on fra lag-outs (11 in ~15 min vs ~7.8 allowed) with NO
  amplification (adm==new on all six, unrec/sib_refused/early_rot 0, fill
  ≤ 72‰). By then the distinct vote rate had risen to ~16/s/relay, i.e.
  ring lifetime ~50 s at 131072 B — the lag-outs are ring-capacity bound,
  not gossip. Final state: guarded image fleet-wide, gossip OFF (owner
  rule: keep gossip only if a controlled A/B beats gossip-off delivery).
- Guarded-image gossip-off validation, 2026-11-27 14:00–20:00Z (the planned
  11-26 ~11:47Z run was lost to a coordinator session restart; MEASURE
  method, 336 voted EBs / 282 certified in the ~2 h active sub-window):
  ever-arrived 99.70% (6680/6700), before-cert 95.85% (5406/5640),
  zero-at-quorum 6/282 = 2.1% (all six are timing races — our votes landed
  0.03–0.4 s after the cert), per-RB {20/20: 334, 0/20: 1 unjoined EB},
  delay p50/p90/p99 2.30/2.73/3.80 s; our share of d5 VoteAcquired 17.0%.
  Versus the old-image gossip-off baseline 99.2% / 97.1% / 1.9%: no
  regression (before-cert −1.2 pt on a small sample). Two network-wide
  Leios stalls (14:04–16:01Z, 18:04–20:00Z: no EB announced while blocks
  continued, ~2 h each on even-hour boundaries, also 11-25 10:07–12:00Z and
  22:05–00:00Z) were excluded; no producer outage in the window.
- A2 (coordinator; OPEN, confirmed round 4): relay version/env history (`flyctl releases -a
  bean-relays`, per-machine env) to pin the storm's start; retained-history
  source for before/after heartbeats (sentry/ClickHouse ingest or dashboard
  scrape history on darwin-1).
- A3 (done here; Fable review round 2 → 15 fixes shipped; round 3: storm
  signature): monitor integration — `tools/leios-oracle/vote_inclusion_watch.py`
  (66-fixture `--self-test`: guard-suffix parsing, baseline-independent storm
  ALERT on 2 consecutive stormy ticks, canary healthy-window negative),
  `lode/runbooks/leios-vote-delivery-monitor.md`, this postmortem. Deployed:
  darwin-1 in-serve daemon thread + `/api/votewatch` + panel 0 (aggregates
  only). Fable reviews before dcw/ci.
- A4 (worker; done): freeze alarm (tip >180 s while casting ALERT,
  overlay-stall signature WARN) with 11-24 replay fixture.
- A5 (worker; OPEN, confirmed round 4): on-chain inclusion decode per day since 2026-08-25
  (cert voter sets via KleioScan or d5 chain DB) → exact onset date + our
  cert-weight share; continuous TSV feed for `check_onchain_inclusion`.
- A6 (owner DECIDED + implemented 11-26): alert route = ntfy.sh.
  Owner-held topic in `~/.config/leios-alert/ntfy-topic` (mode 600, darwin-1
  only, never in git/logs/JSON/panel). POST only on level transitions
  (OK→WARN, →ALERT, ALERT→OK) with per-check 30 min cooldown and a hard
  6/hour cap; body aggregate numbers only. Test notice returned HTTP 200.
- A8 (BACKLOG, confirmed round 4): verify peer votes (BLS) at the producer before relaying
  them (`LeiosFollowMain.java:709` forwards unverified today); the relay
  seen-cache is keyed on the signature digest so a forged vote cannot evict
  a real one, but injection at the producer intake stays open.
- A9 (owner decision pending): measured ring-capacity increase. The
  05:49:44Z kill-switch trip was ring-capacity bound, not gossip: at the
  ~16 distinct votes/s/relay then observed, the 131072 B ring
  (`LEIOS_VOTE_CARRY_MAX_BYTES`, ~819 votes) holds ~50 s of votes, and
  lag-outs follow. Size the next increase from measured distinct-vote
  rates with headroom, not from our own cast rate.
- A10 (owner rule): any future gossip re-enable runs as a controlled A/B
  with a gossip-off control relay, and keeps gossip only if it beats the
  gossip-off delivery baseline (this round: no win — kill switch, gossip
  stays OFF on the guarded image).
- A11 (from the darwin-2 02:54–04:01Z outage RCA, coordinator-held): enable
  `--forge-veto` monitor at the next producer restart, flip to enforce
  after ~24 h with zero wrong vetoes vs d5; relay-egress DOWN 03:09–03:31Z
  (fan-out half of the partition) still needs an ops investigation; fixes
  (a) rejoin window + (b) no-delivery forge gate are in progress on
  `fix/forge-partition-guards`; the network-wide EB-announcement droughts
  (02:55–03:08, 03:17–04:00Z with healthy Praos) need upstream (Haskell
  announcer) follow-up if recurrent.
- A7 (process, write-no-enforce; confirmed round 4): design-claim tests (the gossip "no
  amplification" javadoc ships with an amplification regression next time);
  canary metrics are rates with alerts; owner-visible weekly inclusion line.
