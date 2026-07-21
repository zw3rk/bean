---
type: Report
title: "Follow-path stall under diffusion load — an I/O-idle follow starved of peer deliveries, not internal carrier/lock contention"
date: 2026-07-21
---

# Follow-path stall under diffusion load (RCA + fix proposal)

**Status:** root-cause analysis + fix proposal → **RESOLVED for the node-app layer (2026-07-21).**
Track B (peer re-diversification, #28) shipped; the §4 experiment was run as a deterministic unit
test (Test B, #29) and came back **GREEN**, so the coupling does **not** reproduce synthetically —
the stall is **peer-caused / thin-testnet**, and Track A.1's proactive per-bearer rate-limit is
**not** warranted at this layer. See the **Resolution** note at the end of §5.

**Defect:** under a sustained ~57 tx/s N2C flood the live leios producer (bundle `57c9fd735`,
anti-wedge stack #20–#23 applied) froze its follow/adoption for ~305 s (tip stuck one block while the
network advanced ~8; `behind-wall-clock` ramped 4→305 s, snapping to 2 s the instant the flood ended).
#23 fired, shed outbound TxSubmission2 serving, and the node recovered **without a restart**.

> **This report was revised after a live thread dump.** The first pass hypothesised internal
> **carrier saturation** (diffusion CPU pinning the ForkJoinPool, starving the block-fetch vthreads).
> **The runtime evidence REFUTES that** — see §0. The verified cause is that bean's follow is
> **I/O-idle, blocked on the wire, because its (only 2) thin upstream peers stop delivering blocks
> during the flood.** The JDK is Temurin 25 (`flake.nix:45`), so JEP 491 also means `synchronized`
> never pins a carrier — reinforcing that this is not a CPU/lock-contention wedge.

---

## 0. Runtime evidence (ground truth — refutes internal starvation)

**jstack (platform threads), during the stall — the app is IDLE, not contended:**

- `chain-select` (#20 adoption ticker) is in `Thread.sleep` at `MultiPeerFollower.java:1378` — idle
  in its 200 ms inter-tick sleep (`startSelectionTicker`, `:1371-1385`), **not** starved of CPU,
  **not** blocked on a lock. It has nothing to adopt.
- `block-producer` (forge) is in `Thread.sleep` — idle.
- All 8 `ForkJoinPool` carriers are **PARKED (idle)**, not running app work. No application thread is
  RUNNABLE; no contended app lock is held (the one "locked" ChainDb monitor is a `chaindb-settler`
  parked in `Object.wait()`, which *releases* the monitor). ⇒ **carrier / CPU / lock saturation is
  refuted.**

**jcmd Thread.dump (133 vthreads), during the stall — everyone is waiting on the wire:**

- 69 vthreads parked on ingress: 46 in `MuxChannel.receive` (`MuxChannel.java:235`,
  `more.awaitUninterruptibly()`), 12 in `receiveItem`, 11 in `StreamBearer.readFully` (blocked on the
  socket for bytes that never arrive).
- The follow clients: only **2** ChainSync peers connected (`74.122.122.121:6400`,
  `194.14.207.232:3005`) — down from 6–8 during the clean resync. Both WAITING, parked at
  `MuxChannel.receive(235)` ← `ChainSyncClient.receiveNext(99)` ← `MultiPeerFollower$1.receiveNext(359)`
  ← `pipelinedReceive(1129)` ← `serveWhileConnected(2850)` ← `runPeer(2768)` ← `lambda$reconcile$2(2049)`.
  They have **already sent RequestNext** and are blocked waiting for the peer to deliver the next
  header/block — which never comes during the flood.

**Behavioral correlation:** `👥 [consumers] consumers=6 parked=0 fetched-last-window=0 RequestNext
interval=193ms` (our consumers actively poll; nothing new to serve because the tip is frozen).
Recovery (`✅ consensus recovered, mempool depth 4635→1750`) correlated with the mempool **draining**
and with **#23 shedding OUTBOUND TxSubmission2 serving**.

The mux confirms the "idle on the wire" reading: one `mux-ingress` virtual thread per bearer routes
SDUs (`Mux.java:429`), and `MuxChannel.receive` parks at `:235` until that thread delivers bytes into
the channel buffer. The clients are parked there; the `mux-ingress`/`readFully` threads are parked on
empty sockets. **Nothing bean-side is stuck — the peers are simply not sending.**

---

## 1. Verified root cause (one paragraph)

bean's follow is **not internally starved**; it is **idle, blocked on ChainSync ingress, because its
too-thin upstream set (2 peers) stops delivering blocks for the duration of the flood** (§0). The
network produced ~8 blocks in the window that bean never received on those 2 bearers. The bean-side
contribution is a **coupling on each shared outbound follow bearer**: `MultiPeerFollower.tcpFactory`
starts the full diffusion bundle on every outbound connection (`:303-314` → `N2nDuplex.start`,
`N2nDuplex.java:82-116`), so on the *same* TCP bearer that bean uses to *pull* blocks
(ChainSyncClient/BlockFetchClient initiators) bean is *also* the **TxSubmission2 PROVIDER** pushing
its mempool (`MempoolTxProvider`, `N2nDuplex.java:96-113`). During the flood bean's mempool sits at
~4348–4635 tx, so each of the 2 peers pulls a large, sustained volume of tx-bodies from bean. The
strongest single piece of evidence for a bean-side lever is that **recovery correlated precisely with
#23 shedding that outbound tx serving** (`MempoolTxProvider.entriesFrom` short-circuits to `List.of()`
before any work, `MempoolTxProvider.java:119-121`) **plus the mempool draining** — i.e. the moment
bean *stopped* flooding its 2 peers with tx pulls, they resumed delivering blocks and bean caught up.
Whether that is because bean's tx-serving load *causes* the peers to stall their ChainSync serving
(fixable bean-side) or the thin testnet's peers go quiet *independently* and bean merely lacks the
peer diversity to route around them (a testnet artifact, bean-side lever = diversity + a watchdog) is
**not decidable from bean's dump alone** — both fit — so §5 specifies the one experiment that
separates them. What *is* certain: this is a **network-delivery / peer-diversity liveness gap, not the
CPU-carrier gap the first pass proposed.**

### Why bean dropped to only 2 peers (removes its fallback)

The health monitor is configured with **`minKeep = 6`** — "never drop below 6 peers in a tick"
(`HEALTH_THRESHOLDS = new PeerHealth.Thresholds(3, 8_000, 30_000, 6)`, `MultiPeerFollower.java:647-648`).
So bean's *own* health eviction cannot be what reduced the set to 2; it actively tries to hold ≥6.
Two connected therefore means **4–6 peers dropped externally (peer-side close / went quiet) and could
not be replaced** — the magic-164 ledger-peer supply is thin, so `reconcile` re-dial (`:2038-2049`)
had few live relays to top up with. Bans are not implicated (bans fire only on wrong-network /
`>k`-deep forks, `runPeer` `:2771-2777`, `selectAndMaybeSwitch` `:3433-3437`), not on a flood. Net:
under load bean collapsed to a 2-peer follow with no diversity to route around a quiet peer.

---

## 2. What the code verifies (with file:line)

1. **Egress priority already favours the block-pull direction.** `Mux.writeSdu` gates **every** write
   through `egress.begin(EgressPriority.of(protocolId))` (`Mux.java:600-601`, `:624`); ChainSync(2) /
   BlockFetch(3) / KeepAlive(8) are HIGH, TxSubmission2(4) + Leios(16–19) are LOW
   (`EgressPriority.java:60,68,75-77`). So bean's RequestNext/RequestRange **already preempt** its own
   tx-body serving on the shared bearer. The dump agrees: RequestNext had already gone out. **#21 is
   working for the request direction — it is not the gap.**
2. **The residual #21 gap is a real but bounded one:** `EgressScheduler` preempts only at *message*
   granularity — "a single oversized LOW message can still delay HIGH by that one message's write
   duration" (class doc, `EgressScheduler.java:44-52`). A large `ReplyTxs` tx-body message can thus
   delay a RollForward-triggered RequestNext by one message-write. This is bounded by the peer's
   `reqNo` window (`MempoolTxProvider.entriesFrom(int fromIndex, int max)` serves at most `max`,
   `:113/:145`), so it is a *contributor*, not a 305 s wedge.
3. **bean cannot prioritise the peer's egress.** The blocks bean waits for are **ingress** from the
   peer (`MuxChannel.receive`, `:217-240`); #21 governs only bean's own writes. Any peer-side delay
   (its ChainSync-server lagging while it drains bean's tx flood) is invisible to, and unfixable by,
   bean's egress scheduler.
4. **The diffusion bundle runs on every follow bearer** (`tcpFactory` `:303-314`), so the 2 follow
   peers are exactly the ones being served bean's 4348-tx mempool — the coupling is real, not
   incidental.
5. **#23's shed is the confirmed recovery lever** (`MempoolTxProvider.java:119-121`), which is why
   the experiment in §5 is the clean disambiguator.

---

## 3. Why #20 / #21 / #22 / #23 do not prevent it

| Fix | What it does | Why the stall slips past |
|---|---|---|
| **#20** platform-thread carrier isolation (adoption ticker + forge) | Guarantees the adoption/forge *loops* CPU time. | The dump shows the ticker **idle in `Thread.sleep`** — it has carrier time and nothing to do. The gap is missing **network input**, not missing CPU. #20 is orthogonal. |
| **#21** `EgressScheduler` per-bearer priority | Admits HIGH (ChainSync/BlockFetch) egress ahead of LOW (TxSubmission2). | Covers the **request** direction (already satisfied — RequestNext went out). Does **not** touch **ingress** (the peer's delivery), and its one residual — a large in-flight LOW tx-body message delaying HIGH by one write — is bounded, not a 305 s freeze. |
| **#22** T22 lock-free `forgeSnapshot` | Forge reads the mempool without the monitor. | Irrelevant here — no lock is contended (jstack: no held app lock). |
| **#23** liveness watchdog + shed | Detects tip-frozen-while-busy and sheds outbound tx serving. | It is the thing that **recovered** the node — but only **reactively**, after a ~75 s window (`LIVENESS_STALL_WINDOW_MILLIS`, `:557-558`) of frozen tip. It does not *prevent* the coupling; it *cures* it late. The fix should make the follow live proactively (cap/guarantee) and diversify peers, so #23 stays a backstop, not the primary recovery path. |

---

## 4. Disambiguating experiment (run before committing a fix)

**Run the identical ~57 tx/s N2C flood with bean's outbound TxSubmission2 diffusion FORCED-SHED /
DISABLED** (wire the `shedding` supplier to `() -> true`, or hold `LivenessShedController` engaged, so
`MempoolTxProvider.entriesFrom` returns `List.of()` throughout — `N2nDuplex.java:82-94`,
`MempoolTxProvider.java:119-121`). Everything else identical.

- **If the tip stall DISAPPEARS ⇒ bean-caused.** bean's own outbound tx serving to its thin peers is
  what suppresses their block delivery. Fix bean-side (§5, Track A): bound/rate-limit outbound tx
  diffusion volume, close the residual mid-message egress HOL, and keep block-pull egress guaranteed.
- **If the stall PERSISTS ⇒ peer-caused (thin-testnet artifact).** The 2 peers go quiet on their own.
  bean-side lever (§5, Track B): peer **diversity** (hold ≥N distinct deliverers; do not collapse to
  2) + a **"peers-quiet-while-busy" follow watchdog** that re-diversifies/reconnects instead of
  parking idle on 2 silent bearers.

Capture a **peer-count time series** across the flood (it explains the 6–8 → 2 collapse) and a
**per-bearer bytes-in / bytes-out** trace (it shows whether ingress truly goes to zero while egress
stays high — the bean-caused signature).

---

## 5. Fix proposal (structured by the experiment outcome; ship Track B regardless)

### Track A — if bean-caused: cap outbound diffusion + close the egress-HOL residual

1. **Proactively rate-limit / bound outbound TxSubmission2 serving** so a huge mempool cannot saturate
   a follow bearer's egress: cap the served bytes/sec or the in-flight `ReplyTxs` size per bearer in
   `MempoolTxProvider` / `TxSubmission2Client`. This turns #23's reactive all-or-nothing shed into a
   continuous ceiling — block-pull always keeps headroom. *Trade-off:* slightly slower tx diffusion
   under extreme floods, which is the intended "consensus wins" trade (`EgressPriority` doc).
2. **Close the residual mid-message egress HOL:** cap the maximum single LOW (`ReplyTxs`) message size
   (serve fewer tx-bodies per reply, or chunk them) so a ready HIGH RequestNext/RequestRange is never
   delayed by more than a small bounded write. This is a targeted follow-up to #21's documented
   "oversized LOW message" caveat (`EgressScheduler.java:44-52`).
3. **Keep #23 as the backstop**, now rarely triggered because (1)+(2) prevent the self-congestion.

### Track B — peer diversity + a delivery-drought watchdog (ship regardless; the thin-net is real)

4. **Do not let the follow collapse to 2 bearers under load.** Health already wants `minKeep = 6`
   (`:647-648`); make the reconcile top-up more aggressive under a *delivery drought* (widen the
   ledger-peer draw, retain warm spares) so a couple of quiet peers do not leave bean blind.
5. **A "delivery-drought while busy" follow watchdog:** when the adopted tip is frozen AND a peer is
   *not* ahead (no new headers arriving) AND the mempool is non-empty (busy) for a bounded window,
   **force-reconnect / re-diversify** the follow set rather than park idle. This is the ingress-side
   analogue of the existing `#69`/`#177` reconnect watchdogs (which key on peer-ahead-by-height,
   `:490-495`) — but keyed on *"peers connected, deliveries stopped, node busy"*, the exact state the
   dump shows. It complements #23: #23 sheds our load, this one re-diversifies the peers.

**Recommendation:** run §4 first. Ship **Track B (4+5) unconditionally** — a 2-peer follow with no
diversity is a liveness hazard on a thin testnet no matter the trigger. Add **Track A (1+2)** if the
experiment shows the stall is bean-caused (the recovery-⇔-shed correlation makes this likely).

### Resolution (2026-07-21) — Track B shipped; §4 experiment run as a unit test ⇒ peer-caused

- **Track B (§5.4/§5.5) shipped unconditionally (#28).** A sixth follow watchdog,
  `MultiPeerFollower.deliveryDroughtTick` (pure gate `deliveryDroughtWhileBusy`, gauge
  `DeliveryDroughtState`), fires when the adopted tip is frozen **while busy** (non-empty mempool),
  **no peer is ahead** by height, and **fresh spares are reachable** — the exact dump state — and
  forces an **additive** re-diversifying reconcile top-up (reach for the spares within one health
  tick), never a blunt `forceReconnectAll`. Additive + `spareCount > 0`-gated, so it is thrash-safe
  on a low-density net (the #177 anti-thrash lesson): it can only ADD available spares, never tear
  down a working/quiet bearer, and does nothing when there is nothing to re-diversify to (the
  genuinely-thin-supply case). Window `STALL_DELIVERY_DROUGHT_MILLIS = 45 s` (below #23's 75 s shed
  so the follow reaches for fresh deliverers before it must shed; above the health cadence). Test D:
  `Regression_28_follow_delivery_drought_watchdog`.
- **§4 experiment ⇒ the deterministic disambiguator (#29), VERDICT: peer-caused.** Test B
  (`Regression_29_follow_diffusion_coupling.heavyOutboundServingDoesNotStarveTheFollow`) drives the
  **real** `serveWhileConnected`/`pipelinedReceive` follow loop from a scripted peer that withholds
  the next `RollForward` while bean is mid-serving-tx, with a **1 500-tx** mempool served **heavily**
  through the **real** `MempoolTxProvider` on a concurrent thread. It is **GREEN on current code** —
  the adopted tip advances the full 8-block run despite the flood. The coupling therefore **does not
  reproduce synthetically** at the node-app layer, confirming §0/§2/§3: ChainSync-receive and
  tx-serve are separate virtual threads with **no shared lock**, and #21's `EgressScheduler` already
  prioritises ChainSync egress. The test is a genuine discriminator — an *unbounded* (gapless) serve
  would hang the follow (RED via the `@Timeout`); bean's serve is bounded + gappy, so it does not.
  ⇒ **Track A.1's proactive per-bearer outbound rate-limit is NOT implemented** (peer-caused /
  thin-testnet; Track B alone is the node-app fix). Test C
  (`forceShedKeepsTheFollowLiveRegardlessOfMempoolSize`) is GREEN and guards that #23's shed fully
  releases the follow (a shed provider announces **zero** tx regardless of mempool size). Both remain
  regression guards. The one residual bean-side egress contributor — #21's bounded mid-message HOL —
  is the separate mux-level concern of Test A / #27 (`network-mux`), not this layer.

---

## 6. Synthetic, deterministic reproduction tests

Per the repo's "synthetic ground truth / don't default to wall-clock" rule, model the bean-side
controllable property **without a live network**: *heavy TxSubmission2-provider egress on a bearer
must not delay ChainSyncClient RequestNext/response on the same bearer*, plus *force-shedding outbound
diffusion keeps the follow live*.

**File:** `node-app/src/test/java/com/zw3rk/bean/node/Regression_24_follow_stall_diffusion_egress.java`
(+ a mux-level test in `network-mux` for the egress-HOL property).

### Test A — egress-HOL fairness (targets Track A.2; `network-mux`, deterministic)

Drives the real `EgressScheduler`/`Mux` write path on a loopback/paired bearer:

1. A writer holds the bearer with **one oversized LOW (TxSubmission2, id 4) message** (a big
   `ReplyTxs`-sized payload whose write is deliberately slow — inject a throttled `MuxBearer` test
   double so the write takes a known, long duration).
2. While it is in flight, a **HIGH (ChainSync id 2) RequestNext writer** calls `writeSdu`.
3. **Assert** the HIGH write is admitted within a small bound (≪ the oversized LOW write duration).
   - **RED on current code:** `EgressScheduler` does not preempt mid-message, so HIGH waits the full
     oversized-LOW write (`EgressScheduler.java:44-52`).
   - **GREEN after Track A.2:** the LOW message-size cap / chunking bounds the wait.
   Extends the existing `EgressScheduler` test seams (`waitingHighForTest`, `busyForTest`).

### Test B — outbound-diffusion coupling on a follow bearer (targets Track A.1; `node-app`)

A **scripted `PeerSession`** whose `receiveNext()` returns a `RollForward` **only when bean is not
mid-serving-tx** (the double records whether a `fetchRange`/tx-serve is in flight), driving the real
`serveWhileConnected`/`pipelinedReceive` loop (`:2842-2856`, `:1123-1139`) with a **large simulated
mempool** feeding `MempoolTxProvider`. Assert bean's adopted tip advances within a bounded window
while the provider is serving heavily.
- **RED:** unbounded tx serving keeps the bearer/peer busy, RollForward is starved, tip frozen.
- **GREEN after Track A.1 (rate-limit):** block reception keeps progressing under the tx load.

### Test C — force-shed keeps the follow live (the §4 experiment as a unit test; `node-app`)

Same harness as B, but wire the diffusion `shedding` supplier to `() -> true`
(`MempoolTxProvider.java:119-121`). Assert the tip advances **unaffected** by mempool size — encoding
"with outbound diffusion shed, the follow is never delayed by tx load." This is the deterministic form
of §4's disambiguating experiment and guards the invariant that #23's shed fully releases the follow.

### Test D — peer-diversity / delivery-drought watchdog (targets Track B; `node-app`)

Follow a scripted set that goes **silent while a fresh peer is available** and the mempool is
non-empty; assert the new watchdog (§5.5) **re-diversifies/reconnects** within its window rather than
staying parked on the silent bearers, and that the connected count is **not** allowed to collapse
toward 2 while spares exist. Model on `Regression_177_follow_stall_peer_ahead_watchdog` /
`FollowStallWatchdogTest` but keyed on *deliveries-stopped-while-busy*, not peer-ahead-by-height.

Tests A–C are fully deterministic (paired/loopback bearer + scripted peer + a throttled `MuxBearer`
double; no sockets, no sleeps in the assertion path). D uses the existing scripted-peer + watchdog
harness. All are red on current code for their targeted lever and green after the corresponding fix.

---

## 7. Thread-dump reconciliation — DONE

The dump (§0) was reconciled against the code and **overturned the first-pass carrier-saturation
hypothesis**: the adoption ticker, forge, and all 8 carriers are idle; no app thread is RUNNABLE; no
app lock is held. The follow clients are parked in `MuxChannel.receive` (`:235`) with RequestNext
already sent, waiting for peer deliveries that stop during the flood — a **network-input / peer-
diversity** liveness gap, coupled to bean's own outbound tx diffusion (recovery ⇔ #23 shed). The
remaining open question — bean-caused vs peer-caused — is settled by the §4 experiment, and Track B
ships regardless because a 2-peer follow with no diversity is a thin-testnet liveness hazard on its
own.
</content>
