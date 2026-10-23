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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;
import org.junit.jupiter.api.Test;

/**
 * NET6-1: a peer whose {@code activate} throws must not be promoted to HOT. The old {@code
 * completeActivate} ignored the outcome and unconditionally added the peer to {@code active}, so a
 * peer that failed to start its heavy protocols still counted as hot — occupying a hot slot while
 * serving nothing. Now the failure demotes the peer back to cold (out of the warm set, connection
 * closed and forgotten, failure recorded).
 */
final class Regression_net6_1_activate_failure_demotes_peer {

  private static final Executor INLINE = Runnable::run;

  private static PeerAddress peer(int n) {
    return new PeerAddress.Ipv4(0x0A000000L + n, 3001);
  }

  /** A connection whose {@code activate} throws when {@code failActivate} is set. */
  private static final class FlakyConn implements PeerConnection {
    final PeerAddress peer;
    final boolean failActivate;
    int closes;

    FlakyConn(PeerAddress peer, boolean failActivate) {
      this.peer = peer;
      this.failActivate = failActivate;
    }

    @Override
    public PeerAddress peer() {
      return peer;
    }

    @Override
    public boolean isAlive() {
      return true;
    }

    @Override
    public boolean isPeerSharingCapable() {
      return false;
    }

    @Override
    public void activate() {
      if (failActivate) {
        throw new RuntimeException("simulated activate failure");
      }
    }

    @Override
    public void deactivate() {}

    @Override
    public List<PeerAddress> sharePeers(int amount) {
      return List.of();
    }

    @Override
    public void close() {
      closes++;
    }
  }

  private static final class Cm implements ConnectionManager {
    final boolean failActivate;
    final Map<PeerAddress, FlakyConn> made = new HashMap<>();

    Cm(boolean failActivate) {
      this.failActivate = failActivate;
    }

    @Override
    public Optional<PeerConnection> connect(PeerAddress p) {
      return Optional.of(made.computeIfAbsent(p, x -> new FlakyConn(x, failActivate)));
    }
  }

  private static PeerSelectionLoop loopFor(Cm cm, PeerAddress peer) {
    return new PeerSelectionLoop(
        cm,
        new PeerSelectionTargets(0, 1, 1, 1, 0, 0, 0),
        PeerSelectionPolicy.deterministic(),
        INLINE,
        Set.of(peer),
        Set.of());
  }

  /**
   * (−) A throwing {@code activate} must not land the peer in HOT: pre-fix {@code completeActivate}
   * promoted unconditionally, so this peer was active despite serving nothing.
   */
  @Test
  void aFailedActivateNeverReachesHot() {
    PeerAddress p = peer(1);
    Cm cm = new Cm(true);
    PeerSelectionLoop loop = loopFor(cm, p);
    loop.tick(); // PromoteCold: connect runs inline, its completion is queued
    loop.tick(); // drains the connect, dispatches PromoteWarm: activate throws inline
    // Retire the warm/hot targets so the pending demotion is the last move and the loop settles
    // on it instead of redialing.
    loop.setTargets(new PeerSelectionTargets(0, 1, 0, 0, 0, 0, 0));
    loop.tick(); // drains the failed activate
    assertTrue(
        !loop.activePeers().contains(p),
        "a peer whose activate threw must not be HOT — pre-fix it was promoted anyway");
    assertTrue(
        !loop.establishedPeers().contains(p),
        "a peer whose activate threw must be demoted out of the warm (established) set");
    assertTrue(loop.knownPeers().contains(p), "the demoted peer stays known (cold), not forgotten");
    assertEquals(
        1, cm.made.get(p).closes, "the failed-activation connection is closed and forgotten");
  }

  /** (+) A clean {@code activate} still promotes the peer to HOT. */
  @Test
  void aSuccessfulActivateStillReachesHot() {
    PeerAddress p = peer(2);
    Cm cm = new Cm(false);
    PeerSelectionLoop loop = loopFor(cm, p);
    loop.runUntilSettled(100);
    assertTrue(loop.activePeers().contains(p), "a healthy peer must still reach HOT");
    assertTrue(loop.establishedPeers().contains(p), "a healthy peer stays warm-established too");
    assertEquals(0, cm.made.get(p).closes, "a healthy peer's connection is not closed");
  }
}
