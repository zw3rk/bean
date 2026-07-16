/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.node.follow.FollowDial;
import com.zw3rk.bean.node.follow.FollowPolicy;
import com.zw3rk.bean.node.follow.FollowSession;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The fly.io diffusion swarm (#58 W8): each relay machine follows every other machine in the app
 * (discovered by {@link SwarmPeers}) into the <b>shared</b> {@link WindowedChainReader}, so a chain
 * entering at any single ingress (the one machine the producer's anycast IPv4 reached) floods the
 * mesh. Each follower runs a <b>hot-window follow</b> (#32): the recent {@link #HOT_WINDOW_BLOCKS}
 * blocks are BlockFetched in <b>FULL</b> — so a non-ingress relay <b>holds and re-serves their
 * bodies</b> immediately (no slow per-consumer on-demand pull) — while the deep cold tail stays
 * cheap <b>header-only</b> gossip, its bodies pulled on demand by the window's {@link
 * SwarmBodyFetcher} only when a downstream peer asks. Per-machine connections ride the private 6PN
 * net, so they need no producer-auth.
 *
 * <p>Membership is dynamic: a manager loop reconciles the followed set with the latest discovery,
 * so a machine added (scale-up / restart) is followed within a poll, and a departed one's follower
 * ends when its connection drops. The per-connection follow is the shared {@link
 * FollowSession#followOnce} (dial + keepalive + hot-window {@link
 * com.zw3rk.bean.node.follow.N2nFollowEngine}).
 */
final class RelaySwarm implements AutoCloseable {

  /**
   * Hot-window depth for the swarm follow (#32): blocks within this many of the upstream tip are
   * BlockFetched in FULL, so a non-ingress relay HOLDS and re-serves their bodies with no
   * per-consumer on-demand round-trip; older blocks stay header-only and are pulled lazily by
   * {@link SwarmBodyFetcher}. Sized to the genuinely-recent chain the network actually fetches —
   * comfortably covering at-tip serving plus any small (a handful of blocks) reorg — while staying
   * well below mainnet k=2160 so the deep history remains traffic-minimizing header gossip. (At
   * Cardano's ~20s/block this is ~3h of recent chain.)
   */
  static final int HOT_WINDOW_BLOCKS = 600;

  private static final int CONNECT_TIMEOUT_MILLIS = 5_000;
  private static final long RECONNECT_BACKOFF_MILLIS = 3_000;
  private static final long RECONCILE_INTERVAL_MILLIS = 5_000;
  private static final long DISCOVERY_POLL_MILLIS = 15_000;
  private static final int KEEP_ALIVE_COOKIE = 0x5357; // "SW"

  /**
   * SW-1 backhaul-watchdog knobs (task #171). The swarm followers redistribute the single anycast
   * feed but — unlike the fed ingress ({@code #90}/{@code #155}) — carried no wall-clock backstop,
   * so a feed freeze stranded non-fed regions ~1165 blocks behind with no absolute-lag signal.
   *
   * <ul>
   *   <li>{@code STALL_DEADLINE_MILLIS} — how long the served tip may stay frozen before the
   *       machine declares itself maybe-stale. Matches the ingress {@code #155} carry-watchdog (180
   *       s): generous by design so a genuinely quiet chain is never a false teardown (a false one
   *       only costs a cheap extend-only re-anchor), yet far below the manual-restart-only outage
   *       it cures.
   *   <li>{@code LAG_MARGIN_BLOCKS} — re-anchor only when a sibling leads by more than this, so a
   *       one/two-block momentary gap on a live chain never trips a directed re-anchor.
   *   <li>{@code GOSSIP_TTL_MILLIS} — how long a sibling's last-observed tip stays eligible to be
   *       the fleet-max; well above the discovery/reconnect cadence so a briefly-quiet live sibling
   *       is not dropped, but bounded so a departed sibling's stale max cannot pin a ghost leader.
   * </ul>
   */
  static final long STALL_DEADLINE_MILLIS = 180_000;

  static final long LAG_MARGIN_BLOCKS = 3;
  static final long GOSSIP_TTL_MILLIS = 120_000;
  static final long WATCHDOG_POLL_MILLIS = 15_000;

  /**
   * SW-1L (#175) per-follow chain-progress deadline — the <b>fast-chain base</b> (RELAY-6 scales it
   * per network via {@link RelayFollowDeadlines}): how long a swarm peer-follow's OBSERVED tip may
   * stay frozen before {@link SwarmFollowStallGuard} tears that follow down and the loop
   * reconnects. Sampled at {@link #WATCHDOG_POLL_MILLIS}.
   *
   * <p>On fast Praos chains (~20 s block cadence) this sits below the gossip TTL ({@link
   * #GOSSIP_TTL_MILLIS}) so a keepalive-masked ChainSync stall reconnects — re-observing the tip —
   * before the SW-1 fleet-max reference can lapse (which would blind the {@link
   * SwarmBackhaulWatchdog}), yet generously above the block interval so a merely-quiet chain is not
   * a false teardown (a false one only costs a cheap extend-only reconnect to the same tip).
   *
   * <p>On leios (~100–600 s gaps) a fixed 90 s deadline is <em>below</em> the routine inter-block
   * gap, so every quiet-but-alive follow was torn down and re-dialed every ~90 s by design — pure
   * churn (RELAY-6). There {@link RelayFollowDeadlines#followStallDeadlineMillis} lifts the actual
   * deadline generously above the worst gap; see that class for why exceeding the gossip TTL on a
   * slow net is harmless. The scaled value lives in {@link #followStallDeadlineNanos}.
   */
  static final long FOLLOW_STALL_DEADLINE_MILLIS = 90_000;

  private final SwarmPeers peers;
  private final int peerPort; // the peers' relay fan-out port (they serve ChainSync there)
  private final long networkMagic;
  // RELAY-6: the SW-1L follow-stall deadline scaled for THIS network (leios lifts it above its
  // ~600 s gap so a routine quiet-but-alive follow is not torn down every ~90 s). Nanos, so the
  // guard's CarryStallDetector consumes it directly. Shared by the reconciled per-peer follow and
  // the SW-1b directed re-anchor so both agree on the network's cadence.
  private final long followStallDeadlineNanos;
  private final WindowedChainReader window;
  private final BooleanSupplier running;
  // SW-1b leading-tip gossip (fleet-max learned from our own sibling follows) + the SW-1a
  // wall-clock
  // staleness watchdog that drives a directed extend-only re-anchor to the leader when maybe-stale.
  private final SwarmTipGossip gossip;
  private final SwarmBackhaulWatchdog watchdog;
  // At most one directed re-anchor follow in flight at a time: the watchdog poll fires repeatedly
  // while a machine stays stale, but the recovery follow parks at the leader tip, so without this
  // guard each poll would spawn another concurrent follow to the same leader — thrash. Reset when
  // the follow ends, so a later poll can retry if the machine is still stale.
  private final AtomicBoolean reanchorInFlight = new AtomicBoolean(false);

  // RELAY-14: invoked with a sibling's host the moment it DEPARTS the discovery set (its follower
  // died and it is no longer a current peer), alongside gossip.forget(host). The production owner
  // wires this to the on-demand body pool's SwarmConnectionPool#forget so a departed sibling's
  // pooled mux is evicted at once rather than lingering until process close; default no-op so the
  // swarm still works standalone (the pool lives behind SwarmBodyFetcher, not reachable here).
  private final Consumer<String> onPeerDepart;

  RelaySwarm(
      SwarmPeers peers,
      int peerPort,
      long networkMagic,
      WindowedChainReader window,
      BooleanSupplier running) {
    this(peers, peerPort, networkMagic, window, running, host -> {});
  }

  RelaySwarm(
      SwarmPeers peers,
      int peerPort,
      long networkMagic,
      WindowedChainReader window,
      BooleanSupplier running,
      Consumer<String> onPeerDepart) {
    this.onPeerDepart = onPeerDepart;
    this.peers = peers;
    this.peerPort = peerPort;
    this.networkMagic = networkMagic;
    this.followStallDeadlineNanos =
        RelayFollowDeadlines.followStallDeadlineMillis(networkMagic, FOLLOW_STALL_DEADLINE_MILLIS)
            * 1_000_000L;
    this.window = window;
    this.running = running;
    this.gossip = new SwarmTipGossip(GOSSIP_TTL_MILLIS * 1_000_000L);
    this.watchdog =
        new SwarmBackhaulWatchdog(
            () -> window.tip().blockNo(),
            gossip,
            LAG_MARGIN_BLOCKS,
            STALL_DEADLINE_MILLIS * 1_000_000L,
            WATCHDOG_POLL_MILLIS,
            this::reanchorToLeader,
            running,
            System::nanoTime);
  }

  /** Start discovery + the per-peer header-follow manager + the SW-1 backhaul watchdog. */
  void start() {
    peers.start(DISCOVERY_POLL_MILLIS, running);
    Thread.ofVirtual().name("swarm-manager").start(this::manage);
    watchdog.start();
  }

  /**
   * The fleet-max block-number supplier for the heartbeat's absolute-lag (SW-1a) signal — so a
   * quiet machine at the fleet-leading tip is not falsely flagged, and one frozen behind a
   * known-higher tip is. Empty until a sibling tip is observed.
   */
  Supplier<OptionalLong> fleetMaxBlockSupplier() {
    return () -> gossip.fleetMaxBlockNo(System.nanoTime());
  }

  /**
   * SW-1b directed re-anchor: a maybe-stale machine actively follows the sibling holding the
   * fleet-max tip (rather than waiting to happen to be following it and hit {@code
   * IntersectNotFound}). It runs the ordinary <b>shared-window</b> swarm follow against the leader,
   * which is extend-only by construction ({@code N2nFollowEngine} advances the window forward — a
   * normal roll-forward, or the extend-only {@code reanchorAhead} when the leader's floor is above
   * us — and never {@code rollbackTo(ORIGIN)}), so it cannot re-open the #33 wipe cascade nor
   * thrash under reconnects. A dropped dial is swallowed; the watchdog retries next poll.
   */
  private void reanchorToLeader(SwarmTipGossip.Leader leader) {
    // Non-blocking from the watchdog poll: spawn the recovery follow (it parks at the leader tip)
    // on its own thread, guarded so only ONE runs at a time (no thrash under repeated staleness).
    if (!reanchorInFlight.compareAndSet(false, true)) {
      return; // a directed re-anchor is already catching us up — let it finish
    }
    Thread.ofVirtual()
        .name("swarm-reanchor-" + leader.host())
        .start(
            () ->
                guardedBoundedReanchor(
                    leader.blockNo(),
                    () -> window.tip().blockNo(),
                    LAG_MARGIN_BLOCKS,
                    followStallDeadlineNanos, // RELAY-6: per-network (leios ≫ 90 s)
                    WATCHDOG_POLL_MILLIS,
                    running,
                    System::nanoTime,
                    reanchorInFlight,
                    (boundedRunning, observeTip) -> {
                      FollowDial dial =
                          new FollowDial(
                              networkMagic,
                              CONNECT_TIMEOUT_MILLIS,
                              KEEP_ALIVE_COOKIE,
                              /* initialProbe= */ false);
                      FollowSession.followOnce(
                          leader.host(),
                          peerPort,
                          dial,
                          window,
                          FollowPolicy.swarm(HOT_WINDOW_BLOCKS),
                          /* txForward= */ null,
                          boundedRunning,
                          tip -> {
                            gossip.observe(
                                leader.host(), tip.blockNo(), tip.point(), System.nanoTime());
                            observeTip.accept(
                                tip.blockNo()); // SW-1L: feed the recovery stall guard
                          });
                    }));
  }

  /**
   * One directed recovery follow, run under a bounded running gate that also stamps observed tips.
   */
  @FunctionalInterface
  interface DirectedFollow {
    void run(BooleanSupplier boundedRunning, LongConsumer observeTip);
  }

  /**
   * RELAY-2: run ONE directed recovery follow to the fleet leader — GUARDED (the same SW-1L {@link
   * SwarmFollowStallGuard} the normal per-peer follow uses) and BOUNDED (it returns once our window
   * is within {@code lagMargin} of {@code leaderBlockNo}) — then release {@code inFlight}. The
   * unguarded, unbounded original wedged the machine: if the recovery follow froze keepalive-alive
   * (the exact SW-1b freeze class), it never returned, so {@code reanchorInFlight} stayed set and
   * every later watchdog tick bailed at the CAS — the machine frozen stale with its only
   * self-recovery lever disabled (recoverable only by a {@code fly machine restart}); and a healthy
   * recovery follow parked at the leader tip forever, duplicating the reconciled follower.
   *
   * <p>The stall guard interrupts THIS thread on a chain-progress freeze, which unblocks the wedged
   * socket read so {@code follow} returns; the bounded gate returns a healthy follow once caught
   * up. Either way {@code inFlight} is released so a later poll can retry. Package-private + fully
   * dependency-injected so the guard+bound is unit-testable without real sockets.
   */
  static void guardedBoundedReanchor(
      long leaderBlockNo,
      LongSupplier windowTipBlockNo,
      long lagMargin,
      long stallDeadlineNanos,
      long guardPollMillis,
      BooleanSupplier running,
      LongSupplier nanoClock,
      AtomicBoolean inFlight,
      DirectedFollow follow) {
    Thread self = Thread.currentThread();
    // SW-1L chain-progress signal: stamped by the follow's tip observer, watched by the guard so a
    // keepalive-masked ChainSync freeze is detected (Long.MIN_VALUE until the first observation, so
    // a connect-before-intersect wedge still tears down).
    AtomicLong observedTip = new AtomicLong(Long.MIN_VALUE);
    // Bounded lifetime: stop once our window is within lagMargin of the leader's fleet-max tip — a
    // healthy recovery follow must not park at the leader tip forever (the reconciled follower
    // keeps
    // us current after). Also honours the swarm liveness gate.
    BooleanSupplier boundedRunning =
        () -> running.getAsBoolean() && leaderBlockNo - windowTipBlockNo.getAsLong() > lagMargin;
    SwarmFollowStallGuard guard =
        new SwarmFollowStallGuard(
            observedTip::get,
            stallDeadlineNanos,
            guardPollMillis,
            self::interrupt,
            running,
            nanoClock);
    Thread guardThread = guard.start();
    try {
      follow.run(boundedRunning, observedTip::set);
    } catch (RuntimeException dropped) {
      // leader dial/handshake failed, dropped, or the guard interrupted a wedged read — the
      // watchdog retries on its next poll
    } finally {
      guardThread.interrupt(); // stop this attempt's guard
      // Clear any guard-set interrupt so it does not leak past this follow (the guard interrupts
      // THIS thread to break a wedged read; the flag is spent once the follow has returned).
      Thread.interrupted();
      inFlight.set(false);
    }
  }

  /**
   * Report a followed sibling's advertised tip into the fleet-max gossip (SW-1b) AND stamp the
   * observed tip's block number into {@code observedTip} (SW-1L, #175), so a follow whose ChainSync
   * freezes — no more observations arrive, even though keepalives keep the mux alive — is detected
   * by {@link SwarmFollowStallGuard} and reconnected. Same gossip write; the extra stamp is the
   * per-follow chain-progress signal.
   */
  private Consumer<Tip> tipObserver(String host, AtomicLong observedTip) {
    return tip -> {
      gossip.observe(host, tip.blockNo(), tip.point(), System.nanoTime());
      observedTip.set(tip.blockNo());
    };
  }

  @Override
  public void close() {
    // running goes false in the owner (RelayService); the follow loops then drain on their next
    // reconnect/membership check. Nothing to release here (no owned sockets at this level).
  }

  /** Reconcile the followed set with the latest discovery: one header-follow per current peer. */
  private void manage() {
    Map<String, Thread> followers = new HashMap<>();
    while (running.getAsBoolean()) {
      reconcileOnce(peers::peers, followers);
      try {
        Thread.sleep(RECONCILE_INTERVAL_MILLIS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  /**
   * One reconcile tick: start a follower for each currently-discovered peer that is not already
   * being followed, then reap the dead. Package-private + peer-source-injected so a regression can
   * step it deterministically (and inject a throwing discovery) without racing the background
   * swarm-manager thread — the same seam pattern as {@link SwarmBackhaulWatchdog#tickOnce()}.
   */
  void reconcileOnce(Supplier<List<String>> peerSource, Map<String, Thread> followers) {
    // A2 (#101): the reconcile body must never take the swarm reconciler down. A RuntimeException
    // from a discovery refresh or startFollower would otherwise silently kill THIS net's
    // follower-reconciler: existing follows keep self-reconnecting, but dead ones are never
    // restarted and newly-discovered siblings are never followed — carry decays until a process
    // restart. In the unified preview+preprod+leios JVM one net's discovery hiccup must not blind
    // another net's swarm. Mirror SwarmBackhaulWatchdog.tickOnce's catch: log and keep reconciling.
    try {
      var current = peerSource.get();
      for (String host : current) {
        Thread existing = followers.get(host);
        if (existing == null || !existing.isAlive()) {
          followers.put(host, startFollower(host));
        }
      }
      // RELAY-14: reap dead followers. When a follower died because its peer DEPARTED the discovery
      // set, forget that sibling's last-observed tip at once — otherwise its stale (possibly
      // higher)
      // reading lingers in the fleet-max gossip until GOSSIP_TTL and can pin a phantom leader — AND
      // evict its pooled body-fetch mux via onPeerDepart (the SwarmConnectionPool only grows on the
      // hot path; without this a departed sibling's conn lingers until process close). A follower
      // that died transiently for a still-current peer is just restarted next tick.
      followers
          .entrySet()
          .removeIf(
              entry -> {
                if (entry.getValue().isAlive()) {
                  return false;
                }
                if (!current.contains(entry.getKey())) {
                  gossip.forget(entry.getKey());
                  onPeerDepart.accept(entry.getKey());
                }
                return true;
              });
    } catch (RuntimeException e) {
      System.err.printf(
          "relay: swarm reconcile failed (magic %d), continuing: %s%n", networkMagic, e);
    }
  }

  /** A hot-window follow of one peer machine: reconnect while it is running + still a peer. */
  private Thread startFollower(String host) {
    FollowDial dial =
        new FollowDial(
            networkMagic, CONNECT_TIMEOUT_MILLIS, KEEP_ALIVE_COOKIE, /* initialProbe= */ false);
    return Thread.ofVirtual()
        .name("swarm-follow-" + host)
        .start(
            () -> {
              Thread self = Thread.currentThread();
              // A5 (#101): count CONSECUTIVE failures so a persistently-failing peer follow (the
              // leios per-block decode-throw class) escalates its reconnect backoff instead of
              // churning at the base rate on the shared 1-vCPU box; a clean session resets it.
              int consecutiveFailures = 0;
              long lastLoggedBackoff = -1;
              while (running.getAsBoolean() && peers.peers().contains(host)) {
                // SW-1L (#175): a per-connection chain-progress guard. It samples the tip THIS
                // follow
                // OBSERVES from `host`; if that tip freezes past FOLLOW_STALL_DEADLINE_MILLIS — a
                // keepalive-masked ChainSync stall the bearer read timeout cannot catch (keepalives
                // keep the mux busy while roll-forwards stop) — it interrupts this follow thread,
                // unblocking the wedged socket read so followOnce returns and we reconnect below. A
                // fresh connection is unaffected by the wedge, so the reconnect BOTH catches up AND
                // re-fills the SW-1 fleet-max gossip (which the stall had let TTL-expire, blinding
                // the SwarmBackhaulWatchdog). A fresh holder + guard per attempt.
                AtomicLong observedTip = new AtomicLong(Long.MIN_VALUE);
                SwarmFollowStallGuard guard =
                    new SwarmFollowStallGuard(
                        observedTip::get,
                        followStallDeadlineNanos, // RELAY-6: per-network (leios ≫ 90 s)
                        WATCHDOG_POLL_MILLIS,
                        self::interrupt,
                        running,
                        System::nanoTime);
                Thread guardThread = guard.start();
                boolean failed = false;
                try {
                  // Hot-window follow (#32): the recent HOT_WINDOW_BLOCKS are BlockFetched in FULL
                  // (this non-ingress relay HOLDS and re-serves their bodies, not slow on-demand
                  // pulls); the cold tail stays header-only, pulled on demand by SwarmBodyFetcher.
                  // FollowPolicy.swarm ⇒ sharedWindow=true: the window is co-written by the ingress
                  // (and other swarm peers), so a sibling that has not filled yet must NOT wipe
                  // what
                  // is already there — it skips on IntersectNotFound instead of clearing (an empty
                  // window still bootstraps by re-anchoring at the peer tip, an ahead one catches
                  // up).
                  FollowSession.followOnce(
                      host,
                      peerPort,
                      dial,
                      window,
                      FollowPolicy.swarm(HOT_WINDOW_BLOCKS),
                      /* txForward= */ null,
                      running,
                      // SW-1b/SW-1L: gossip this sibling's advertised tip into the fleet-max
                      // tracker
                      // (so a maybe-stale machine can re-anchor) AND stamp it for the stall guard.
                      tipObserver(host, observedTip));
                } catch (RuntimeException dropped) {
                  // connection dropped / handshake refused / guard-interrupted stall — back off +
                  // retry
                  failed = true;
                } finally {
                  guardThread.interrupt(); // stop this attempt's guard
                  // Clear any guard-set interrupt so the backoff sleep + next attempt run cleanly
                  // (the guard interrupts THIS thread to break a wedged read; the flag is spent).
                  Thread.interrupted();
                }
                // A5 (#101): escalate a persistently-failing follow's backoff; a clean session
                // resets it. Log once per escalation LEVEL and only when actually escalating, so a
                // normal transient reconnect stays silent at the base cadence (as before).
                if (failed) {
                  consecutiveFailures++;
                  long escalated =
                      RelayBackoff.backoffMillis(RECONNECT_BACKOFF_MILLIS, consecutiveFailures);
                  if (consecutiveFailures > RelayBackoff.ESCALATE_AFTER_CONSECUTIVE_FAILURES
                      && escalated != lastLoggedBackoff) {
                    System.err.printf(
                        "relay: swarm follow %s escalating reconnect backoff to %d ms"
                            + " (%d consecutive failures)%n",
                        host, escalated, consecutiveFailures);
                    lastLoggedBackoff = escalated;
                  }
                } else {
                  consecutiveFailures = 0;
                  lastLoggedBackoff = -1;
                }
                // ALWAYS back off before reconnecting — not only after an exception. A peer with no
                // chain yet (a freshly-deployed swarm before any producer connects) makes the
                // follow
                // RETURN promptly (empty/Done), and reconnecting with no delay would busy-loop (CPU
                // +
                // log spam + connection churn). Rate-limit every reconnect.
                if (!running.getAsBoolean()) {
                  return;
                }
                sleep(RelayBackoff.backoffMillis(RECONNECT_BACKOFF_MILLIS, consecutiveFailures));
              }
            });
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }
}
