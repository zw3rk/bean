---
type: Report
title: Deep code review — node, relay, sentry (defect / gap / reuse report)
date: 2026-07-13
---

# Deep code review — node, relay, sentry

**Reviewed:** master @ `05774192e` (2026-07-13). **Scope:** node-app (follow / forge / p2p / relay
packages), network-protocols, network-mux, consensus, storage, sentry-agent / sentry-event /
sentry-spool / sentry-protocol, cloud/relay-fly, cloud/sentry-fly. Out of scope by request:
bean-index, bean-wallet, ledger-*, plutus-uplc, replay/bench tooling (except as reuse evidence).

**Method:** seven independent deep-read passes (follow/chain-selection · forge & adoption
instrumentation · diffusion/serving · relay · sentry · reuse/structure · performance/concurrency),
each restricted to findings verified against source with quoted evidence, then cross-checked and
deduplicated. The headline findings (FOLLOW-2, SENTRY-1, RELAY-1, DIFF-2, PERF-1, and the
live-follow-path inventory) were re-verified line-by-line in a second pass. Line numbers are from
master @ `05774192e`.

**Live-path inventory (verified — read this before triaging):** all three darwin-2 producers run
**MultiPeerFollower** (`--peers` + `--ledger-peers 8..20 --follow-pipeline-depth 16`,
`ops/darwin-2/bean-node.sh:49-50,72-73,107-108`; leios keeps `--target …:164` only as the magic +
process marker). `NodeFollower` is live only on the `--target`-without-`--peers` fallback
(`FullNodeMain.java:2535`); `N2nFollowEngine` is live only in the relay fleet;
`HeaderFirstFollow` has zero production callers; the eager candidate ledger
(`MultiForkCandidateLedger`) is unwired. Findings against the fallback paths are graded
accordingly (real bugs, dormant today, armed the moment someone falls back).

---

## Executive summary

The codebase is in substantially better shape than the production scar tissue suggests. The forge
path is genuinely latency-engineered (schedule-driven leadership, VRF-cert reuse, KES pre-warm,
lazy body snapshot, announce-first ordering with a lock-free fast path, async telemetry). The
announce/serve side is event-driven end-to-end — no polling on any production announce path. Fork
choice correctly encodes Praos longest-chain + restricted VRF tie-break, the k-bound is structural
in ChainDb, and every historical wedge class (#52/#67/#68/#69/#77/#78/#110/#136/#142/#149/#177/
#183/#184) has a real, regression-pinned guard on master. Mutable static state is essentially
absent, `byte[]` record hygiene and interrupt discipline are consistently right, and DoS bounds on
the serving side are unusually thorough.

**The adoption problem is not in the forge path.** The blocks are forged on time and announced in
microseconds. The losses concentrate in four places, in this order:

1. **MultiPeerFollower coordination seams** — a disconnected peer's stale candidate fragment
   silently aborts every selection pass while it "wins" (FOLLOW-2); a budget-expired reorg fetch
   leaves a zombie reader that poisons the peer's BlockFetch channel and triggers re-fetch storms
   (FOLLOW-1); the peer-ahead fast watchdog fires `forceReconnectAll()` at exactly the moment a
   fresh block arrives after a quiet gap, tearing down all diffusion duplexes during the height
   race (FOLLOW-4).
2. **Relay carry seams** — the egress re-anchor wipes the shared window empty without installing
   the tip block, stranding every parked downstream peer and propagating fleet-wide (RELAY-1); the
   one recovery path without a stall guard pins the recovery lock forever if it wedges (RELAY-2);
   a follow session whose appends stop linking silently fetches-and-drops forever while holding
   the single producer admission permit (RELAY-3). Together these mechanistically explain
   "carries=false / producer uploads high / downstream pulls ≈ 0".
3. **Serving-edge honesty** — a peer whose cursor we cannot serve is parked in MustReply forever
   instead of disconnected (DIFF-1), which both wastes connection slots and pollutes the
   `ext-parked` gauge used to judge the relay.
4. **Low-density-net calibration** — every gate/verdict constant (grace 120 slots, settle 120
   slots, freshness 90 s, stall 90 s/12 s) was tuned for 20 s-block nets and quietly misbehaves on
   leios (FORGE-3/5, FORGE-2, RELAY-6, FOLLOW-8), the net with the worst adoption.

**And the instruments are lying.** The team is steering the adoption fight with corrupted data:
the relay-diffusion CSV double-counts every pull and records phantom pulls (DIFF-2, one-line fix);
the leios ext/int gauge is blind because :3003 lacks proxy-proto (RELAY-9); the Koios
authoritative verdicts can be terminally wrong from indexer lag (FORGE-2); adoption KPI rows
vanish across restarts (FORGE-7); and the schedule emitter can print a false "σ=0 → 0 leader
slots" (FORGE-13). Fixing the instruments is cheap and should come first — you cannot tune what
you cannot measure. (The historical "tracker reports ~0%" defect is root-caused and **already
fixed**: see FORGE-1.)

On **reuse**: the picture is "two migrations finished halfway". The shared cores exist and are
good (`N2nFollowEngine`, `ChainSyncPipeline`, `KeepAliveRunner`, the peerselection framework,
`CarryStallDetector` composition) — but the hard callers were never migrated, so full parallel
implementations remain alive in production (NodeFollower's inline loop; sentry's legacy
`SentryFollower` vs the flag-off peerselection stack). Finish the two gated migrations and
decompose the two monoliths (`FullNodeMain` 3,345 lines with a ~2,233-line `main()`;
`MultiPeerFollower` 3,295 lines), and the remaining findings are routine cleanup.

---

## Fix-first list (ordered; adoption impact × effort)

| # | Finding | One-liner | Effort |
|---|---------|-----------|--------|
| 1 | FOLLOW-2 | Remove a disconnected peer's fragment from the registry (or skip session-less winners) — stops silent multi-second adoption stalls after every peer drop | tiny |
| 2 | DIFF-2 | `ParkTrackingChainReader.peekBlock` override — un-corrupts the relay-diffusion CSV | one line |
| 3 | RELAY-1 | Install the producer tip block after the egress re-anchor (and prefer a bounded rollback over the ORIGIN wipe) | small |
| 4 | FOLLOW-4 | Peer-ahead watchdog: require the signal to persist across ticks — stops `forceReconnectAll()` during the height race | small |
| 5 | FOLLOW-1 | Single-flight reorg body fetches per session; close the session on budget expiry — kills the re-fetch storms | small |
| 6 | RELAY-2 | Put the SW-1b recovery follow under `SwarmFollowStallGuard` + bound its lifetime | small |
| 7 | RELAY-3 | Count consecutive `addBlock=false` per engine session → resync/reconnect — bounded instead of silent no-carry | small |
| 8 | SENTRY-1 | Uploader: stop the drain at the first record that doesn't fit — silent permanent data loss under backlog | small |
| 9 | FORGE-3 | Gate the `caughtUp` stale-signal backstop on peer-ahead-by-height — recovers skipped leader slots on leios | small |
| 10 | RELAY-9 | proxy-proto on :3003 + leios net spec (lockstep) — makes the leios ext gauge real | config |
| 11 | FORGE-2 | Koios ORPHANED must survive indexer lag (longer settle + two-strike) before becoming terminal | small |
| 12 | RELAY-4 | A stale relay-auth cert must not crash-loop the producer — degrade the one egress, keep forging | small |
| 13 | DIFF-1 | Disconnect (don't park forever) peers whose cursor is un-serveable; split the parked gauge | medium |
| 14 | FORGE-4 | Pass the genesis-derived epochs/f/stability into `LeadershipScheduleProvider` (the "MUST match" comment → code); consider re-checking `isLeader` on cache HIT | small |

Then the structural pair that de-risks everything else: finish the **NodeFollower →
N2nFollowEngine** migration (REUSE-1) and the **sentry legacy → peerselection** cutover (REUSE-2),
and split **FullNodeMain / MultiPeerFollower** (REUSE-3/4).

---

# A · Node — follow / chain-selection / reorg

### FOLLOW-1 — Budget-expired reorg fetch poisons the peer's BlockFetch channel (re-fetch storms)
**P1 · race/adoption · `MultiPeerFollower.java:405-423, 3106-3121`, `BlockFetchClient.java:53-56`, `MuxChannel.java:185-208`**
A reorg body fetch exceeding `REORG_FETCH_BUDGET_MILLIS` (4 s) is "abandoned to its own vthread
and discarded" — but `f.cancel(true)` cannot interrupt `MuxChannel.receive` (parked in
`awaitUninterruptibly()`), so the abandoned reader stays alive on the channel. The next selection
tick (200 ms) re-picks the same winner and issues a second `fetchRange` on the **same**
`BlockFetchClient`. Two concurrent readers steal each other's messages ("expected StartBatch or
NoBlocks, got Block", short counts, wrong-range bodies → VERIFY-FAIL); each failed tick spawns
another reader. The channel is poisoned until `forceReconnectAll` (45/150 s watchdogs). This is
the mechanism behind the live "#184b: 354 MB re-fetched per attempt" signature — the byte-cap
shrank chunks but did not remove the concurrent-reader race.
**Fix:** single-flight the fetch per session (skip the switch tick while one is in flight), or on
budget expiry close the session — a peer that can't serve 8 MiB in 4 s should be reconnected, not
re-asked on a poisoned channel.

### FOLLOW-2 — Stale fragment of a disconnected peer wins the fold and aborts selection (and suppresses forging)
**P1 · bug/adoption · `MultiPeerFollower.java:2753-2757, 2147-2152, 1534-1550` — independently re-verified**
`runPeer`'s per-connection `finally` removes only `sessions` + `nonceByPeer`; the comment "a
disconnected peer (no session) is never a select winner" is **false** — `selection.bestPeer` folds
over `registry.candidateTips()`, which still holds the stale fragment (removed only when the peer
*thread* is reaped in reconcile, ≤60 s cadence). While the stale fragment wins:
`fragment == null || session == null → return` abandons the **whole** selection pass every 200 ms
without trying the next-best connected peer — no adoption at all — and the same stale tip feeds
`bestCandidateBlockNoCache`, so `ForgeSyncGate.behindNetworkByHeight` also suppresses forging.
Duration: 5 s reconnect in the good case; for a gone-for-good peer, until another candidate
strictly outgrows the stale one (~1 block period: 20 s preview, 70-180 s leios) — and the
frozen-tip + peer-ahead combination then feeds FOLLOW-4's blanket reconnect.
**Fix:** `registry.remove(peer)` in the per-connection `finally` (a reconnect rebuilds the
fragment via `openFragment`), or filter candidate tips to `sessions.containsKey(peer)`.

### FOLLOW-3 — Torn `(anchorHash, headers)` read can permanently ban an honest peer
**P1 · race · `MultiPeerFollower.java:2760-2777`, `CandidateFragment.java:162-182`, `ChainDb.java:538-544`**
`executor.executeReport(fragment.anchorHash(), fragment.headers())` is two separate synchronized
calls; a concurrent `extend()` on a fragment at `maxLength` (k=2160 — exactly long catch-up) can
slide the window past all committed entries between the two reads. The executor then uses the
stale anchor fallback, `switchToFork`'s linkage pre-check fails, `reorg` returns false → mapped to
`REJECTED_TOO_DEEP` → **untrusted peer permanently banned** (no unban API). An honest
`--ledger-peers` peer serving the canonical catch-up chain can be banned for our torn read.
**Fix:** snapshot `(anchorHash, headers)` atomically (one synchronized method returning both);
treat a linkage-refused `switchToFork` as retryable, not as a >k fork.

### FOLLOW-4 — Peer-ahead fast watchdog fires `forceReconnectAll()` at the adoption-critical moment
**P1 · wedge/adoption · `MultiPeerFollower.java:1408-1418, 462`, `FollowStallWatchdog.java:61-72`**
The #177 watchdog measures "tip frozen ≥45 s" but samples "peer ahead" **instantaneously**. The
frozen-window clock keeps accruing through a normal quiet gap; the instant a new block's header
lands in any fragment, a tick landing in the header-arrived-but-not-yet-adopted window (~0.1-1 s,
tick 4 s) fires `forceReconnectAll()` — tearing down every follow session **including their
outbound `N2nDuplex` diffusion bundles** exactly when the height race is on (the 0-pull →
born-orphan setup). Order 10-100 spurious fleet-wide reconnects/day on preview; worse on leios
where 70-180 s gaps are the norm. The 150 s `RECONNECT_PEER_AHEAD` (:2064-2076) has the same
shape with a longer fuse.
**Fix:** require peer-ahead to persist (fire only if also true on the previous tick, or clock the
window from when the peer first became ahead) — the same recalibration the wall-clock watchdog
already got.

### FOLLOW-5 — Switch decision not re-validated against the tip at commit time
**P2 · race · `MultiPeerFollower.java:2726, 2758-2792` vs `ForgeLoop.java:985`**
`selectAndMaybeSwitch` snapshots `ourTip`, then spends up to 4 s fetching bodies before
`coordinator.reorg` commits. `ForgeLoop.addBlock` is not under `selectionMonitor`, so bean can
forge H+1 on tip H while a switch to a peer's H+1 (decided against old tip H) is in flight — the
reorg rolls bean's fresh forge off **without running the equal-height VRF tie-break** against it.
Narrow window, but the contested same-height slot is the adoption-critical case.
**Fix:** re-read the tip immediately before `coordinator.reorg` and abort unless
`order.preferCandidate(currentTip, candidateTip)` still holds.

### FOLLOW-6 — Producers forfeit leader slots at every epoch boundary until the first adopted block
**P2 · adoption · `BlockProducer.java:165-172`, `LiveEpochNonce.java:137-139`**
`LiveEpochNonce.forEpoch(E+1)` returns null until a peer's E+1 block is **adopted** (η published
only on adoption), so `produce` returns `NO_ETA` for the first slot(s) of every epoch — even
though the holder already carries the finalized `nextNonce`. If bean leads the first slots of an
epoch it forfeits them by construction (~`20 × f × σ_bean` slots/epoch on preview/preprod).
**Fix:** serve `nextNonce` for E+1 once wall-clock has crossed the boundary and the tip is caught
up to the last pre-boundary block.

