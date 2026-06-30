---
type: Plan
title: "bean-sentry — outbound on the peer-selection framework (deferred follow-up spec)"
---

# bean-sentry outbound on the peer-selection framework

**Status:** core implemented + flag-gated; two enhancements deferred (see "What landed"). Supersedes
[bean-sentry-componentize](bean-sentry-componentize.md) § Follow-ups #1 with the precise design (and
corrects it — see §3). Relates to, does **not** conflict with,
[peer-stickiness-by-delivery (#76)](peer-stickiness-by-delivery.md) — see §7.

## What landed (staged)

- **`CaptureConnectionManager` + `CapturePeerConnection`** (sentry-protocol): a framework
  `ConnectionManager` whose `connect()` does the mux + InitiatorAndResponder handshake + the
  per-connection `PeerContext`, and a `PeerConnection` whose `activate()` runs the capture follow
  (ChainSync→headers, BlockFetch→bodies, KeepAlive, serve-minimal responders, self-advertising
  PeerSharingServer) — the follow lifted verbatim from `SentryFollower`, **minus the dead outbound
  tx-consumer** (§4.1, §3). Lifecycle test asserts the deterministic parts; the capture algorithm is
  the proven `SentryBlockCaptureTest` logic. (The threaded full-capture is timing-flaky **only in the
  test harness** — connect needs the loop's retry; the hangs were the FixtureChain reveal race that
  real chains lack; resolved as test artifacts.)
- **`PeerSelectionOutbound`** (sentry-protocol): one network's outbound = `CaptureConnectionManager`
  under a `PeerSelectionLoop` (active==established==targetPeers, wide known pool, big-ledger=0). §4.2.
- **Flag-gated cutover** (`SentryConfig.outboundPeerselection`, default **off**): `SentryAgent` drives
  each network's outbound through `PeerSelectionOutbound` when on, else the proven
  `SentryFollower`/`PeerPool`/governor. The new path lands **alongside** the proven one so it can soak
  before removal (§9 staging). Heartbeat reports the loop's active/known peers.
- **§4.3 delivery metric (the realised #76 / `upstreamyness`)** — the spec's stated *real value*.
  `MutablePeerMetrics.markServed` gives a peer a small **decaying** quality bonus (¼ a failure, 90 s
  window); `byQuality` then keeps/promotes recent deliverers over equal-but-quiet peers, a failure
  still dominates, and a once-fast-then-quiet peer drifts back to neutral for churn. Wired without a
  circular callback: `PeerSelectionLoop` gained constructors accepting an **external**
  `MutablePeerMetrics`, so `PeerSelectionOutbound` shares one instance between the loop (reads it) and
  the capture (`CapturePeerConnection.markServed(peer)` on each fresh `RollForward`). TDD:
  `MutablePeerMetricsTest`.
- **Dead-peer detection** (§8): `PeerConnection` gained a `default boolean isAlive()` (true — existing
  connection managers are unaffected); a `CapturePeerConnection` reports false once it self-closes on a
  drop (distinct from `deactivate`, which keeps the mux open). `PeerSelectionLoop.tick()` reaps
  non-alive connections (close + free the established/active slot + a `byQuality` failure) so a dropped
  peer no longer lingers as a zombie until the next failed interaction. TDD: `PeerSelectionLoopTest`.

**Deferred — the soak → cutover sequence (the only part of §10 left undone by design):**

1. **Soak the framework path, then remove the old one.** `outbound.peerselection` is the cutover
   switch (default off = the proven `SentryFollower`/`PeerPool`/governor). *Soak in progress:* the
   fly.io sentry agents now set `SENTRY_OUTBOUND_PEERSELECTION=true` (cloud/sentry-fly). Validate
   capture parity vs the old path — peer count, blocks captured, discovery growth, and that the
   delivery metric actually keeps fast peers hot (`make sentry-fly-logs`). **Then** remove
   `SentryFollower` + `PeerPool` + the `SentryAgent` governor (migrate `SentryBlockCaptureTest`, which
   tests `SentryFollower`). Removing the proven path before the soak validates would be unsafe.
   *Rollback:* drop `SENTRY_OUTBOUND_PEERSELECTION` from fly.toml + redeploy (→ default off).
2. **Settle the §8 design questions during the soak:**
   - §8.1 — is self-advertising over *outbound* (InitiatorAndResponder) worth the responder cost, or
     is `SentryInbound` the only advertisement surface (→ outbound could be initiatorOnly + simpler)?
   - §8.2/8.3 — the targets we chose (`active == established`, `known = max(64, active×8)`): confirm
     live that discovery isn't starved vs the old `PeerPool` (which held 1024+).
3. **Ops enabler — deterministic mempool feed.** `in=` only moves when a peer dials us. Production
   proof should come from the distributed sentry fleet plus Cloudflare collector/R2 evidence; point a
   controlled `cardano-node` at the inbound port via `localRoots` only when a reproducible single-peer
   harness is needed. See [sentry-mempool-feed](../runbooks/sentry-mempool-feed.md). Registering the
   sentry IP as a pool relay is the durable way to make stake-weighted ledger peers dial it during
   soaks.
4. **Optional confidence — capture-over-threads harness.** The threaded full-capture is asserted via
   the deterministic lifecycle test + the verbatim `SentryBlockCaptureTest` logic; a harness that
   reliably asserts header+body capture *over the threaded `activate`* would close that gap.

## 1. Goal

Retire the sentry's **hand-rolled outbound** machinery — `SentryFollower`'s connect/handshake +
reconnect/R3 loop, `PeerPool`, and the per-network governor loop in `SentryAgent` — onto master's
`network-protocols/.../peerselection/` framework (`PeerSelectionLoop` + `PeerSelectionGovernor` +
`MutablePeerMetrics`), keeping only the capture specifics. The win is **not** "reuse for its own
sake": it is the framework's **metrics-weighted churn** — `PeerSelectionPolicy.byQuality` over
`MutablePeerMetrics` keeps the good peers and sheds the flaky/slow ones — plus the proper
cold→warm→hot lifecycle, bounded connect retries, the PeerSharing cooldown, and the PS-1/PS-3
public-address security filtering. The sentry's `PeerPool`+governor has none of that quality
weighting; the framework gives the sentry the **same "keep the fast peers" benefit #76 gives node-app**,
for free.

Not urgent (the current outbound *works* — 10/10 peers post-rebase, and a capture node doesn't forge,
so churn quality matters less than for a producer). Its real value is **strategic**: the sentry is the
*simplest* consumer of the framework (no chain DB, no ledger, no chain selection), so it is the
natural place to **prove the framework's live-connection integration** — which neither node-app nor
the sentry has done yet — de-risking node-app's eventual `MultiPeerFollower` → framework migration.

## 2. Current state — three outbound paths

1. **The `peerselection/` framework** (`PeerSelectionLoop`, `PeerSelectionGovernor`,
   `MuxConnectionManager`, `MutablePeerMetrics`): the most complete model — an actor-style control
   loop that drives connect/activate/deactivate/close/peer-share from the governor's decisions, with
   metrics-weighted picks. **Not live-wired anywhere.** `MuxConnectionManager.activate()` is a
   documented **no-op seam** ("attached by the follower"), and it negotiates `initiatorOnly=true`.
2. **node-app's `MultiPeerFollower` + `GovernorPeerProvider` + `StickyPeers`**: the *production*
   outbound path — reconcile a followed set to a sticky peer-*list* supplier every `reconcileMillis`.
   **#76 improves this path** (delivery-speed stickiness in `StickyPeers`). It is *not* the framework.
3. **The sentry's `SentryFollower` + `PeerPool` + the `SentryAgent` governor**: a third hand-rolled
   path — seed a pool, a governor fills toward a target, each follower connects + captures + reconnects.

## 3. Key correction to the earlier framing

The componentize note said "extend `ConnectionManager`/`PeerConnection` with a protocol-installer
hook." **That is wrong** — no interface change is needed. `PeerConnection.activate()` *already* is the
hook to "start the heavy protocols"; `MuxConnectionManager` simply leaves it a no-op. The follow-up
supplies a **sentry `ConnectionManager` whose `activate()` attaches the capture protocols**. The mux
stays private to that connection impl; the framework interfaces are untouched.

## 4. Design

### 4.1 A sentry `CaptureConnectionManager` (in `sentry-protocol`)

Implements `network-protocols` `ConnectionManager`. `sentry-protocol` already depends on
`network-protocols`, and the framework keys everything by `peersharing.PeerAddress` (convert the
sentry's seed `PeerAddress`es via `PeerAddress.of(InetAddress, port)`).

- **`connect(peer)`** — `Mux.connectTcp` + `HandshakeClient.negotiate(channel, magic, MIN, MAX,
  /*initiatorOnly=*/false, peerSharing)`. **InitiatorAndResponder, not initiatorOnly** (unlike
  `MuxConnectionManager`): the sentry must run responders so the peer can ask *us* for peers
  (PeerSharing self-advertisement) and so serve-minimal responders keep the peer from tearing us
  down. → so the sentry does **not** reuse `MuxConnectionManager.connect` verbatim; it reuses the
  *building blocks* (`Mux`, `HandshakeClient`, `PeerSharingClient`/`Server`) + the loop/governor/
  policy/metrics. Build the per-connection `PeerContext` (HMAC of host:port:magic) here. Return a
  `CapturePeerConnection`.
- **`CapturePeerConnection.activate()`** (warm→hot) — start, on virtual threads, the capture follow:
  - **client/capture:** ChainSync follow from the live tip (→ `block_header_seen`), BlockFetch by
    policy (→ `block_body_seen`), KeepAlive probe. This is exactly `SentryFollower.followChain`,
    lifted out of the reconnect loop.
  - **responders (serve-minimal):** empty-chain ChainSync + BlockFetch + KeepAlive server + a
    `PeerSharingServer` returning `advertisedSelf` (self-advertisement, as today).
  - **Drop the outbound `CapturingTxConsumer`.** Over an *outbound* connection the peer is the
    acceptor → it never runs its tx-submission *provider* toward us (the dialer-pushes finding), so
    the outbound tx responder always received nothing. The mempool comes from `SentryInbound`. Removing
    it makes the outbound a pure **block + discovery** follow.
- **`deactivate()`** (hot→warm) stop the follow threads; **`close()`** close the mux; **`sharePeers
  (amount)`** run the PeerSharing *client* (discovery) → the loop folds results into `known`.

### 4.2 One `PeerSelectionLoop` per network (multi-network)

`SentryAgent` builds, per `NetworkUnit`, a `CaptureConnectionManager` + a `PeerSelectionLoop`
(`rootPeers` = the configured seeds, `localRoots` = ∅, `jobExecutor` = virtual threads,
`PeerSelectionTargets` mapped from `targetPeers`), run on a control thread via `loop.run(idleMillis)`.
This **replaces** `PeerPool` + the `SentryAgent` governor loop + `SentryFollower`'s connect/reconnect.
Targets: set `active` (hot = capturing) high so the sentry captures from as many peers as it can
(maximise vantage); `known`/`established` give the discovery + promotion pool. The metrics-weighted
churn keeps the *fastest* peers hot and sheds slow ones from the hot set.

### 4.3 Delivery metrics — the #76 convergence (the important part)

`MutablePeerMetrics.quality()` is today `−FAIL·failures − TEPID·tepid`, and its Javadoc names the gap
verbatim: *"Block-level metrics (`upstreamyness`/`fetchynessBlocks`) come from the consensus follow
path and are **a documented future input** — until then those peers score equal."* **That future
input is #76's signal.** When the capture follow (§4.1) delivers a fresh tip from a peer, mark that
peer in the loop's `MutablePeerMetrics` (add an `upstreamyness`/served-recency term, positive weight)
— then `byQuality` keeps the fast tip-deliverers and churns the slow, **in the framework**. This is
the framework-native form of #76's `StickyPeers` stickiness.

## 5. What stays unchanged

`SentryInbound` (inbound capture is a separate `RelayServer` listener — *not* part of the outbound
governor; the mempool still arrives there); `SpoolingEventSink`, the coordinator/bloom/body dedup,
`CapturingTxConsumer` (still the inbound consumer), the multi-network grouping, the per-connection
`PeerContext`, and the advertised-self addresses.

## 6. Net change

Removed: `SentryFollower` (its connect/handshake + reconnect/R3 loop), `PeerPool`, the `SentryAgent`
governor loop, and the dead outbound tx-capture. Added: `CaptureConnectionManager` +
`CapturePeerConnection` (the per-connection capture, lifted from `SentryFollower.followChain`) and a
`PeerSelectionLoop` per network. The capture *events* are byte-identical; only the *connection
lifecycle* moves from hand-rolled to framework-driven.

## 7. Relationship to #76 (peer-stickiness-by-delivery) — not a conflict

Confirmed by reading Simon's plan + the framework: **same lesson, two layers, disjoint files.**

- **#76** lives in node-app's `MultiPeerFollower` + `StickyPeers` (the production follow path) — it has
  *nothing* in `peerselection/`. It keeps fast-delivering peers across the supplier's FIFO churn.
- **This follow-up** feeds the *same* delivery signal into the framework's `MutablePeerMetrics` (the
  `upstreamyness`/`fetchynessBlocks` input the framework already documents) so `byQuality` does the
  same job, framework-side.
- **Order:** #76 first (active, low-risk, protects the *forge* path where 0-pull orphans hurt); this
  later. **Convergence:** when both exist, the delivery signal should have **one home** — the
  framework's metrics — and node-app's `StickyPeers` can eventually retire onto `byQuality`. Until
  then they coexist cleanly (different files → no merge conflict). Coordinate with Simon only on
  *where the served-the-tip signal is computed*, so it is reused, not implemented twice.

## 8. Risks / open questions

1. **InitiatorAndResponder vs initiatorOnly.** The sentry needs responders for self-advertisement, so
   it can't reuse `MuxConnectionManager.connect` (initiatorOnly + client-only PeerSharing). Confirm
   self-advertisement over *outbound* is worth the responder cost, or whether `SentryInbound` alone is
   the advertisement surface (then outbound could be initiatorOnly + simpler).
2. **Hot/warm semantics for a capture node.** A "warm" peer is connected but not following → for a
   sentry that means *connected but not capturing*. Decide whether the sentry wants a warm tier
   (discovery pool) or captures from every established peer (`active == established`).
3. **`known` cap.** The framework caps `known` at `targets.known()`; the sentry's `PeerPool` held
   1024+. Map targets so discovery isn't starved.
4. **N control threads.** One `PeerSelectionLoop` per network = N single-threaded control loops (cheap,
   fine). Per-network metrics stay isolated (a preview txid ≠ preprod), as today.
5. **Long-running follow inside `activate()`.** `activate()` must return promptly (it's dispatched but
   the loop tracks in-progress) while the follow runs on its own thread until `deactivate`/`close` —
   mirror `RelayServer`'s start-responder-on-a-thread pattern; don't block the activate job.

## 9. Staging (each step green)

1. `CaptureConnectionManager` + `CapturePeerConnection` — lift `SentryFollower.followChain` into
   `activate()`. Loopback test: a paired peer serves a chain; activate captures its headers/bodies;
   deactivate/close stop cleanly.
2. Drive **one** network through a `PeerSelectionLoop` in a test (fake/loopback `ConnectionManager`),
   asserting cold→warm→hot + churn.
3. Wire `SentryAgent` to a loop-per-network alongside the existing path (flagged), then cut over.
4. Feed the delivery metric into the loop's `MutablePeerMetrics`; assert slow peers are shed.
5. Remove `SentryFollower` + `PeerPool` + the governor loop.

## 10. Definition of done

The sentry's outbound runs on `PeerSelectionLoop` + `CaptureConnectionManager` (one per network);
`SentryFollower`/`PeerPool`/the `SentryAgent` governor are gone; block capture + PeerSharing discovery
+ self-advertisement are preserved; the delivery metric feeds `byQuality`; multi-network + inbound
(`SentryInbound`) intact; all sentry + network-protocols tests green; this spec + the componentize
plan reflect what landed.
