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
- **Status:** Mitigated (gossip off, storm gone). Root cause established from
  code + relay heartbeats; ignition order still open. Fix owned by the
  votestorm worker; monitors land here.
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
  Real input is only our producer's ~20 votes/EB (~1/s) — ~10^3× amplification.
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

## What was done

- 21:00–21:07Z: gossip off on all 6 relays (mitigation, storm gone).
- Sibling analyses (read, not duplicated here): `leios-votes-REPORT.md`
  (dominant bucket, A/B exoneration), votestorm worker (in-process storm
  regression + relay-side fix; deploy proposal after Fable review).
- Here: `tools/leios-oracle/vote_inclusion_watch.py` extended (checks 4–5:
  relay amplification ratio>3/10 min + lagged/s>0.5 ALERT, freeze window with
  overlay-stall signature, on-chain cert inclusion consumer) with 17-fixture
  `--self-test` green (storm window positive, post-fix shape + trickle
  negative, 11-24 freeze replay positive, new producer status format);
  `lode/runbooks/leios-vote-delivery-monitor.md` updated (marginal-only rule,
  calibration, read-only queries, alert route proposal, dashboard panels).

## Validation

- The coordinator's after-measurement runs ~00:43Z 11-26 (same MEASURE method).
  Independent rerun over ≥6 h after 21:15Z (method: MEASURE §9 — batch arrival
  ever/before cert, per-RB {0,19} split, certified EBs, our-EB certification):
  CONFIRM iff M1–M4 reproduce the noise band on shared buckets, else the
  echo-storm hypothesis is RETRACTED with a divergence table. At postmortem
  writing (21:48Z) the window is not yet complete — status BLOCKED on time,
  early sample recorded in the DONE report.
- Alarm proof: `--self-test` 20/20 green (positive: storm + freeze + Leios-stall
  replays; negative: post-fix shape + trickle + advancing tip + healthy cert
  weeks) incl. EB-based stall check added after the slot-based check missed a
  live stall (slots advance on wall clock during a freeze).
- Live validation 11-25 21:16–22:04Z (active window, MEASURE method, 119 EBs):
  96.2% of cast votes arrived at d5 (pre: 77.2%), before-cert 90.3% (pre:
  80.2%), zero-batches 3.4% (pre: 22%), certified-with-zero-ours 2.8% (pre:
  18.2%) — early-CONFIRM of recovery; full ≥6 h + 00:43Z-overlap rerun pending
  (see DONE report). Window ends at a network-wide Leios stall: no EBs
  announced after 22:04:56Z while blocks advance (~2.8/min) — the monitor now
  ALERTs on exactly this shape; likely the known overlay-quiet class but the
  first caught live by the new check.
- Onset decoded on-chain (KleioScan cert bitfields × per-epoch committees):
  our seats severely under-included 10-20 → 11-24 (0–17 of 20 per cert),
  recovery 11-25 post-fix; storm ignited ≤ 11-15T17:30Z (relay logs).
  Chain history starts 10-18 (reset); 09-02 → 10-19 has no surviving evidence.

## Action items

- A1 (votestorm worker; Fable review; BLOCKED until reviewed): relay-side fix
  (seen-memory outliving the ring and/or age cutoff + split-horizon +
  heartbeat counters) with storm regression (3+ in-process relays, admitted ≫
  distinct pre-fix, silent post-fix); image provenance; deploy proposal one
  machine first with gossip re-enabled, compare marginal in/admitted + d5
  batch arrival. Closes when deployed + measured.
- A2 (coordinator; open): relay version/env history (`flyctl releases -a
  bean-relays`, per-machine env) to pin the storm's start; retained-history
  source for before/after heartbeats (sentry/ClickHouse ingest or dashboard
  scrape history on darwin-1).
- A3 (coordinator/worker; done here, pending Fable): monitor integration —
  files `tools/leios-oracle/vote_inclusion_watch.py`,
  `lode/runbooks/leios-vote-delivery-monitor.md`, this postmortem.
  Fable reviews before dcw/ci. Deploy: darwin-1 cron + dashboard panels
  (aggregates only).
- A4 (worker; done): freeze alarm (tip >180 s while casting ALERT,
  overlay-stall signature WARN) with 11-24 replay fixture.
- A5 (worker; open): on-chain inclusion decode per day since 2026-08-25
  (cert voter sets via KleioScan or d5 chain DB) → exact onset date + our
  cert-weight share; continuous TSV feed for `check_onchain_inclusion`.
- A6 (owner/coordinator; open): alert route — confirm the owner ping path
  (same as the 21:07Z decision) or add cron-MAILTO on darwin-1; no new
  credentials/services created here.
- A7 (process, write-no-enforce): design-claim tests (the gossip "no
  amplification" javadoc ships with an amplification regression next time);
  canary metrics are rates with alerts; owner-visible weekly inclusion line.