### FOLLOW-7 — Fail-open (#77) still permanently bans the first quorum−1 honest rejector peers
**P2 · robustness · `MultiPeerFollower.java:2632-2657`, `FailOpenDecision.java:66`, `CandidateRegistry.java:103-110`**
`failOpenOrBan` bans non-seed peers while `distinct < 3`; when the quorum later trips, the earlier
bans are never lifted (no unban API, `banned` only grows). On a bean σ/η bug, each false-rejected
canonical header permanently costs up to two honest peers.
**Fix:** when a hash flips to FAIL_OPEN, unban that hash's earlier rejectors (they're in
`FollowRejectTracker`), or defer bans one reconnect cycle.

### FOLLOW-8 — Single-peer stall watchdog default (12 s) fires on normal inter-block gaps
**P2 (dormant) · calibration · `NodeFollower.java:115, 1624-1649`**
`DEFAULT_FOLLOW_STALL_MILLIS = 12_000` on nets with f=0.05 ⇒ mean gap 20 s ⇒ ~55% of gaps fire the
watchdog; on leios essentially every block. Each fire closes the mux (killing that connection's
diffusion bundle) and re-anchors. Dormant (producers use `--peers`) but this is the documented
fallback with a producer-grade default — the same wall-clock-vs-low-density class as the reverted
#177 watchdog.
**Fix:** gate on peer-ahead (the loop already tracks `RollForward.tip()`), or scale the default by
the net's block-gap distribution.

### FOLLOW-9 — `--peers`-without-`--ledger-peers` overload has no watchdogs at all
**P2 (dormant) · gap · `MultiPeerFollower.java:1208-1224` vs `:1238-1430`, `FullNodeMain.java:2956-2962`**
The static-list overload has no stall watchdogs, health ticks, or reconcile loop — all the
#69/#88/#136/#177 recovery machinery lives only in the dynamic overload. A `--peers`-only node
retains the historical keepalive-masked-stall wedge exposure.
**Fix:** run the watchdog/health loop for both overloads (a static list is a constant supplier).

### FOLLOW-10 — Dead/vestigial follow paths carrying known-fixed bugs
**P2 · dead code · `HeaderFirstFollow.java:96`; `MultiPeerFollower.java:889-894, 2690-2717, 3069-3088`**
(a) `HeaderFirstFollow` has zero production callers and still gates on `header.isConway()` — the
exact #110 Dijkstra-wedge bug fixed elsewhere; a trap if revived. Delete or fix. (b) The eager
candidate-ledger path (`setEagerCandidateLedger` etc. + `MultiForkCandidateLedger`) is unwired,
self-documents as "net-negative for honest Praos", and carries a latent copy of FOLLOW-1's
shared-channel race. Removing it materially shrinks the 3,295-line file.

### FOLLOW-11 — Selection ticker swallows every RuntimeException silently
**P2 · robustness · `MultiPeerFollower.java:1191-1196`**
`catch (RuntimeException ignored)` with no log: a persistently-failing `selectAndMaybeSwitch` on
the ticker path (decode error at tip, closed ChainDb) is invisible. One throttled stderr line
makes a dead ticker diagnosable.

### FOLLOW-12 — `PendingHeaderBuffer.retractIfAbsent` check-then-act race
**P2 · race · `network-protocols/.../PendingHeaderBuffer.java:121-130`**
`if (pending == p) pending = null;` on a plain volatile can clobber a concurrent `publish` of a
newer on-chain forge — that block loses its fast-path announce (falls back to the ChainDb notify;
slower, not lost). Use `AtomicReference.compareAndSet`.

### FOLLOW-13 — Pure `rollbackTo` doesn't bump `tipVersion`
**P2 · robustness · `ChainDb.java:193 vs 408-451`, `ReorgCoordinator.java:123-128`**
A rollback without a subsequent append changes the tip without waking `awaitTipChange` waiters —
parked ChainSync responders don't send the RollBackward until the next append or timeout. Bump the
version on rollback.

**Verified-good (don't churn):** the #149 σ-settled-frontier fix **is on master**
(`PeerHeaderValidator.java:293-296` gating on `LedgerStateTracker.settledEpoch`,
`LedgerStateTracker.java:401-433`) plus the `-Dcardano.bean.peer.leadership.off` kill switch and
#77 fail-open. Duplicate/out-of-order redelivery is guarded at every layer (fragment linkage,
`lastFoldedSlot` idempotency incl. the G1 double-fold class, ChainDb linkage). The #110 k-guard,
#52 intersect-provenance gate, #78 seed-gap guards, #183 trusted-seed re-anchor, and #184 byte-
capped catch-up are all present and coherent. `ChainOrder`/`MultiPeerSelection` faithfully encode
Praos longest-chain + restricted VRF tie-break.

---

# B · Node — forge path & adoption instrumentation

### FORGE-1 — The "~0% adoption tracker" root cause: ANSWERED — already fixed and deployed
**P0 (historical) · bug · fix commit `97428d311` (#151, 2026-07-06); current `ForgeAdoptionTracker.java:149-179`**
The old tracker marked ADOPTED only when the upstream re-delivered our own forged hash
(`onFollowed` short-circuit) — but ChainSync **never re-delivers a block the node already holds**:
a producer appends its forge locally and follows forward from its own tip, so peers deliver N+1,
N+2 built *on top of* our block, never N itself. `hashSeenOnNetwork` was ~never true and every
forge timed out to ORPHANED after 120 slots. The semantics were inverted: the network building
past your slot without re-delivering your hash is the *normal adopted* case. The #151 redesign
reads the verdict off bean's own local-canonical chain (`chainDb.atNumber(N)` hash-compare, gated
by grace + follow-liveness via `followTrackingNetwork`) — correct by construction, on master,
**and in the deployed bundle** `cardano-bean-d90de536f` (verified by ancestry). The
"tracker is known broken" team memory (2026-07-05) predates the fix — update it. Residual sharp
edges: FORGE-2 and FORGE-5.

