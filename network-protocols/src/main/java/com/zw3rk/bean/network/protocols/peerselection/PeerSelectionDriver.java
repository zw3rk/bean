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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Drives the pure {@link PeerSelectionGovernor} against a real {@link ConnectionManager}: it holds
 * the live peer sets, asks the governor for the next action, performs the corresponding connection
 * operation, and updates the sets — the control loop that turns decisions into connections. New
 * peers enter the known set from the configured roots and from PeerSharing replies (and, once
 * wired, from ledger peers).
 *
 * <p><b>Mutable, single-threaded by contract.</b> Like the upstream governor (a single decision
 * loop) — and bean's mempool / chain-db volatile state — the driver owns evolving mutable state
 * (the peer sets + the connection registry), so it is <em>not</em> thread-safe and must be run from
 * one control thread. This is the documented, deliberate exception to the immutable-data default:
 * the governor's <em>decision</em> is pure; only this driver mutates.
 *
 * <p>This first cut is <b>synchronous</b> — {@link #step()} completes each connection operation
 * inline (so the governor's {@code inProgress} sets stay empty). A connection that fails to
 * establish is retried up to {@link #MAX_CONNECT_RETRIES} times across ticks, then forgotten (a
 * bounded stand-in for the upstream exponential back-off). The async job loop, timed churn cadence,
 * and peer-quality metrics are documented refinements (see {@code peer-selection-governor.md}).
 *
 * <p><b>SENTRY-4:</b> {@link #admitShared} caps PeerSharing admission at the known target — a
 * peer is asked for {@code amount} addresses but is free to answer with more, so the cap is
 * checked at insert time rather than trusted to the request size (mirrors the live async {@code
 * PeerSelectionLoop.completePeerShare}'s PS-3 gate; see the {@code regression} package's {@code
 * Regression_sentry4_known_peer_set_bounded}).
 */
public final class PeerSelectionDriver {

  /**
   * Give up establishing a peer after this many failed attempts (bounded retry, no back-off yet).
   */
  public static final int MAX_CONNECT_RETRIES = 5;

  private final ConnectionManager connectionManager;
  private PeerSelectionTargets targets;
  private final PeerSelectionPolicy policy;

  private final Set<PeerAddress> known = new LinkedHashSet<>();
  private final Set<PeerAddress> established = new LinkedHashSet<>();
  private final Set<PeerAddress> active = new LinkedHashSet<>();
  private final Set<PeerAddress> localRoots;
  private final Map<PeerAddress, PeerConnection> connections = new LinkedHashMap<>();
  private final Map<PeerAddress, Integer> connectFailures = new LinkedHashMap<>();

  public PeerSelectionDriver(
      ConnectionManager connectionManager,
      PeerSelectionTargets targets,
      PeerSelectionPolicy policy,
      Set<PeerAddress> rootPeers,
      Set<PeerAddress> localRoots) {
    this.connectionManager = connectionManager;
    this.targets = targets;
    this.policy = policy;
    this.localRoots = new LinkedHashSet<>(localRoots);
    this.known.addAll(rootPeers);
    this.known.addAll(localRoots); // local roots are always known
  }

  /**
   * Replace the targets — the hook the churn loop (reduce → restore) and the deadline/sync mode
   * switch use to drive the governor without rebuilding the driver. Lowering a target makes the
   * next {@link #step()}s demote/forget down to it; raising it makes them re-grow.
   */
  public void setTargets(PeerSelectionTargets newTargets) {
    this.targets = newTargets;
  }

  /** The current peer sets as an immutable snapshot the governor reasons over. */
  public PeerSelectionState snapshot() {
    return new PeerSelectionState(
        known, established, active, localRoots, PeerSelectionState.InProgress.none());
  }

  /**
   * Perform the governor's next decision, mutating the live sets. Returns {@code false} when the
   * governor is quiescent (within target) — nothing was done.
   */
  public boolean step() {
    Optional<PeerSelectionAction> decision =
        PeerSelectionGovernor.decide(snapshot(), targets, policy);
    if (decision.isEmpty()) {
      return false;
    }
    switch (decision.get()) {
      case PeerSelectionAction.PromoteCold a -> a.peers().forEach(this::establish);
      case PeerSelectionAction.PromoteWarm a -> a.peers().forEach(this::activate);
      case PeerSelectionAction.DemoteHot a -> a.peers().forEach(this::deactivate);
      case PeerSelectionAction.DemoteWarm a -> a.peers().forEach(this::closePeer);
      case PeerSelectionAction.ForgetCold a -> known.removeAll(a.peers());
      case PeerSelectionAction.RequestPeerShare a -> requestPeerShare(a.amount());
    }
    return true;
  }

  /** Run {@link #step()} until the governor is quiescent or {@code maxSteps} is reached. */
  public int runUntilQuiescent(int maxSteps) {
    int steps = 0;
    while (steps < maxSteps && step()) {
      steps++;
    }
    return steps;
  }

  // ---- transitions ------------------------------------------------------------------------

  private void establish(PeerAddress peer) {
    Optional<PeerConnection> conn = connectionManager.connect(peer);
    if (conn.isPresent()) {
      connections.put(peer, conn.get());
      established.add(peer);
      connectFailures.remove(peer);
    } else if (connectFailures.merge(peer, 1, Integer::sum) >= MAX_CONNECT_RETRIES) {
      known.remove(peer); // give up after repeated failures (bounded retry)
      connectFailures.remove(peer);
    }
  }

  private void activate(PeerAddress peer) {
    PeerConnection c = connections.get(peer);
    if (c != null) {
      c.activate();
      active.add(peer);
    }
  }

  private void deactivate(PeerAddress peer) {
    PeerConnection c = connections.get(peer);
    if (c != null) {
      c.deactivate();
    }
    active.remove(peer); // hot → warm (connection stays established)
  }

  private void closePeer(PeerAddress peer) {
    PeerConnection c = connections.remove(peer);
    if (c != null) {
      c.close();
    }
    established.remove(peer); // warm → cold (still known)
    active.remove(peer);
  }

  private void requestPeerShare(int amount) {
    // Ask one established peer; its replies join the known set as cold peers.
    for (PeerAddress asker : established) {
      PeerConnection c = connections.get(asker);
      if (c != null) {
        admitShared(c.sharePeers(amount));
        return;
      }
    }
  }

  /**
   * Admit PeerSharing replies into {@code known}, capped at the known target (SENTRY-4 — cf. the
   * live async {@code PeerSelectionLoop.completePeerShare}'s PS-3 gate): checked at insert time,
   * so a peer that is asked for {@code amount} addresses but answers with far more cannot inflate
   * {@code known} past target regardless of the reply size.
   */
  private void admitShared(List<PeerAddress> shared) {
    for (PeerAddress peer : shared) {
      if (known.size() >= targets.known()) {
        break;
      }
      known.add(peer);
    }
  }

  // ---- observability ----------------------------------------------------------------------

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
