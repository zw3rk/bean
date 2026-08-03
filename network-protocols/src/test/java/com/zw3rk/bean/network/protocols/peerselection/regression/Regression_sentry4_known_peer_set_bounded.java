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
package com.zw3rk.bean.network.protocols.peerselection.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peerselection.ConnectionManager;
import com.zw3rk.bean.network.protocols.peerselection.PeerConnection;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionDriver;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionPolicy;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionTargets;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Ports SENTRY-4 (lode/reports/2026-07-13-node-relay-sentry-deep-review.md §E) onto the surviving
 * outbound peer-selection surface. The original regression ({@code
 * Regression_sentry4_peerpool_known_bounded}, sentry-protocol module) guarded {@code
 * PeerPool.known}: a dedup set of every distinct address ever offered by PeerSharing gossip,
 * which grew one entry per distinct peer ever seen — a slow unbounded leak on a long-running
 * sentry under PeerSharing churn — because the candidate-backlog cap bounded only the untried
 * queue, not the dedup set itself. {@code PeerPool} belonged to a different owner and was
 * retired wholesale during the three-owner split (commit ef9fb5a77, "refactor(split): retire
 * legacy sentry outbound"); the test was deleted with it and never re-created on this side of
 * the split (2026-07-30 audit, task #9). Same defect shape, same fix shape, different collection.
 *
 * <p>This repository has <em>two</em> outbound peer-selection controllers built on the same
 * {@link com.zw3rk.bean.network.protocols.peerselection.PeerSelectionGovernor}: the live,
 * wired {@code PeerSelectionLoop} (async, dispatched from {@code PeerSelectionRuntime}) — whose
 * {@code completePeerShare} already carries the analogous fix (PS-3: "never let peer-shares push
 * {@code known} past the target — excess is dropped at insert time") — and {@link
 * PeerSelectionDriver},
 * the synchronous reference controller ({@code PeerSelectionDriverTest} exercises it directly; no
 * production wiring references it). {@code PeerSelectionDriver.requestPeerShare} had <b>no such
 * gate</b>: {@code known.addAll(c.sharePeers(amount))} admitted whatever the asked peer returned,
 * unconditionally — {@code amount} only bounds what we <em>request</em>, not what a peer is free
 * to <em>send</em>. Exactly the SENTRY-4 shape: "dormant in production... but real" on a controller
 * this module still ships, compiles, and tests.
 *
 * <p>Confirmed by construction (this test failed red against the pre-fix driver, restored to a
 * passing state after adding the same insert-time {@code targets.known()} cap {@code
 * PeerSelectionLoop} already applies — see {@code PeerSelectionDriver.admitShared}): after
 * establishing one root peer and then processing exactly one {@code RequestPeerShare} action from
 * a peer that answers with far more than it was asked for, {@code known} must not exceed the known
 * target — checked immediately after that one action, before any later {@link
 * PeerSelectionDriver#step()} call's {@code ForgetCold} would have a chance to trim it back down.
 * A test that only inspected the state after {@code runUntilQuiescent} would miss this: the
 * governor's own excess-shedding eventually mops up any overshoot, but the overshoot itself — an
 * unbounded {@code known.addAll} of an attacker-sized reply — is the SENTRY-4 defect, not merely
 * its eventual correction.
 */
final class Regression_sentry4_known_peer_set_bounded {

  /** The operator-configured bootstrap root — the only address this test ever dials. */
  private static PeerAddress root() {
    return new PeerAddress.Ipv4(0x0A000001L, 3001); // 10.0.0.1
  }

  /**
   * A distinct address (10.0.{hi}.{lo}), {@code n} in 0..65535 — 65 536 distinct values without
   * collision, mirroring the original test's "distinct = 100_000" churn against a cap two orders
   * of magnitude smaller. Driver applies no routability filter (that is a separate, PS-1 concern
   * this test does not touch), so any distinct address works.
   */
  private static PeerAddress floodPeer(int n) {
    return new PeerAddress.Ipv4(0x0A000000L + n, 3001);
  }

  /** A connection that always answers PeerSharing with the same fixed flood, ignoring amount. */
  private static final class FloodingConn implements PeerConnection {
    private final PeerAddress peer;
    private final List<PeerAddress> flood;

    FloodingConn(PeerAddress peer, List<PeerAddress> flood) {
      this.peer = peer;
      this.flood = flood;
    }

    @Override
    public PeerAddress peer() {
      return peer;
    }

    @Override
    public void activate() {}

    @Override
    public void deactivate() {}

    @Override
    public List<PeerAddress> sharePeers(int amount) {
      // The defect this ports: a peer is asked for `amount` but is free to answer with far more —
      // the requester must not trust the request size to bound what comes back.
      return flood;
    }

    @Override
    public void close() {}
  }

  /** Only the root ever connects; the flood addresses are never dialed in this test. */
  private static final class RootOnlyCm implements ConnectionManager {
    private final PeerAddress root;
    private final PeerConnection rootConn;

    RootOnlyCm(PeerAddress root, PeerConnection rootConn) {
      this.root = root;
      this.rootConn = rootConn;
    }

    @Override
    public Optional<PeerConnection> connect(PeerAddress peer) {
      return peer.equals(root) ? Optional.of(rootConn) : Optional.empty();
    }
  }

  @Test
  void knownStaysAtTargetRightAfterASinglePeerShareFlood() {
    PeerAddress root = root();
    int floodSize = 65_536;
    List<PeerAddress> flood = new ArrayList<>(floodSize);
    for (int i = 0; i < floodSize; i++) {
      flood.add(floodPeer(i));
    }

    RootOnlyCm cm = new RootOnlyCm(root, new FloodingConn(root, flood));
    // known target 8: established(1) + 7 headroom. The governor asks for 7; the peer answers with
    // 65 536. Only an insert-time cap in requestPeerShare stands between the two.
    PeerSelectionTargets targets = new PeerSelectionTargets(0, 8, 1, 0, 0, 0, 0);
    PeerSelectionDriver driver =
        new PeerSelectionDriver(
            cm, targets, PeerSelectionPolicy.deterministic(), Set.of(root), Set.of());

    // Step 1: known={root}, established=0 < target(1) → PromoteCold(root) → established.
    boolean acted1 = driver.step();
    assertTrue(acted1, "the root is established on the first step");

    // Step 2: known(1) < target(8), established non-empty → the ONE RequestPeerShare action the
    // governor issues this round. This dispatches synchronously inside step() — unlike the live
    // async PeerSelectionLoop, no further decide()/ForgetCold runs until the NEXT step() call, so
    // the overshoot (if any) is directly observable right here.
    boolean acted2 = driver.step();
    assertTrue(acted2, "the peer-share round runs on the second step");

    assertTrue(
        driver.knownPeers().size() <= targets.known(),
        "known must never exceed the target, even right after a single flooding reply (was "
            + driver.knownPeers().size()
            + ")");
    // The gate did admit new peers up to the cap (not merely a no-op) — proves the assertion
    // above is not vacuous.
    assertEquals(
        targets.known(),
        driver.knownPeers().size(),
        "known settles exactly at the target: the root plus as much of the flood as fits");
  }
}