### FORGE-2 — Koios false-ORPHANED is terminal; 120-slot settle window is inside indexer lag
**P1 · adoption/bug · `KoiosAdoptionOracle.java:53-63`, `ForgeAdoptionAuthoritative.java:87-91`, main `--settle-slots` default 120**
`interpret` maps a well-formed `[]` to ORPHANED, and any prior non-UNKNOWN verdict is **terminal**
("a settled block's fate never changes"). The only guard against Koios indexing lag is the
120-slot (~2 min) settle window. Koios lagging >2 min → a genuinely adopted block recorded
ORPHANED forever — under-reporting the exact win rate now used as ground truth.
**Fix:** raise the settle default well past worst-case lag (e.g. 1800 slots) and/or require two
consecutive `[]` answers ≥N minutes apart before ORPHANED becomes terminal (ADOPTED can stay
first-sight-terminal).

### FORGE-3 — `caughtUp` wall-clock backstop skips winnable slots on low-density nets
**P1 · adoption · `ForgeSyncGate.java:76, 553-557`, `ProducerWiring.java:402, 665-668`**
In OFF/MONITOR a slot is skipped `BEHIND_NETWORK` when the tip signal is stale (>90 s without any
ChainSync message — peers are silent in await-reply during a gap) **and**
`wallClockSlot − beanTipSlot > 90`. On Musashi (f=0.05, 70-180 s inter-block gaps documented in
the same file, `:257-259`) a leader slot landing >90 s into a normal gap satisfies both while bean
*is* at the true tip → winnable forge skipped. #177 fixed exactly this class for `TIP_TOO_STALE`
but left this backstop slot/wall-clock-based (the class doc admits the residual, `:34-40, 73-75`).
Greppable: `not leading slot …: bean tip … (net signal STALE)`.
**Fix:** gate the backstop on `behindNetworkByHeight` (the validated peer-height signal, as #177
did), or scale tolerance by the net's expected block interval (`max(90, c/f)`).

