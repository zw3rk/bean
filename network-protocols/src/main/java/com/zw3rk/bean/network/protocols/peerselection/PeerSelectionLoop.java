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
package com.zw3rk.bean.network.protocols.peerselection;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * The <b>live, asynchronous</b> peer-selection control loop. Unlike the synchronous {@link
 * PeerSelectionDriver} (a step-at-a-time reference), this dispatches the slow connection operations
 * (connect / activate / deactivate / close / peer-share) to an {@link Executor} (virtual threads in
 * production) so the control thread never blocks on a slow peer, and it tracks the governor's
 * {@code inProgress} sets so it never double-acts on a peer a job is still handling.
 *
 * <p><b>Concurrency model (actor-style).</b> All mutable state — the peer sets, the connection
 * registry, the in-progress sets — is touched <em>only</em> on the single control thread (the one
 * calling {@link #tick()} / {@link #run(long)}). A dispatched job captures its inputs on the
 * control thread, performs its I/O on a worker thread, and posts a {@link Runnable}
 * <em>completion</em> to a thread-safe queue; the control thread drains and runs those completions,
 * so every state mutation is back on the one thread. The completion queue is the only cross-thread
 * structure. This is the deliberate, documented mutable-state exception (cf. {@link
 * PeerSelectionDriver}).
 *
 * <p>Deferred (documented in {@code peer-selection-governor.md}): the timed churn cadence (use
 * {@link #setTargets} on the churn interval), peer-quality metrics, the live ledger-peer source,
 * and DNS resolution. Peer-share is bounded here by an in-flight cap + a tick cooldown — a stand-in
 * for the upstream time-based retry ({@code policyPeerShareRetryTime}).
 */
public final class PeerSelectionLoop {

  /**
   * Give up establishing a peer after this many failed attempts (bounded retry, no back-off yet).
   */
  public static final int MAX_CONNECT_RETRIES = 5;

  /**
   * At most this many PeerSharing requests in flight at once (cf.
   * policyMaxInProgressPeerShareReqs).
   */
  public static final int MAX_PEER_SHARE_IN_FLIGHT = 1;

  /**
   * Ticks to wait after a peer-share before issuing another (tick stand-in for the 900 s retry).
   */
  public static final int PEER_SHARE_COOLDOWN_TICKS = 8;

  /**
   * Cool-off base for an address that failed/dropped — doubles per strike, capped at the ceiling.
   */
  public static final long COOLOFF_BASE_NANOS = CoolOffPolicy.COOLOFF_BASE_NANOS;

  /** Cool-off ceiling — a repeatedly-dead address is held out of re-discovery at most this long. */
  public static final long COOLOFF_MAX_NANOS = CoolOffPolicy.COOLOFF_MAX_NANOS;

  /**
   * Cap on tracked cool-off addresses — bounds memory against a long tail of distinct dead peers.
   */
  public static final int MAX_COOLOFF_ENTRIES = CoolOffPolicy.MAX_COOLOFF_ENTRIES;

  /**
   * A connection up at least this long was productive — its later drop restarts (not escalates) the
   * cool-off; a shorter-lived drop (accept-then-reset, Pattern B) keeps escalating.
   */
  public static final long PRODUCTIVE_UPTIME_NANOS = 10_000_000_000L; // 10 s

  private final ConnectionManager connectionManager;
  private final PeerSelectionPolicy policy;
  private final Executor jobExecutor;
  private final MutablePeerMetrics metrics;

  // --- control-thread-only state ---
  // volatile: {@link #setTargets} may be called from another thread (e.g. a memory-pressure
  // governor
  // shedding connections); the immutable record is published safely and the control thread reads
  // the
  // latest each tick, converging established/active toward it. Advisory — eventual is fine.
  private volatile PeerSelectionTargets targets;
  private final Set<PeerAddress> known = new LinkedHashSet<>();
  private final Set<PeerAddress> established = new LinkedHashSet<>();
  private final Set<PeerAddress> active = new LinkedHashSet<>();
  private final Set<PeerAddress> configuredRoots = new LinkedHashSet<>();
  private final Set<PeerAddress> localRoots = new LinkedHashSet<>();
  private final Map<PeerAddress, PeerConnection> connections = new LinkedHashMap<>();
  private final Map<PeerAddress, Integer> connectFailures = new LinkedHashMap<>();
  // Exponential cool-off keyed by address+port: an address forgotten (after MAX_CONNECT_RETRIES) or
  // reaped is held out of re-discovery for a doubling backoff, so the same dead endpoint
  // re-surfacing
  // via PeerSharing is not immediately re-dialed. Strikes persist across an expiry to escalate a
  // relapse, and reset only when a productive (long-lived) connection finally drops (see the reap).
  // Control-thread-only (like the rest of the loop state).
  private final Map<PeerAddress, Long> cooloffUntilNanos = new LinkedHashMap<>();
  private final Map<PeerAddress, Integer> cooloffStrikes = new LinkedHashMap<>();
  // When each established connection came up — so a reap can tell a productive (long-lived) drop
  // from an accept-then-immediately-reset (Pattern B), and only escalate the latter's cool-off.
  private final Map<PeerAddress, Long> establishedNanos = new LinkedHashMap<>();
  private final Set<PeerAddress> ipPromoteCold = new LinkedHashSet<>();
  private final Set<PeerAddress> ipPromoteWarm = new LinkedHashSet<>();
  private final Set<PeerAddress> ipDemoteHot = new LinkedHashSet<>();
  private final Set<PeerAddress> ipDemoteWarm = new LinkedHashSet<>();
  private int peerSharesInFlight;
  private int peerShareCooldown;

  // --- cross-thread ---
  private final BlockingQueue<Runnable> completions = new LinkedBlockingQueue<>();
  private volatile boolean running;

  /**
   * Live-default loop: picks are metrics-weighted ({@link PeerSelectionPolicy#byQuality} over the
   * loop's own {@link #metrics()}), so flaky peers are deprioritised and the worst are shed first.
   */
  public PeerSelectionLoop(
      ConnectionManager connectionManager,
      PeerSelectionTargets targets,
      Executor jobExecutor,
      Set<PeerAddress> rootPeers,
      Set<PeerAddress> localRoots) {
    this(connectionManager, targets, null, jobExecutor, rootPeers, localRoots);
  }

  /**
   * As the live-default loop, but sharing an external {@link MutablePeerMetrics} so a collaborator
   * (e.g. the capture/follow path) can feed the {@code upstreamyness} delivery signal into the same
   * metrics that drive {@code byQuality}. (The loop still records failures/tepid into it.)
   */
  public PeerSelectionLoop(
      ConnectionManager connectionManager,
      PeerSelectionTargets targets,
      Executor jobExecutor,
      Set<PeerAddress> rootPeers,
      Set<PeerAddress> localRoots,
      MutablePeerMetrics metrics) {
    this(connectionManager, targets, null, jobExecutor, rootPeers, localRoots, metrics);
  }

  /**
   * As above but with an explicit {@code policy} (e.g. {@link PeerSelectionPolicy#deterministic()}
   * for reproducible tests); a {@code null} policy falls back to the metrics-weighted default.
   */
  public PeerSelectionLoop(
      ConnectionManager connectionManager,
      PeerSelectionTargets targets,
      PeerSelectionPolicy policy,
      Executor jobExecutor,
      Set<PeerAddress> rootPeers,
      Set<PeerAddress> localRoots) {
    this(connectionManager, targets, policy, jobExecutor, rootPeers, localRoots, null);
  }

  /** Primary constructor: a {@code null} metrics creates a fresh one (the loop owns it). */
  public PeerSelectionLoop(
      ConnectionManager connectionManager,
      PeerSelectionTargets targets,
      PeerSelectionPolicy policy,
      Executor jobExecutor,
      Set<PeerAddress> rootPeers,
      Set<PeerAddress> localRoots,
      MutablePeerMetrics metrics) {
    this.connectionManager = connectionManager;
    this.targets = targets;
    this.metrics = metrics != null ? metrics : new MutablePeerMetrics();
    this.policy = policy != null ? policy : PeerSelectionPolicy.byQuality(this.metrics);
    this.jobExecutor = jobExecutor;
    Set<PeerAddress> configuredSnapshot = copyRoots(rootPeers, "rootPeers");
    Set<PeerAddress> localSnapshot = copyRoots(localRoots, "localRoots");
    this.configuredRoots.addAll(configuredSnapshot);
    this.localRoots.addAll(localSnapshot);
    this.known.addAll(configuredSnapshot);
    this.known.addAll(localSnapshot);
  }

  /** The live peer-quality observations feeding the metrics-weighted pick policy. */
  public PeerMetrics metrics() {
    return metrics;
  }

  /**
   * Replace the targets (the churn loop / deadline↔sync switch hook, and the memory-pressure
   * governor that sheds/restores connections). The field is {@code volatile}, so this is safe from
   * any thread; the control thread reads the new targets on its next tick and converges
   * established/active to them.
   */
  public void setTargets(PeerSelectionTargets newTargets) {
    this.targets = newTargets;
  }

  /**
   * Enqueue a complete configured/local-root replacement for the control actor.
   *
   * <p>Arguments are copied before enqueueing. Commands share the completion queue, so replacements
   * are applied FIFO with respect to each other and to already-posted job completions. Applying a
   * replacement only updates root classifications and admits its new roots to {@code known};
   * retired roots remain ordinary known/established/active peers, allowing the normal governor
   * target decay to demote or forget them without an abrupt connection close.
   */
  public void replaceRoots(Set<PeerAddress> rootPeers, Set<PeerAddress> newLocalRoots) {
    Set<PeerAddress> configuredSnapshot = copyRoots(rootPeers, "rootPeers");
    Set<PeerAddress> localSnapshot = copyRoots(newLocalRoots, "localRoots");
    completions.add(() -> applyRoots(configuredSnapshot, localSnapshot));
  }

  /** The peer sets + in-progress sets as the immutable snapshot the governor reasons over. */
  public PeerSelectionState snapshot() {
    return new PeerSelectionState(
        known,
        established,
        active,
        localRoots,
        new PeerSelectionState.InProgress(ipPromoteCold, ipPromoteWarm, ipDemoteHot, ipDemoteWarm));
  }

  /**
   * One control-loop iteration: drain completed jobs (applying their state changes), then ask the
   * governor for the next action and dispatch it. Returns {@code true} while there is outstanding
   * work (an action was dispatched, a job is in progress, or completions are pending) — i.e. not
   * yet settled.
   */
  public boolean tick() {
    drainCompletions();
    reapDeadConnections();
    if (peerShareCooldown > 0) {
      peerShareCooldown--;
    }
    Optional<PeerSelectionAction> action =
        PeerSelectionGovernor.decide(snapshot(), targets, policy);
    boolean dispatched = action.isPresent() && dispatch(action.get());
    return dispatched || hasInProgress() || peerSharesInFlight > 0 || !completions.isEmpty();
  }

  /** Run {@link #tick()} until settled or {@code maxTicks} reached; returns the ticks taken. */
  public int runUntilSettled(int maxTicks) {
    int ticks = 0;
    while (ticks < maxTicks && tick()) {
      ticks++;
    }
    return ticks;
  }

  /**
   * Run the control loop on the current thread until {@link #stop()}. When there is outstanding
   * work it blocks for the next completion; when fully settled it parks for {@code idleMillis}
   * before re-evaluating (so a cooled-down peer-share or an external target change is picked up).
   */
  public void run(long idleMillis) {
    running = true;
    while (running) {
      boolean busy = tick();
      try {
        // Wait for the next completion; if settled, just park briefly and re-evaluate.
        Runnable c = completions.poll(busy ? Long.MAX_VALUE : idleMillis, TimeUnit.MILLISECONDS);
        if (c != null) {
          c.run();
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  /** Signal {@link #run(long)} to stop (it exits after its current wait). */
  public void stop() {
    running = false;
    completions.add(() -> {}); // wake the blocking poll
  }

  // ---- dispatch (control thread): mark in-progress + submit the job ----------------------

  private boolean dispatch(PeerSelectionAction action) {
    return switch (action) {
      case PeerSelectionAction.PromoteCold a -> {
        a.peers().forEach(this::submitConnect);
        yield !a.peers().isEmpty();
      }
      case PeerSelectionAction.PromoteWarm a -> {
        a.peers().forEach(this::submitActivate);
        yield !a.peers().isEmpty();
      }
      case PeerSelectionAction.DemoteHot a -> {
        a.peers().forEach(this::submitDeactivate);
        yield !a.peers().isEmpty();
      }
      case PeerSelectionAction.DemoteWarm a -> {
        a.peers().forEach(this::submitClose);
        yield !a.peers().isEmpty();
      }
      case PeerSelectionAction.ForgetCold a -> {
        known.removeAll(a.peers()); // no I/O — apply immediately
        yield true;
      }
      case PeerSelectionAction.RequestPeerShare a -> submitPeerShare(a.amount());
    };
  }

  private void submitConnect(PeerAddress peer) {
    ipPromoteCold.add(peer);
    jobExecutor.execute(
        () -> {
          Optional<PeerConnection> conn = safeConnect(peer);
          completions.add(() -> completeConnect(peer, conn));
        });
  }

  private void submitActivate(PeerAddress peer) {
    PeerConnection conn = connections.get(peer);
    if (conn == null) {
      return;
    }
    ipPromoteWarm.add(peer);
    jobExecutor.execute(
        () -> {
          boolean ok = safeBoolean(conn::activate);
          completions.add(() -> completeActivate(peer, ok));
        });
  }

  private void submitDeactivate(PeerAddress peer) {
    PeerConnection conn = connections.get(peer);
    ipDemoteHot.add(peer);
    jobExecutor.execute(
        () -> {
          if (conn != null) {
            safe(conn::deactivate);
          }
          completions.add(() -> completeDeactivate(peer));
        });
  }

  private void submitClose(PeerAddress peer) {
    PeerConnection conn = connections.get(peer);
    ipDemoteWarm.add(peer);
    jobExecutor.execute(
        () -> {
          if (conn != null) {
            safe(conn::close);
          }
          completions.add(() -> completeClose(peer));
        });
  }

  private boolean submitPeerShare(int amount) {
    if (peerSharesInFlight >= MAX_PEER_SHARE_IN_FLIGHT || peerShareCooldown > 0) {
      return false;
    }
    PeerConnection asker = firstEstablishedConnection();
    if (asker == null) {
      return false;
    }
    peerSharesInFlight++;
    jobExecutor.execute(
        () -> {
          List<PeerAddress> shared = safeShare(asker, amount);
          completions.add(() -> completePeerShare(shared));
        });
    return true;
  }

  // ---- completions (control thread): clear in-progress + apply the move ------------------

  private void completeConnect(PeerAddress peer, Optional<PeerConnection> conn) {
    ipPromoteCold.remove(peer);
    if (conn.isPresent()) {
      connections.put(peer, conn.get());
      established.add(peer);
      connectFailures.remove(peer);
      metrics.clearFailures(peer); // reachable again → restore its quality
      establishedNanos.put(peer, System.nanoTime()); // start its uptime clock (cool-off escalation)
      // NB: the cool-off is NOT cleared on connect/activate — a peer that ACCEPTS then immediately
      // RSTs (Pattern B) passes both without doing real work. It is cleared only when a connection
      // that stayed up a meaningful time finally drops (productive) — see reapDeadConnections.
    } else {
      metrics.recordFailure(peer); // a failing peer is deprioritised by byQuality
      if (connectFailures.merge(peer, 1, Integer::sum) >= MAX_CONNECT_RETRIES) {
        connectFailures.remove(peer);
        metrics.clearFailures(peer);
        // A local root is a permanent bootstrap anchor — never forgotten (so `known` cannot drain
        // to
        // empty and wedge with no peer to retry); it just retries in bursts. Everything else is
        // forgotten + held out of re-discovery for a backoff.
        if (!localRoots.contains(peer)) {
          known.remove(peer);
          coolOff(peer);
        }
      }
    }
  }

  private void completeActivate(PeerAddress peer, boolean ok) {
    ipPromoteWarm.remove(peer);
    if (!ok) {
      // NET6-1: a failed activate must not promote the peer to HOT (active). Demote it back to
      // cold instead: out of the warm (established) set, its connection closed and forgotten, and
      // recorded as a failure so the quality-weighted policy deprioritises it.
      active.remove(peer);
      established.remove(peer);
      PeerConnection conn = connections.remove(peer);
      if (conn != null) {
        safe(conn::close);
      }
      establishedNanos.remove(peer);
      metrics.recordFailure(peer);
      return;
    }
    if (established.contains(peer)) {
      active.add(peer);
      metrics.clearTepid(peer); // fully participating again
    }
  }

  private void completeDeactivate(PeerAddress peer) {
    ipDemoteHot.remove(peer);
    active.remove(peer);
    PeerConnection conn = connections.get(peer);
    if (conn != null && !conn.isAlive()) {
      // The demotion closed the link (a capture link can only stop ChainSync by closing its
      // bearer). That is our own clean close, not a remote drop: forget the connection as
      // completeClose does, so the reap neither records a failure nor cools the peer off. The peer
      // stays known and the governor may redial it. Close the wrapper too: deactivate closes only
      // the innermost link, and the wrappers' bookkeeping (connection cap) runs in close().
      safe(connections.remove(peer)::close);
      established.remove(peer);
      establishedNanos.remove(peer);
      metrics.clearTepid(peer);
      return;
    }
    metrics.markTepid(peer); // just demoted hot→warm → a weaker keep/re-promote candidate
  }

  private void completeClose(PeerAddress peer) {
    ipDemoteWarm.remove(peer);
    connections.remove(peer);
    established.remove(peer);
    active.remove(peer);
    establishedNanos.remove(peer);
    metrics.clearTepid(peer);
  }

  /**
   * Reap connections that dropped on their own ({@link PeerConnection#isAlive()} == false) — free
   * their established/active slot so the loop re-fills, and record a failure so {@code byQuality}
   * deprioritises a peer that keeps dropping us. Runs on the control thread (a {@link #tick()}
   * step); a no-op for connection managers whose connections never self-drop (the default {@code
   * isAlive}).
   */
  private void reapDeadConnections() {
    List<PeerAddress> dead = new ArrayList<>();
    connections.forEach(
        (peer, conn) -> {
          if (!conn.isAlive()) {
            dead.add(peer);
          }
        });
    long now = System.nanoTime();
    for (PeerAddress peer : dead) {
      long uptimeNanos = now - establishedNanos.getOrDefault(peer, now);
      establishedNanos.remove(peer);
      safe(connections.remove(peer)::close); // idempotent — frees the mux if not already
      established.remove(peer);
      active.remove(peer);
      ipPromoteCold.remove(peer);
      ipPromoteWarm.remove(peer);
      ipDemoteHot.remove(peer);
      ipDemoteWarm.remove(peer);
      metrics.recordFailure(peer);
      if (!localRoots.contains(peer)) {
        // A connection that stayed up a meaningful time was productive — restart its backoff at
        // base
        // rather than escalating. An accept-then-immediately-reset (Pattern B, < PRODUCTIVE_UPTIME)
        // keeps its strikes, so it escalates exponentially and stops being hammered.
        if (uptimeNanos >= PRODUCTIVE_UPTIME_NANOS) {
          cooloffStrikes.remove(peer);
        }
        known.remove(peer); // a peer that dropped us is gone from known until re-discovered…
        coolOff(peer); // …held out of re-discovery for a backoff, so we don't immediately re-dial
      }
      // …but a local root stays in known (a permanent bootstrap anchor) and is retried.
    }
  }

  /** Begin (or escalate) an address's cool-off after a dial failure or a drop. */
  private void coolOff(PeerAddress peer) {
    int strikes = cooloffStrikes.merge(peer, 1, Integer::sum);
    long backoff = CoolOffPolicy.backoffNanos(strikes);
    cooloffUntilNanos.put(peer, System.nanoTime() + backoff);
    // Bound memory: an actively dialing node sees a long tail of distinct dead addresses over time,
    // and cooloffStrikes persists across expiry (to escalate a relapse). Cap it — evicting the
    // oldest
    // tracked addresses (insertion order) — so it cannot grow without bound.
    while (cooloffStrikes.size() > MAX_COOLOFF_ENTRIES) {
      PeerAddress oldest = cooloffStrikes.keySet().iterator().next();
      cooloffStrikes.remove(oldest);
      cooloffUntilNanos.remove(oldest);
    }
  }

  /**
   * Test seam: how many addresses the cool-off currently tracks (bounded by MAX_COOLOFF_ENTRIES).
   */
  int cooloffTrackedCount() {
    return cooloffStrikes.size();
  }

  /** Whether an address is still cooling off (prunes its expiry entry once it lapses). */
  private boolean coolingOff(PeerAddress peer, long now) {
    Long until = cooloffUntilNanos.get(peer);
    if (until == null) {
      return false;
    }
    if (until <= now) {
      cooloffUntilNanos.remove(
          peer); // lapsed — eligible again (strikes persist to escalate a relapse)
      return false;
    }
    return true;
  }

  private void completePeerShare(List<PeerAddress> shared) {
    peerSharesInFlight--;
    peerShareCooldown = PEER_SHARE_COOLDOWN_TICKS;
    // PS-1: a peer-shared address is untrusted — admit only routable public ones, so a malicious
    // peer cannot steer us at our own loopback, an internal/RFC1918 host (SSRF), a multicast group,
    // 0.0.0.0, or use us to reflect traffic at a victim (amplification / peer-set poisoning).
    // PS-3: never let peer-shares push `known` past the target — excess is dropped at insert time,
    // so a peer feeding fresh addresses every round cannot inflate `known` (a burst can otherwise
    // outpace ForgetCold's per-tick trim). Roots/local peers are seeded in the constructor and are
    // exempt from both gates.
    long now = System.nanoTime();
    for (PeerAddress peer : shared) {
      if (known.size() >= targets.known()) {
        break;
      }
      // PS-1 public-routable + not currently cooling off (a recently dead/dropped address, by
      // addr+port, is held out so re-discovery doesn't immediately re-dial it).
      if (PublicAddressFilter.isPublic(peer) && !coolingOff(peer, now)) {
        known.add(peer);
      }
    }
  }

  // ---- helpers ----------------------------------------------------------------------------

  private void applyRoots(Set<PeerAddress> configuredSnapshot, Set<PeerAddress> localSnapshot) {
    configuredRoots.clear();
    configuredRoots.addAll(configuredSnapshot);
    localRoots.clear();
    localRoots.addAll(localSnapshot);
    known.addAll(configuredSnapshot);
    known.addAll(localSnapshot);
  }

  private void drainCompletions() {
    Runnable c;
    while ((c = completions.poll()) != null) {
      c.run();
    }
  }

  private boolean hasInProgress() {
    return !ipPromoteCold.isEmpty()
        || !ipPromoteWarm.isEmpty()
        || !ipDemoteHot.isEmpty()
        || !ipDemoteWarm.isEmpty();
  }

  /**
   * An established connection to ask for peers — only one that negotiated PeerSharing (asking a
   * peer that did not RSTs the whole connection), preferring the oldest such (insertion order).
   */
  private PeerConnection firstEstablishedConnection() {
    for (PeerAddress p : established) {
      PeerConnection c = connections.get(p);
      if (c != null && c.isPeerSharingCapable()) {
        return c;
      }
    }
    return null;
  }

  private Optional<PeerConnection> safeConnect(PeerAddress peer) {
    try {
      return connectionManager.connect(peer);
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  private List<PeerAddress> safeShare(PeerConnection conn, int amount) {
    try {
      return conn.sharePeers(amount);
    } catch (RuntimeException e) {
      return List.of();
    }
  }

  private static void safe(Runnable r) {
    try {
      r.run();
    } catch (RuntimeException ignored) {
      // a failed activate/deactivate/close is not fatal to the control loop
    }
  }

  /**
   * Run {@code r}, reporting whether it completed without throwing (NET6-1: an activate that throws
   * must demote the peer instead of promoting it to HOT).
   */
  private static boolean safeBoolean(Runnable r) {
    try {
      r.run();
      return true;
    } catch (RuntimeException ignored) {
      // a failed activate is not fatal to the control loop
      return false;
    }
  }

  private static Set<PeerAddress> copyRoots(Set<PeerAddress> roots, String field) {
    LinkedHashSet<PeerAddress> copy = new LinkedHashSet<>(Objects.requireNonNull(roots, field));
    if (copy.contains(null)) {
      throw new NullPointerException(field + " contains null");
    }
    return Collections.unmodifiableSet(copy);
  }

  // ---- observability ----------------------------------------------------------------------

  public Set<PeerAddress> configuredRoots() {
    return Collections.unmodifiableSet(configuredRoots);
  }

  public Set<PeerAddress> localRoots() {
    return Collections.unmodifiableSet(localRoots);
  }

  public Set<PeerAddress> knownPeers() {
    return Collections.unmodifiableSet(known);
  }

  public Set<PeerAddress> establishedPeers() {
    return Collections.unmodifiableSet(established);
  }

  public Set<PeerAddress> activePeers() {
    return Collections.unmodifiableSet(active);
  }
}