### FORGE-4 — #129 "cache HIT is proof of leadership" rests on an unenforced parameter-equality invariant
**P1 · latent bug · `ForgeLoop.java:715-731`, `ProducerWiring.java:1140-1151` vs `:1084-1096, 900-914`**
A schedule cache HIT skips the live `isLeader` re-check ("decided with the identical isLeader over
the SAME frozen σ + f"). But the provider is built from per-magic constants
(`EpochSchedule.forNetwork(network)`, `HeaderMonitor.MAINNET_ACTIVE_SLOT_COEFF`,
`randomnessStabilisationWindow(securityParam(magic))`) while the forge gets the genesis-derived
`forgeEpochs`/`forgeActiveSlotCoeff`/`forgeStabilityWindow`. The ":1132 MUST match exactly"
invariant is a comment, not code. Today the values coincide; but (a) `forNetwork(<unknown>)`
throws — this already wedged a from-genesis producer once (`EpochSchedule.java:54-58`); (b) a
devnet with genesis f ≠ 1/20 would elect with the wrong f and **KES-sign an invalid-leadership
block** (network reject, burned slot); (c) `securityParam(164)` falls to 2160 → stability window
172,800 > the 86,400-slot epoch, with only `FromGenesisEpochNonce` incidentally saving `etaReady`.
**Fix:** pass the three in-scope genesis-derived values into the provider; optionally keep the
~0.03 ms `isLeader` re-check on HIT as defense in depth.

### FORGE-5 — Tracker grace window (120 slots) is 1-2 blocks on leios; verdicts terminal, rollback a no-op
**P1 · adoption/robustness · `ForgeAdoptionTracker.java:91, 307, 327-347, 290-295`**
120 slots is ~6 blocks on preview/preprod but 1-2 on leios; a same-height fork battle can still be
live at resolution time, the verdict is first-writer-wins and never revisited (`rollbackTo` no-op)
— occasional inverted verdicts precisely on the worst-adoption net, making the KPI CSV disagree
with KleioScan.
**Fix:** resolve only after ≥B followed blocks past the forge slot (B≈10) or scale grace by 1/f;
or make verdicts provisional with one revision sweep.

### FORGE-6 — Single-`--target` producer path runs with every sync gate inert
**P1 (dormant) · robustness · `FullNodeMain.java:2171-2177`, consumed `ProducerWiring.java:623-641`**
The single-peer path passes `() -> Long.MIN_VALUE` for `networkTipSlot`/`observedAtMillis` →
`netFresh=true`, `following=false` (disables the #177 height floor and `tipTooStaleToForge`), fork
gates fail open, caught-up check fail-open. Deliberate for sole-producer devnets — but the same
wiring covers a real-network producer following one relay (the historical leios topology and the
forge-on-stale-tip orphan class #68/#137). Only `SinglePeerForkReorg` remains as a guard.
**Fix:** feed the tip signals from NodeFollower's observed RollForward tips (it already has them),
or log loudly at startup that the producer is running gate-open.

### FORGE-7 — Adoption KPI rows are lost across restarts and silent evictions
**P2 · telemetry gap · `ForgeAdoptionTracker.java:190, 357-361`, `ForgeAdoptionLedger.java:59, 240-244, 138-168`**
Pending forges live only in memory (caps 256/512, silent evict); the CSV row is written **only on
verdict**. A restart (deploys are frequent, lockstep) drops every pending forge — no row at all,
neither denominator nor numerator; a wedged follow evaporates an outage window's forges exactly
when adoption is worst.
**Fix:** write the led-slot row immediately with `adoption_status=pending`, finalize with a second
row (or rewrite) on verdict; the offline #152 pipeline already dedupes by hash.

### FORGE-8 — Non-spin slot sleep computed from a stale `now`
**P2 · latency · `ProducerService.java:1246-1249` vs `:1116` (spin branch does it right at `:1229-1235`)**
`sleepMs = between(now, nextBoundary)` uses the top-of-loop `now`; if the produce pass took W ms
the wake is at `boundary + W` (0-2 ms typical; 10-50 ms after a led slot). Deployed producers use
`--forge-spin-to-boundary` so production is unaffected; the default path (tests, devnets, anyone
dropping the flag) eats it. One-line fix: use a fresh `Instant.now()`.

### FORGE-9 — Preprod "−86,396 s" 24 h offset: root-caused, fixed, regression-pinned; mainnet rationale wrong
**Answered / P2 residue · `FullNodeMain.java:2965-2992`, `Regression_preprod_byron_slot_offset`**
Root cause: preprod's 86,400-slot Byron prefix (4 × 21,600 @ 20 s) vs a single linear 1 s
`SlotClock` anchored at the Shelley date — every computed slot one day early, all leader slots
skipped. Fixed by back-dating the anchor one day; regression pins it. **Residue:** the comment
claims mainnet's 208 Byron epochs are "too large to fold into a 1s anchor" — false; the identical
constant-offset trick works (`anchor = shelleyStart − 4,492,800 s`). As written a future mainnet
producer is silently disabled. Fold mainnet the same way (same regression pattern) before M6.

### FORGE-10 — Schedule emitter can print a false "σ=0 → 0 leader slots"
**P2 · telemetry · `LeadershipScheduleEmitter.java:195-205` vs the provider's disciplined defer at `LeadershipScheduleProvider.java:392-400`**
The provider correctly defers on a null σ ("never bake a transient σ=0 miss into a whole-epoch
skip"); the emitter coalesces an unavailable distribution to `Ratio.ZERO` with no settled gate —
and the `📅` log is the team's designated schedule source of truth (two mispredictions already).
**Fix:** mirror the provider — treat an empty distribution as defer/withhold, never σ=0.

### FORGE-11 — Epoch-boundary schedule cold window: minutes of worst-case announce latency
**P2 · adoption/latency · `ProducerService.java:1094-1263`, `LeadershipScheduleProvider.java:168-176, 279-320`**
Between an epoch boundary and schedule install, `leadersAt` is empty → `produceAll` runs σ-lookup
+ a serial VRF prove for every pool, every slot, on the forge thread (the pre-#75 7-20 ms lag),
plus the first-per-epoch σ aggregation (~58 ms). The build itself takes ~3-4 min.
**Fix:** pre-build the next epoch's schedule as soon as its η freezes (`etaReady` knows the freeze
point ~34,560 slots early on preview) instead of lazily on the first slot.

### FORGE-12 — Multi-peer path never feeds the tracker's `onFollowed` frontier
**P2 · gap · `NodeFollower.java:1080-1081` (single-peer feeds it) vs zero call sites in `MultiPeerFollower` (verified)**
The tracker's "network raced past us" signal is wired only on the fallback path; under the
production multi-peer follow, a wedge freezes `networkTipSlot`, pendings stay PENDING and are
eventually evicted with no verdict.
**Fix:** feed validated-but-not-adopted (slot, hash) pairs from MultiPeerFollower's candidate tips
into `onFollowed`; verdicts stay gated by the liveness check.

### FORGE-13 — Minor verified nits
**P2 ·** (a) adoption latency logged as `%ds` from `latencySlots` — only exact on 1 s-slot nets;
(b) `Pending.competing` also counts descendants of an adopted block (name overstates);
(c) `LeadershipSchedule.leadersAt` returns its internal array (documented read-only — wrap/clone,
length 0-2); (d) `RelayBlockPushFeed.awaitNext` returns internal array references — safe today,
fragile against the project's own defensive-copy rule; (e) opcert counter never sanity-checked at
load against the chain's last-seen counter (a stale counter is only discovered by network
rejection).

**Verified-good:** ForgeSyncGate cannot wedge shut (every sub-gate fails open on unknown inputs;
the from-genesis bootstrap deadlock and #68 frozen-max are fixed and pinned); #142
(MONITOR-weaker-than-OFF) fixed and pinned; `LateForgeSpinner` closes the publish⇄await race by
capturing the bus generation first; KES state is instance-confined, forward-only, zeroizing, with
boot/hourly/run-up expiry warnings; KES expiry on the forge side is fail-closed (correct). The
forge→announce ordering is: `addBlock` (notifyAll) → `PendingHeaderBuffer.publish` (#169
lock-free) → `RelayBlockPushFeed.offer` (#172), with all telemetry on a bounded async drain.

---

# C · Diffusion & serving (network-protocols, network-mux, node glue)

**Baseline (verified):** announce is event-driven end-to-end. `ChainSyncResponder` at tip sends
`MsgAwaitReply` and parks in `awaitNextHeader()`; `ChainDb.addBlock` bumps `tipVersion` +
`notifyAll()` before the settler runs and with no disk I/O; both production readers override the
25 ms poll default; a parked responder wakes and reads the forged header via the lock-free
buffer. Worst-case added latency ≈ monitor-wakeup herd (µs-ms) + one `send` per peer.

### DIFF-1 — Permanent MustReply wedge for any cursor the reader can't serve ("parked" ≠ following)
**P1 · bug/adoption · `ChainSyncResponder.java:146-205`, `WindowedChainReader.java:436-453, 497-516, 277-307`, gauge `RelayPeerRegistry.java:128-139`**
When `nextHeader(cursor)` is empty the responder parks in MustReply; it un-parks only when
`rollbackPoint(cursor)` is non-empty or a successor appears. Three cursor states make both empty
**forever**: (1) origin cursor on a non-archival window (`!holdsGenesis()` → empty; rollbackPoint
origin → empty); (2) cursor fell off the back of the window (`cursor.slot < anchor.slot` →
deliberately empty, but nothing ends the conversation); (3) the entire tail dropped by
`reanchorAhead` — the Javadoc says peers "must re-intersect rather than being stranded", but a
ChainSync client never re-intersects mid-protocol. MustReply has no protocol time limit; the peer
keeps KeepAliving so the 300 s reaper never fires. Result: warm peers counted in `💓 ext-parked=N`
that will never see a header, never fetch, and hold global + per-IP slots indefinitely — the exact
production symptom shape, and it poisons the gauge used to judge the relay.
**Fix:** distinguish "at tip" from "un-serveable": when `nextHeader` is empty AND the cursor is
not on our chain, end the responder (mux collapse forces an honest peer to reconnect and
re-intersect). Split the gauge into `parked-at-tip` vs `parked-unserveable`.

### DIFF-2 — Relay preflight counted as wire pulls: the relay-diffusion CSV is ~2× + phantoms
**P1 · telemetry bug · `ParkTrackingChainReader.java` (no `peekBlock` override — independently re-verified), `ChainReader.java:60-62`, `BlockFetchServer.java:151-175`, wiring `RelayService.java:275-282`**
`BlockFetchServer` preflights every body via `reader.peekBlock`. The relay's outermost decorator
`ParkTrackingChainReader` doesn't override `peekBlock`, so the interface default routes to
`block()` → `LoggingChainReader.block()` → `diffusion.onPull(...)`. Every served block is counted
twice; a range refused mid-preflight records pulls for blocks never sent. The
`int_pulls=544 / ext_pulls=0` CSV being used to steer the adoption work has inflated magnitudes
(ext=0 stays honest) and `first_pull_ms` can be a preflight timestamp. Producer paths are wired
correctly (LoggingChainReader outermost).
**Fix:** one-line `@Override peekBlock → delegate.peekBlock(point)`; add a decorator-forwarding
test.

### DIFF-3 — Public `ChainDbChainReader.nextHeader(ORIGIN)` serves the snapshot-base block as origin-successor
**P2 · protocol honesty · `ChainDbChainReader.java:144-152` vs the correct guard in `findIntersect:104-120`**
`findIntersect` refuses an origin intersect on a non-genesis store ("a chain with a broken
prevHash link"); `nextHeader` only guards the relay-backfill branch — the public path serves the
first retained block (the Mithril snapshot base) to an origin-cursor peer: an unlinkable header.
**Fix:** mirror the findIntersect guard, then resolve the resulting park via DIFF-1's
disconnect-on-unserveable.

### DIFF-4 / PERF-2 — Mux egress: whole-message lock hold = head-of-line blocking of announcements behind large body writes
**P1 · latency/allocation · `Mux.java:578-636, 222-235`**
`egressLock` is held across **all** SDUs of one message and the blocking socket write.
Interleaving SDUs of different mini-protocols is what the Ouroboros mux exists for (only
intra-protocol order matters; the reference mux schedules SDU-by-SDU round-robin). Here a ~90 KB
BlockFetch body to a slow-draining peer (zero TCP window; bounded only by the 60 s write watchdog)
delays the ChainSync RollForward announce **to that same peer** — the hot catch-up-and-near-tip
peer you most want announcing to. `synchronized` is barge-prone, so a tight `serveRange` loop can
keep re-winning the monitor over a waiting announce. Also per-SDU: a fresh 12 KB frame allocation
(fan-out of one 88 KB block to 20 peers ≈ 1.8 MB young-gen garbage) and a schedule/cancel pair on
the single global watchdog `ScheduledThreadPoolExecutor(1)` — a process-wide contention point.
**Fix:** release/re-acquire between SDUs (or per-protocol egress queues with round-robin, like the
reference); reuse a per-connection frame buffer; arm one watchdog per message, not per SDU.

### DIFF-5 — The `--target` duplex serve path misses the #169 forge fast path and all diffusion telemetry
**P2 (dormant fallback) · gap · `NodeFollower.java:556-563` vs the correct wiring at `FullNodeMain.java:2846-2862`**
The single-peer path builds `ChainDbChainReader(chainDb)` with `announceBuffer=null` (no
forge-time announce; falls back to the monitor wakeup #169 exists to bypass) and
`LoggingChainReader` with `DiffusionObserver.NOOP` (invisible in forge-diffusion CSVs). Note: the
leios producer now runs `--peers` (multi-peer) — this is a fallback-path gap, not the live leios
serve path as previously believed.
**Fix:** thread the shared announceBuffer/diffusion/consumers into NodeFollower's `N2nDuplex.start`.

### DIFF-6 / PERF-3 — BlockFetch preflight materializes every body, then serve reads it again
**P1 · io/allocation · `BlockFetchServer.java:143-186` (preflight `peekBlock` summing `body.get().length`) then `:130-139` re-reads**
2× disk reads + 2× full-body materializations per block per peer (and with PERF-4, each
materialization is itself two copies → ~4 body-sized allocations per served block before
encode/mux). On the relay, a header-only window entry makes the preflight synchronously
**network-refetch** every body in the range before the batch starts.
**Fix:** add `bodySize(Point)`/`hasBlock(Point)` to `ChainReader` (ImmutableDb has the offset
index; the window knows body presence), or cache preflighted bodies for the serve (bounded by the
existing 8 MB cap).

### DIFF-7 / PERF-10 — `MempoolTxProvider.announced` grows without bound per connection
**P1/P2 · leak · `MempoolTxProvider.java:71, 99-126`**
The announced-txid dedup set is never pruned; on long-lived producer↔relay duplexes (days) it
accumulates one 64-char String per tx ever announced — tens of MB/day at mainnet rates; a slow
leak on the 256 MB fly tier. Each round also rescans the whole snapshot with per-tx
`HEX.formatHex`.
**Fix:** retainAll against the current snapshot ids each round (a retained id only prevents
re-announcing a re-admitted tx — the rare case), or bounded LRU keyed by a fixed-size wrapper.

### DIFF-8 — `PeerSharingClient.requestPeers` has no response deadline
**P2 · robustness · `PeerSharingClient.java:42-49`; contrast `KeepAliveClient.java:36, 100-114` which grew the bounded receive for exactly this (#103)**
A peer that keeps the bearer chatty but never answers `MsgShareRequest` pins the requesting
thread forever. `RelayBootstrapDialer` isolates it (leaks one thread per such peer);
`PeerSelectionLoop.submitPeerShare` has `MAX_PEER_SHARE_IN_FLIGHT=1` decremented only on
completion — **one hung share request permanently disables peer-share discovery for that loop**.
**Fix:** use the existing bounded `channel.receive(decoder, timeoutNanos)` overload.

### DIFF-9 — `MsgNoBlocks` returned for ranges we hold (cap exceeded) — indistinguishable from "don't have"
**P2 · gap · `BlockFetchServer.java:163-181`**
Ranges > 4096 blocks or > 8 MB surface as `noBlocks()`; per spec that means "not on our chain" —
a bulk syncer marks us as not having blocks we hold. Honest ouroboros clients stay within ~1-1.5
MB so it mostly bites non-standard syncers, but it silently converts "split your request" into "I
don't have it". At minimum log the two cases distinctly.

### DIFF-10 — Minor cleanups
**P2 ·** (a) `TxSubmission2Server.java:58-59,106-108,133`: the `outstanding` deque is written and
polled but never read for decisions — dead state; (b) `MuxConnectionManager.java:56-70`: redundant
`mux.start()` no-op; more substantively the negotiated `peerSharing` flag from
`HandshakeResult.Accepted` is discarded while `MuxPeerConnection.isPeerSharingCapable()` defaults
`true` — the loop can ask a non-consenting peer, which resets the whole connection (the class the
code itself warns about); (c) TxSubmission2 server is documented non-pipelined — one
mempool-admission round-trip per 10 txids, a known ceiling on inbound tx ingestion.

**Verified-good:** handshake version pick, query-probe, refusal recording; PeerSharing serve/cap/
address filtering (CGNAT, fly-6PN ULA, ephemeral-port gates #156); RelayServer accept path
(10 s handshake timeout, 300 s steady-state, global 256 + per-IP 32 with IPv6 /64 keying, single
release of slots in `finally`); mux ingress caps per protocol from upstream values, pre-length SDU
bound check, reassembly bound with teardown, write watchdog; SDU timestamp per wire spec;
TxSubmission2 ack/req windows + FIFO + anti-spoof txid/size binding (FAD-13) both directions;
no silent responder-loop deaths (violations counted via `ProtocolViolationLog`).

---

# D · Relay (node/relay package + cloud/relay-fly)

**Invariant check (all four hold; one un-mechanized):** the never-`rollbackTo(ORIGIN)`-on-shared-
window rule is enforced by branch structure at the exactly-3 production call sites
(`N2nFollowEngine.java:187, 239, 257` — egress-only / positioning-only paths);
IntersectNotFound + non-empty shared window → SKIP (`:152-183`); live RollBackward → DROP
(`:360-376`); bounded positioning roll kept (`:384-395`). But `WindowedChainReader.rollbackTo`
(`:314`) will happily wipe for any future caller — see RELAY-16.

### RELAY-1 — Egress re-anchor serves an EMPTY window and strands parked downstream peers (fleet-propagating)
**P1 · adoption/bug · `N2nFollowEngine.java:226-242`, `WindowedChainReader.java:314-337, 436-453, 497-516` — independently re-verified**
When the resolved resume sits > `EGRESS_REANCHOR_DEPTH` (32) below the producer tip (or an
ORIGIN-resume > `maxHeaders`), the egress does `sink.rollbackTo(Point.ORIGIN)` — clearing headers
**and bodies** — then `findIntersect(tip)`, and **nothing installs the tip block**: the first
entry appears only on the producer's *next* RollForward. Until then `tip()`=ORIGIN,
`findIntersect`=empty, `holdsGenesis()`=false. Consequences: (a) probe `carriesOurChain=false`,
`relayTipSlot=-1` for the whole gap — minutes on sparse leios after every churny reconnect, and
the FAD-11 producer health gate reads unhealthy exactly then; (b) every downstream peer parked at
the old tip is permanently stranded (cursor no longer in `byHash`; `rollbackPoint` empty because
the new anchor is *above* the cursor) — DIFF-1's wedge, triggered at scale; (c) siblings hit
IntersectNotFound + higher tip → `reanchorAhead` clears **their** windows too — the fleet's served
history collapses to the post-wipe suffix. The sharpest surviving mechanism for "carries=false /
downstream pulls ≈ 0 while producer uploads are high".
**Fix:** after the re-anchor intersect, immediately BlockFetch the producer tip and `addBlock` it
before entering the loop; prefer `rollbackTo(found.point())` + extend over a full ORIGIN wipe when
only the depth, not the chain, was the problem.

### RELAY-2 — SW-1b directed recovery follow is unguarded and pins `reanchorInFlight`
**P1 · gap/robustness · `RelaySwarm.java:168-200` vs the guarded normal path at `:256-303`**
`reanchorToLeader` runs `followOnce` with **no** `SwarmFollowStallGuard` (unlike every normal
attempt) and holds `reanchorInFlight=true` for the follow's entire life. If the recovery follow
wedges keepalive-alive (the exact class SW-1L/#175 was built for), it never returns and every
subsequent watchdog tick bails at the CAS — the machine is frozen stale with its only
self-recovery lever disabled; only `fly machine restart` recovers. This is the residual of the
"bootstrap-race freeze". Secondary: a healthy recovery follow parks at the leader tip forever,
duplicating the reconciled follower.
**Fix:** same guard as the normal path + bounded lifetime (return once within
`LAG_MARGIN_BLOCKS` of the leader).

### RELAY-3 — A follow session whose appends stop linking silently fetches-and-drops forever
**P1 · bug/adoption · `N2nFollowEngine.java:486-489, 341-347, 318-327`, `WindowedChainReader.java:200-202`**
`if (sink.addBlock(block)) added++;` — false is never acted on (same for `addHeader`; a false
`reanchorAhead` just clears the flag and continues). With multiple concurrent writers on the
shared window, a session whose cursor fell beside the window tip keeps consuming RollForwards,
BlockFetching every body, and dropping all of them — zero logging, `received` advancing as if
healthy. The #155 watchdog samples the **shared** window tip (`RelayUpstreamListener.java:474`),
so any other writer keeping the tip moving hides the zombie — which also holds the **single**
admission permit (`DEFAULT_MAX_ACTIVE_UPSTREAM_CONNECTIONS = 1`, `:82`), locking the producer's
re-dials out (`admission.tryAcquire()` fail → instant close, `:312-318`). Matches the leios
signature: producer egress counters high, relay not carrying.
**Fix:** count consecutive non-landing appends per session; after a small threshold re-run the
intersect or return (shell reconnects). Optionally make the #155 watchdog track the session's own
landed-block count.

### RELAY-4 — A stale relay-auth cert crash-loops the whole producer
**P1 · robustness · `FullNodeMain.java:231-233`, `RelayAuthCert.java:136-139`**
`RelayAuthCert.decode` throws out of `startRelayClients` on a v1/garbage cert — killing forging,
N2C, everything; the supervisor crash-loops it (the documented lockstep-deploy footgun). The cert
gates only relay egress.
**Fix:** catch per-relay, emit the 🔐 ALARM, skip that egress, keep the node up. (Relay side
already rejects-and-continues. Minor: the producer prints "connected … serving our chain" before
the auth verdict, `RelayUpstreamClient.java:265-266`.)

### RELAY-5 — Swarm discovery crosses fly process groups: half the fleet permanently dialed-and-refused
**P2 · performance · `SwarmPeers.java:113-119` (`<app>.internal`), `RelaySwarm.java:63` (3 s retry), `SwarmBodyFetcher.java:94-108`, fly.toml `[processes]`**
`<app>.internal` resolves **both** process groups; leios dials `relays`-group machines on :3003
(nothing listens) and vice versa — a permanent refused-dial loop (every 3 s per net per dead host)
plus body-fetch fan-out threads at hosts that can never answer.
**Fix:** resolve `<group>.process.<app>.internal` from `FLY_PROCESS_GROUP`, fall back app-wide.

### RELAY-6 — SW-1L 90 s deadline < leios inter-block gap: guaranteed steady-state teardown churn
**P2 · calibration · `RelaySwarm.java:101` ("generously above the network block interval" — not on magic-164), ingress 180 s at `RelayUpstreamListener.java:103`**
Tip observations only arrive on intersect/roll-forward; on magic-164 (~100-600 s gaps) every swarm
follow is torn down and re-dialed every ~90-105 s by design, discarding gossip freshness each
time. The ingress 180 s deadline can likewise false-fire on the quietest stretches (cheap — no
wipe).
**Fix:** scale deadlines per network, or refresh the observed tip on keepalive-answered heartbeats
(e.g. re-observe on `AwaitReply`).

### RELAY-7 — Single admission permit: a live-but-useless producer session locks out re-dials
**P2 · robustness · `RelayUpstreamListener.java:82, 312-318, 522-534`**
A keepalive-alive/carry-frozen session holds the sole permit; a re-dialing producer is instantly
closed until the slowest watchdog (180 s) fires.
**Fix:** newest-wins — a newly **authenticated** dial-in preempts the existing session (the dialer
just re-proved it is the producer).

### RELAY-8 — Auth has replay protection but no channel binding
**P2 · security note · `RelayAuth.java:187-226`**
The signature covers `DOMAIN ‖ magic ‖ nonce` only — an on-path attacker can proxy the challenge
to the real producer and then inject its own bytes on the plaintext mux (diffusion DoS; peers
still validate headers). Low practical risk, consistent with the design note; record it. Future:
transcript hash / MAC key from the response, or a private overlay.

### RELAY-9 — leios :3003 has no proxy_proto → ext/int gauge blind on the adoption-critical net
**P2 · ops/telemetry · `cloud/relay-fly/fly.toml:190-201`, `entrypoint-leios-relay.sh`, `RelayPeerRegistry.java:217-219`**
External magic-164 peers arrive from `fdaa:` sources and are classified as swarm siblings —
`ext=0`/`ext-parked=0` on leios is an artifact. Enable `handlers=["proxy_proto"]` on 3003 **and**
`proxy-proto` in the leios net spec in the same deploy (lockstep already documented for
3001/3002).

### RELAY-10 — Reuse: still-open dedup items + two the plan missed
**P2 · reuse ·** Verified still open from `lode/plan/relay-follow-dedup.md`: #1 NodeFollower fork,
#2 SentryFollower, #3 VersionGate (idiom hand-rolled 4×), #5 residual (`FromGenesisSync`
hand-rolls keepalive). #4 is **partly obsolete** — the two `entriesFrom` have diverged
(txid-dedup+validation-gated vs positional paging); update the doc. Missed by the plan:
(a) `RelayUpstreamListener.sourceCapKey/tryAcquireSource/releaseSource` (`:537-569`) duplicates
`RelayServer.ipCapKey/tryAcquireIp/releaseIp` (`RelayServer.java:710-750`) — the same IPv6 /64
cap logic maintained twice; (b) `RelaySwarm.reanchorToLeader` re-wires `startFollower` minus the
guard — RELAY-2 is a direct consequence of that fork.

### RELAY-11 — Raw NUL byte committed inside a TipWavefront string literal → file is "binary" to grep/rg
**P2 · tooling hazard · `TipWavefront.java` (~0x14d7, introduced `f6e7cb27d`)**
`net() + "␀" + hash8()` contains a literal 0x00, so ripgrep silently skips the file — searches
over the relay package miss it (this review's tooling hit it). Replace with `"[NUL]"` or a
printable separator.

### RELAY-12 / PERF-7 — Window body I/O under the instance monitor serializes follow, announce, and all fan-out
**P1 · concurrency/io · `WindowedChainReader.java:199-224, 456-494`, `DiskBodyStore.java:47-53, 132-148`**
`addBlock` writes the body to disk under the monitor and **before** the tip bump; `block()` reads
under the same monitor. Every peer's body read serializes against every other's, against
`nextHeader`/`tip()` for all parked responders, and against ingest — the tip-advance/announce can
stall behind a cold pread; N-peer fan-out of one block is fully serialized. DiskBodyStore's
javadoc claims this is "the same shape ChainDb uses" — it is not: ChainDb deliberately reads
settled blocks **outside** the monitor (STOR-6, `ChainDb.java:611-623`).
**Fix:** resolve the index entry under the monitor, do the positional pread outside (FileChannel
positional reads are thread-safe), re-validate after — the ChainDb shape. Move `bodies.put` after
`bumpTip()` or out of the monitor.

### RELAY-13 — Outbound peering never retires dead dialled peers; the 20-slot cap fills permanently
**P2 · leak · `RelayBootstrapDialer.java:157-169, 305-324, 423-430`**
A discovered peer that goes permanently unreachable keeps an immortal 15 s dial loop and its cap
slot forever; after churn the dialled set is 20 dead peers and discovery stops expanding —
directly against the #110 "peer the real Musashi SPOs" lever.
**Fix:** evict non-bootstrap peers after N consecutive dial failures.

### RELAY-14 — Misc verified nits
**P2 ·** `SwarmTipGossip.forget` is dead code (departed siblings linger to TTL) — call it from the
membership check or delete; `RelayUpstreamClient.serve` started with `running=() -> true`
(unstoppable except by process exit); `RelayHeartbeat` `parked` via slot regression reports hugely
negative Δ after a RELAY-1 wipe (scrapers should key on `stale`); `SwarmConnectionPool.byHost`
never removes departed hosts (bounded small); `entrypoint-leios.sh` (superseded follower) still
ships in the image with a default-host-only guard.

### RELAY-15 — Multi-network isolation: verified clean
Per-service window/bodies/tx/registry/heartbeat/listener; only deliberate shared state
(`SwarmPeers` volatile snapshot; `ProtocolViolationLog.shared()`). Port uniqueness enforced at
parse. No mutable statics in the package. Port map consistent everywhere (3001/4001, 3002/4002,
3003/4003; preview k=432). `auto_stop_machines="off"` ✓; 256 MB + `JVM_XMX=160m` + SerialGC +
jemalloc + ExitOnOOM consistent ✓; scale.sh spreads all groups ✓.

### RELAY-16 — The shared-window ORIGIN invariant is convention, not mechanism
**P2 · hardening · `WindowedChainReader.java:314-324`**
The #33 invariant lives in the engine's branch structure; the window cannot tell a producer feed
from a swarm follower — one refactor away from re-introducing the wipe cascade.
**Fix:** a `rollbackAuthority` handle issued once to the egress/ingress owner, required by
`rollbackTo(ORIGIN)`; swarm writers get a throwing handle + a unit test.

---

# E · Sentry (edge modules + fly deploy)

### SENTRY-1 — Uploader acks past skipped records: silent, permanent data loss under backlog
**P1 (near-P0) · bug · `HttpEventUploader.java:77-94, 114-115`, `Spool.java:172-191, 194-215` — independently re-verified**
The byte-capped drain visits every unacked record and adds only those that fit the **remaining**
budget, advancing `maxRawSeq` per fitted record; `replayUnacked` never stops at a skipped record,
and `Spool.ackThrough` is contiguous. A large record that doesn't fit is skipped, a later smaller
one advances the seq past it, and on the 200 the skipped record's segment is reclaimed — **never
shipped, permanently lost, no counter, no log**. Triggers exactly when the backlog exceeds one
16 MiB batch — the ingest-outage durability scenario the spool exists for. `LocalDirUploader` is
immune; no test covers the partial-budget case.
**Fix:** stop accumulating at the first record that does not fit (a `full` flag), so `maxSeq` only
ever reflects a contiguous shipped prefix. Add the missing test.

### SENTRY-2 — A bloom false positive loses a body fleet-wide (the authoritative claim is bypassed)
**P2 · robustness · `CapturePolicy.java:87-89`, `KnownSet.java:40-43`, `BloomFilter.java:66-78`**
GLOBAL_DEDUP gates the *fetch* on `!known.mightContain(...)` — an FP means the body is never
fetched → never claimed → never uploaded; and since all sentries share one per-network bloom
generation, the FP is fleet-wide. At the design point (1 Mi bits, k=7, ~100k ids) that is ~1% of
unique bodies, rising as the bloom fills between generation rolls. The class Javadoc ("the claim
RPC stays authoritative") is misleading — the claim is bypassed at the FP.
**Fix:** document the bounded loss; have a small deterministic fraction of bloom-hits still
proceed to `claim`; ensure the coordinator rolls generations before saturation.

### SENTRY-3 — MemoryGovernor sheds only outbound; the inbound capture path is un-governed
**P2 · gap · `SentryAgent.java:329-336`, `SentryInbound.java:79` → default `MAX_CONNECTIONS=256`**
Inbound (the sole mempool source in production) is bounded only by the static 256/32 caps and
cannot be shed under RSS pressure — the OOM-precursor class the governor was built for, on the
uncovered half of a 64 MiB-heap microVM.
**Fix:** feed the inbound cap into the governor, or construct `SentryInbound` with a
tier-appropriate cap far below 256.

### SENTRY-4 — `PeerPool.known` grows unbounded (legacy path)
**P2 (dormant) · leak · `PeerPool.java:73-79`**
`known` retains every address ever queued (the "capped backlog" Javadoc covers only `queue`).
Dormant in production (`outbound.peerselection=true` bypasses PeerPool) — one more reason to
retire the legacy path (REUSE-2).

### SENTRY-5 — Missing HMAC secret silently falls back to a publicly-known literal
**P2 · security fail-open · `SentryConfig.java:162-163`, `cloud/sentry-fly/entrypoint.sh:99`**
If `SENTRY_HMAC_SECRET` is unset the agent uses `"bean-sentry-default-secret"` — peer-id
anonymization defeated fleet-wide, silently.
**Fix:** fail closed (or refuse to publish peer events) when the secret is the default/unset
outside a dev profile.

### SENTRY-6 / REUSE-2 — Two complete capture stacks alive; ~120-180 lines verbatim-duplicated
**P1 · reuse · `SentryFollower.java:410-538` ≡ `CapturePeerConnection.java:231-350` ("lifted from SentryFollower"); toggle `SentryConfig.java:205` (default `false`); both constructed unconditionally `SentryAgent.java:156-226`**
The deployed fleet runs the *legacy* path while the peerselection stack (~820 lines) is flag-off
shadow code; every capture-semantics change (e.g. the #173 Dijkstra header fields) must land twice
or fleet behavior silently forks on a config property. When `peerselection=true`, the agent still
constructs the full legacy stack it never starts (dead per-network allocation).
**Fix:** (1) extract the six capture methods into one `CaptureFollow` collaborator now — kills the
divergence before the cutover; (2) finish the staged cutover after fleet soak; (3) delete
`SentryFollower` + `PeerPool` + 6 test files.

### SENTRY-7 — Seeds resolved once at construction; no DNS re-resolution
**P2 · gap · `SentryAgent.java:262-283`, `PeerSelectionOutbound.java:202-215`**
A long-running sentry pins startup-time IPs; if backbone DNS rotates and PeerSharing yields
nothing, the follow set cannot recover without a restart (masked today by frequent restarts).
**Fix:** periodic re-resolution offering new addresses to the pool/roots.

### SENTRY-8 — Spool drain reads whole segments; up to ~half the 64 MiB heap transient
**P2 · memory · `Spool.java:172-191` (`Files.readAllBytes` per segment), 16 MiB segment + 16 MiB batch defaults**
A partially-acked segment is also re-read in full every cycle (I/O amplification). Mitigated in
the prod global-dedup path (bodies bypass the raw spool).
**Fix:** stream one framed record at a time via positional reads (as `CborEventLog.replayFrom`
already does); size segment/batch to the heap tier.

### SENTRY-9 — Malformed header CBOR tears down the connection (tx path is decode-tolerant, header path isn't)
**P2 · robustness · `SentryFollower.java:424`, `CapturePeerConnection.java:248`, `BlockHeader.java:165-196`**
Unknown *eras* are handled via the unparsed sentinel, but genuinely malformed header CBOR throws
out of `followChain` → full reconnect per bad header (bounded by `MAX_CONSECUTIVE_FAILURES=5`).
Asymmetric with the exhaustively tolerant tx path; drops in-flight capture.
**Fix:** try/catch per header, emit an undecodable-header event, continue.

### SENTRY-10 — Trusted-coordinator blast radius: unbounded response buffering; verbatim presigned PUT
**P2 · hardening · `HttpCoordinatorClient.java:71, 107-113`**
`fetchBloom`/`claim` buffer the whole response with no size cap (`BloomFilter.fromBytes` allocates
from a wire-supplied m); `putBody` PUTs to whatever URL the coordinator returned. Coordinator is
first-party/bearer-authenticated — cap responses (~few hundred KB) and constrain `putUrl` origin
anyway.

### SENTRY-11 — Minor
**P2 ·** `BodyCaptureCoordinator.submit` clones ~90 KB bodies before the drop-oldest capacity
check (`:111-123`); the ack file is renamed atomically but never fsynced (benign — at-least-once,
event_id dedupe); `LocalDirUploader` can duplicate event lines if the raw write throws (demo path).

**Verified-good:** malformed peer tx CBOR cannot kill capture (all decode paths caught; capture
deliberately opts out of returned-tx binding to record spoofed bodies); inbound reuses the
hardened RelayServer (slow-loris, caps, pre-length SDU bounds); the claim/upload protocol has no
reservation-loss race (failed PUT → bloom not folded → re-offered; pinned by three tests); spool
crash safety is real (framed CRC, torn-tail truncation, atomic ack, tests); secrets off-argv
(0600 properties file); MemoryGovernor can't shed to 0 or flap (floor clamp + hysteresis 62/56%);
uploader is idempotent at-least-once (acks only after 200; event_id UUID dedupes re-ships).

---

# F · Performance & memory (cross-cutting)

*(DIFF-4/PERF-2 mux egress, DIFF-6/PERF-3 preflight double-read, RELAY-12/PERF-7 window monitor
I/O, DIFF-7/PERF-10 announced-set leak are listed in their surface sections above.)*

### PERF-1 — NodeFollower waits a full extra RTT before fetching each block at tip
**P1 (dormant fallback; was reported P0 before path inventory) · latency · `NodeFollower.java:762-835`, constants `:1285, 1295` — independently re-verified**
At tip a RollForward is buffered and fetched only when the **next** reply (AwaitReply) returns:
there is no flush-on-caught-up check (`flushBatch` fires on `batch.size() >= 32`, on AwaitReply,
or on an unparsed header). The comment ":1282 a partial run is flushed immediately (no added
latency)" is not what the code does. Every block adopted at tip pays +1 RTT (50-250 ms to a fly
anycast). Dormant: all three producers run MultiPeerFollower, which already solves this
(`reachedPeerTip` flush, `MultiPeerFollower.java:2561-2565`) — but this is the documented
fallback, and relay-only followers using NodeFollower pay it.
**Fix:** flush immediately after a RollForward when `header.slot() >= tip's slot` (mirror
MultiPeerFollower).

### PERF-4/5 — The block byte-copy pipeline: every read and every append clones the full block redundantly
**P1 · allocation/gc · `ImmutableDb.java:65-71, 313-326`, `Segment.java:248-267`, `ChainDb.java:83-91, 187-193`**
`Segment.read` allocates fresh arrays from disk; `StoredBlock`'s compact ctor then clones hash,
header, and body **again** — every settled read pays a redundant full-body copy. On append,
`ChainDb.Block`'s compact ctor clones all arrays, then `addBlock` constructs a `StoredBlock` that
clones them again — **inside the synchronized `addBlock`** whose `notifyAll` is the announce.
Combined with the preflight double-read, one settled block served to one peer ≈ 4 body
allocations + 4 preads before mux framing — the dominant steady young-gen feeder behind the leios
GC tail (compounded by the G1 shrink tuning in `bean-node.sh:20-26`: uncommitted pages re-faulted
on each burst).
**Fix:** a documented "owned-array borrow" convention: private non-cloning constructor paths for
arrays the caller hands off / freshly read from disk; keep clones only at true trust boundaries.

### PERF-6 — `ChainDb.next`/`findIntersect` materialize whole blocks (body from disk) to learn a blockNo
**P1 · io/latency · `ChainDb.java:657-668, 703-712`; the index-only answer exists at `ImmutableDb.blockNo` (`:191-194`, unused here)**
Serving one catch-up header costs two full block materializations (parent + successor); every peer
(re)connect's findIntersect costs up to 16 full block reads. Multiply by peers on the fan-out.
**Fix:** resolve cursors via `recentByHash`/`immutable.blockNo(hash)`; materialize only the
successor; compare blockNos from the index in findIntersect.

### PERF-8 — Mempool global monitor: per-adopted-block full re-validation + O(n) removes + full-copy snapshots
**P1 · latency/allocation · `Mempool.java:769-835, 888-906, 909-911`; called per block `NodeFollower.java:1188-1200`**
Per adopted block the follow thread runs a full `revalidate()` (copies admittedAtSlot/localOrigin/
accepted, re-runs full phase-1 per held tx) under the one monitor that also gates all
TxSubmission2 providers, inbound consumers, and N2C admission; `remove` is an O(n) list remove per
confirmed txid; `snapshot()` is a full copy per RequestTxIds round per peer. During 32-block
catch-up batches this runs 32× serially; a per-block CPU/alloc spike on the shared 8-core box.
**Fix:** id-keyed `LinkedHashMap` (O(1) removes, ordered); incremental revalidation (only txs
whose inputs intersect the block's spent set); immutable snapshot cached per changeVersion.

### PERF-9 — `MuxChannel.buf` ratchets to the largest-ever message and never shrinks
**P1 · gc · `MuxChannel.java:94, 440-479`; BlockFetch cap 23 MB (`:71`)**
A catch-up burst ratchets the channel buffer to multi-MB for the connection's lifetime; at -Xmx3g
G1 these are humongous allocations — old-gen fragmentation + mixed-collection pressure (GC-tail
food on the leios box). Also `compact()` memcpys the remaining window whenever `readPos ≥ 64K`
with a backlog.
**Fix:** shrink to a baseline in `compact()` when empty and above a threshold; or reassemble large
messages into chunked segments.

### PERF-11 — Hex-string map keys allocated on every hot-path hash lookup
**P1 (aggregate) · allocation · `ChainDb.java:846-850`, `ImmutableDb.java:186-207`, `DiskBodyStore.java:122,133`, `DiffusionTracker.java:330-346`, Mempool throughout**
`HEX.formatHex(hash)` per lookup — a 64-char String per adopted block (several), per served
header/body per peer (2-4), per mempool op per tx. One of the steadiest small-allocation streams
in the process.
**Fix:** a `HashKey` record over `byte[]` with cached `Arrays.hashCode`; hex only for logs.

### PERF-12..17 — Second tier (P2)
- **PERF-12** `MuxChannel.java:185-208, 275-285`: CBOR decode runs under the channel lock; the mux
  ingress `deliver` blocks behind it — all other channels on the connection (ChainSync headers!)
  receive nothing while a large body decodes. Locate/copy under the lock, decode outside.
- **PERF-13** `PendingHeaderBuffer.java:110-113`: `blockAt` clones the whole block per BlockFetch
  hit — N peers pulling the just-forged block = N full-body copies at the most latency-critical
  instant. Borrow contract or read-only view.
- **PERF-14** `NodeFollower.java:1050-1052`: `System.out.printf` per adopted block on the follow
  thread (the forge path moved the identical pattern off-thread in #141) — route through the async
  drain.
- **PERF-15** `ChainDb.java:193-198`: followed blocks wake all parked responders via the monitor
  herd; the #169 fast path covers only forged blocks. Publish followed blocks through the same
  buffer (relay-carry benefits), or a dedicated Condition.
- **PERF-16** `MultiPeerFollower.java:378-396`: up to 4 s `selectionMonitor` hold across the reorg
  body fetch (mitigated: forge gate reads volatile caches) — fetch outside, re-validate, switch.
- **PERF-17** `ChainReader.java:118-149`: the 25 ms poll default is correctly overridden by both
  production readers — add a decorator-forwarding test so a future decorator can't silently
  reintroduce it (same test covers DIFF-2's class).

**Verified-good:** announce ⊥ settle (append returns before any disk write; 1 s coalesced fsync
off-path); bounded non-blocking telemetry; `TipEvents` lock/Condition with generation counter (no
lost wakeups, no pinning); dedicated platform forge thread; leader-VRF cache + KES pre-warm
off-path; connection caps; long-lived shared Arenas for mmaps; capped DiffusionTracker maps.

---

# G · Code reuse, structure & style

### REUSE-1 — One ChainSync driver loop, three production copies (+3 simplified)
**P1 ·** Canonical: `follow/N2nFollowEngine.java` (503) + FollowSink/Policy/Session/Dial. Fork A:
`NodeFollower.java` (1650; loop `:741-883`, own flushBatch, **8 telescoping `follow()` overloads**
at `:137-449`). Fork B: `MultiPeerFollower.java` (3295) + `ChainSyncPipeline` (whose own javadoc
admits it re-ports NodeFollower's window). Minor copies: sentry ×2 (see SENTRY-6),
`LeiosFollowMain.followRbChain:231-280`. The correctness-critical mechanics — intersect ladder,
AwaitReply-stays-in-flight accounting, rollback-vs-positioning discrimination, batched fetch,
reconnect — exist 3× at full fidelity; constants agree only because humans kept them in sync;
protocol fixes (Dijkstra era gates, #177) had to be re-audited per copy.
**Plan (incremental):** (1) make `ChainSyncPipeline` (pure, pinned by tests) the single
pipeline-accounting core inside the engine; (2) execute the dedup doc's owner-gated Phase 4
(`ChainDbFollowSink` + resume strategy on FollowPolicy) behind the synthetic-soak gate, deleting
NodeFollower's inline loop; (3) collapse the 8 overloads into one params record first
(mechanical); (4) share the intersect-ladder builder with MultiPeerFollower; (5) rebase
LeiosFollowMain on `FollowSession.followOnce`.

### REUSE-3 — FullNodeMain: a 2,233-line `main()`
**P1 ·** CLI parsing is already separated (`NodeConfig.parse`, 48 flags → ~44-component record),
but everything after parse is one sequential wiring method (`main()` spans `:365-~2598`, plus
`followMultiPeer` ~350 lines); locals flow ~2,000 lines; leios/producer/relay sub-graphs
interleaved with comments as the only structure. Unreviewable diffs, untestable wiring, the top
merge-conflict site.
**Plan:** extract cohesive wiring builders each taking `(NodeConfig, built-parts)` and returning a
record: `StorageWiring`, `DiffusionWiring`, `RelayClientWiring` (promote `startRelayClients`),
`N2cWiring`, `LeiosWiring`, `FollowWiring`. `ProducerWiring` already proves the pattern. `main()`
becomes ~50 lines; each builder gets its own test.

### REUSE-4 — MultiPeerFollower is a god class with a mutable wiring surface
**P1 ·** One file: PeerSession seam + 5 overloaded `tcpFactory`, pipelining, reconcile/churn/
governor, warm/hot sets, per-peer consume, fork-choice dispatch, two inline watchdogs, nonce
snapshots, tip tracking — plus **9 post-construction setters** (`setLiveEpochNonce…setPeerRank`)
directly against the immutability style; 47 null checks track the partial initialization.
**Plan:** (1) group the setters into a `MultiPeerConfig` record at construction; (2) split along
the already-static seams: `PeerSessionFactory`, `FollowReconciler` (Delta/shadowDecision/
governorTrim are already static), `PeerFollowTask`; (3) only then attempt the REUSE-1 migration.
Splitting also makes FOLLOW-1/2/3/5's races visible.

### REUSE-5 — Telemetry CSV plumbing: one pattern, ≥4 verbatim copies, 12+ surfaces
**P2 ·** The "header-if-missing, append, swallow-to-stderr" appender exists 4× verbatim
(`ProducerService.appendCsv:469` shared across its **7** CSVs each with its own static lock;
`ForgeAdoptionLedger:229-236`; `RelayDiffusionRecorder:317-324`; `DiffusionTracker:648-670`); the
by-name column reader `indexOf` 3× verbatim (ForgeMetricsCsv/ForgeOutcomesCsv/
AuthoritativeVerdictCsv). ProducerService is ~60% telemetry wearing a "Service" name.
**Plan:** `telemetry/CsvAppender` + `CsvColumns` + keep `MetricsCsvPath`; split ProducerService
into telemetry vs service. Cheap, zero risk, removes 7 static locks.

### REUSE-6 — Watchdog family: 7 classes, 3 re-implementations of "frozen past deadline"
**P2 ·** Composition is actually decent (SwarmFollowStallGuard, SwarmBackhaulWatchdog,
RelayProducerHealthGate all compose CarryStallDetector ✓). Residual: the pure judgement written 3×
with **divergent reset semantics** (CarryStallDetector does NOT restart the window on fire;
FollowStallWatchdog does, `:68`) — exactly what gets copied wrongly into watchdog #8.
**Plan:** one `ProgressDeadline` core with explicit `FirePolicy {ONCE, RESTART_WINDOW}`; retrofit
FollowStallWatchdog + PeerHealthMonitor; keep the domain wrappers (they carry the RCA javadoc).

### REUSE-7 — Dial+handshake bring-up hand-rolled at ~15 sites
**P2 ·** 15 production files construct TCP→Mux→`HandshakeClient.propose`→version-check→timeout-flip
by hand (FollowSession and MuxConnectionManager exist as shells but most sites predate them).
Timeout/diffusion-mode fixes don't propagate (the ~30 s RST-on-unnegotiated-PeerSharing class was
fixed per-site).
**Plan:** `N2nDialer.dial(host, port, magic, DialPolicy{connectTimeout, handshakeTimeout,
steadyReadTimeout, initiatorAndResponder, peerSharing})` in network-protocols; migrate
opportunistically starting with sentry + relay probes.

### REUSE-8 — Three peer-selection/scoring stacks
**P2 ·** Canonical `network-protocols/peerselection/` (4,117 lines, 28 files — the sentry drives
it correctly: the intended reuse, working); transitional `node-app/p2p/` shadow-governor dual-run
(2,408 lines) duplicating target/churn decisions while `MultiPeerFollower.reconcile` stays the
actor; genesis-sync scoreboard (justified — bulk-fetch semantics differ).
**Plan:** finish the shadow→active governor cutover (the decision plumbing already exists in
MultiPeerFollower) and delete shadow-diff mode; document peerselection/ as the only policy home.

### REUSE-9 — Append-only offset-indexed stores: three deliberate pattern-forks + the spool
**P2 (when next touched) ·** ImmutableDb (592), DiskBodyStore (266, no fsync, reorg-aware),
EbTxStore (316, CRC+fsync) — each javadoc-documented as pattern-reuse with genuinely different
contracts; defensible, but segment-lifecycle bugs (torn tail, unlink-while-reading) must be fixed
per store. Factor a `SegmentedAppendStore` primitive opportunistically; ImmutableDb last (gated).

### REUSE-10 — `awaitChange`/version-gate idiom hand-rolled 4×
**P2 ·** ChainDb, WindowedChainReader, `RelayTxForwarder:145-160`, Mempool. The deadline
arithmetic (wait remainder, interrupt-restore, closed flag) is easy to get subtly wrong in a 5th
copy. The dedup doc's `VersionGate` utility absorbs all four; each has tests to pin the migration.

### SIZE-1 — File-size rule (>1000 lines) violations, src/main, in-scope
| File | Lines |
|---|---|
| `FullNodeMain.java` | 3,345 (main() ≈ 2,233) |
| `MultiPeerFollower.java` | 3,295 |
| `NodeFollower.java` | 1,650 |
| `forge/ProducerService.java` | 1,579 |
| `ProducerWiring.java` | 1,289 |
| `consensus/ForgeLoop.java` | 1,186 |
| `sync/FromGenesisSync.java` | 1,171 |

Near-limit: DiffusionTracker 829, SnapshotUtxoLsm 865. No violations in network-protocols (max
781), network-mux (651), storage (851), or any sentry module (max 556). Five of seven violations
are one package.

### STYLE — verified sweep
- **Mutable static state: effectively clean** (one benchmark blackhole; ProducerService's 7 static
  CSV locks are the only justified residue — REUSE-5 removes them). `byte[]` record hygiene and
  interrupt-restore discipline are consistently right across all sampled files.
- **STYLE-1** instanceof chains over the sealed `ChainSyncMessage` in NodeFollower `:791-882`,
  SentryFollower, CapturePeerConnection, LeiosFollowMain, RelayServer — the canonical engine
  (`N2nFollowEngine:296-404`) uses exhaustive `switch` correctly. Mostly moot once REUSE-1/2 land;
  rewrite the survivors.
- **STYLE-2** null-based optionality on the wiring seams: `NodeConfig`'s nullable components
  consumed as `!= null` checks (FullNodeMain 136 null-checks, MultiPeerFollower 47, ProducerWiring
  40). Resolve defaults in the compact constructor; genuinely-absent → `Optional`; prefer no-op
  implementations (`BodyCaptureCoordinator.NOOP`-style, which sentry already does with documented
  `// nullable` convention) over nullable collaborators.

### DEAD — dead/vestigial code
`HeaderFirstFollow` (production-dead, carries the fixed #110 bug — see FOLLOW-10); `Main.java`
(M1 legacy demo, superseded); eager-candidate-ledger path (unwired); `SwarmTipGossip.forget`
(no callers); `TxSubmission2Server.outstanding` deque (dead state); 23 `*Main.java` in node-app —
keep the ops-load-bearing diagnostics (RelayProbeMain, RelayFleetHealthMain,
ForgeAdoptionAuthoritativeMain, UtxoHealthMain) but segregate the ~10 one-off diagnostics into a
tools source set and document survivors in USAGE.md.

### TEST — coverage gaps (light audit)
Zero direct tests: **SwarmConnectionPool** (only indirect via Regression_146). Thin:
`N2nFollowEngine` (1 direct test file for the correctness-critical extracted engine — its
shared-window/re-anchor branches deserve direct pinning **before** the NodeFollower migration),
`PeerSelectionOutbound` (1 — soak-pin before the sentry cutover), FromGenesisSync (2),
SentryInbound (1). Missing regression tests for: SENTRY-1 (partial-budget drain), DIFF-2
(decorator peekBlock forwarding), RELAY-1 (re-anchor leaves a servable window), FOLLOW-2
(disconnected-winner selection).

---

## Target architecture sketch (from the reuse pass)

- `network-protocols` owns all reusable N2N machinery: protocols, `N2nDialer`, `KeepAliveRunner`,
  `ProgressDeadline`, `VersionGate`, and `peerselection/` as the only peer-policy home.
- One follow engine (`N2nFollowEngine` + `ChainSyncPipeline` core) parameterized by
  `FollowSink × FollowPolicy × resume strategy`; sinks are the per-surface code:
  `WindowedChainReader` (relay), `ChainDbFollowSink` (node, validating), `CaptureSink` (sentry).
- `FullNodeMain` = null-free `NodeConfig` + ~8 wiring builders + a 50-line main.
- `MultiPeerFollower` shrinks to orchestration: `PeerSessionFactory` + `FollowReconciler`
  (governor-backed, shadow retired) + per-peer `PeerFollowTask` over the shared pipeline.
- Telemetry: `CsvAppender`/`CsvColumns`/`MetricsCsvPath` under one package; formatters stay pure.
- Storage: one segmented append-store primitive; DiskBodyStore/EbTxStore as policy wrappers.
- Sentry consumes only network-protocols seams (already true); legacy governor path deleted.

## Corrections to team memory / prior analyses

- The "forge adoption tracker is broken, ~0%" memory is **stale**: fixed by #151 (`97428d311`,
  2026-07-06), verified present in the deployed bundle `d90de536f`. The Koios/KleioScan pipeline
  remains valuable as external ground truth but needs FORGE-2's lag hardening.
- `lode/plan/relay-follow-dedup.md` item #4 (`entriesFrom` dedup) is partly obsolete — the two
  implementations have deliberately diverged (LF-7 #186); update the doc.
- The leios producer no longer follows via `--target` — all three producers run the multi-peer
  path (`bean-node.sh`); `--target` on leios is a magic/process marker only. Analyses assuming a
  single-peer leios follow should be re-based.

## Overall verdict

Strong core, debt at the seams. The protocol/crypto/storage machinery, the announce path, and the
DoS bounds are of genuinely high quality, and the incident-driven guards are real and pinned. What
needs the team's attention is (1) the coordination seams in `MultiPeerFollower` and the relay
window (the FOLLOW-1/2/3/4 and RELAY-1/2/3 cluster — all small, local fixes with outsized
adoption impact), (2) telemetry integrity (DIFF-2, RELAY-9, FORGE-2/5/7/10 — you are steering by
corrupted instruments), (3) calibration constants that assume 20 s blocks on nets with 100-600 s
gaps, and (4) finishing the two half-done migrations so protocol fixes land once instead of three
times. None of it requires re-architecting; nearly all of it is a week of surgical fixes plus two
gated refactors the team already planned.
