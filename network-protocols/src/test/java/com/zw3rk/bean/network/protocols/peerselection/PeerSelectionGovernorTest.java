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

import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionAction.DemoteHot;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionAction.DemoteWarm;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionAction.ForgetCold;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionAction.PromoteCold;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionAction.PromoteWarm;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionAction.RequestPeerShare;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Decision-core tests for {@link PeerSelectionGovernor}: each guard + priority + convergence. */
final class PeerSelectionGovernorTest {

  private static final PeerSelectionPolicy POLICY = PeerSelectionPolicy.deterministic();

  private static PeerAddress peer(int n) {
    return new PeerAddress.Ipv4(0x0A000000L + n, 3001);
  }

  private static Set<PeerAddress> peers(int... ns) {
    Set<PeerAddress> s = new LinkedHashSet<>();
    for (int n : ns) {
      s.add(peer(n));
    }
    return s;
  }

  private static PeerSelectionTargets targets(int known, int established, int active) {
    return new PeerSelectionTargets(0, known, established, active, 0, 0, 0);
  }

  private static Optional<PeerSelectionAction> decide(
      PeerSelectionState s, PeerSelectionTargets t) {
    return PeerSelectionGovernor.decide(s, t, POLICY);
  }

  @Test
  void belowEstablishedPromotesColdAtBootstrap() {
    PeerSelectionState s = PeerSelectionState.of(peers(1, 2, 3, 4, 5), Set.of(), Set.of());
    assertEquals(
        Optional.of(new PromoteCold(peers(1, 2, 3))), decide(s, targets(5, 3, 2))); // pick first 3
  }

  @Test
  void belowActivePromotesWarm() {
    PeerSelectionState s = PeerSelectionState.of(peers(1, 2, 3), peers(1, 2, 3), peers(1));
    assertEquals(Optional.of(new PromoteWarm(peers(2))), decide(s, targets(3, 3, 2)));
  }

  @Test
  void aboveActiveDemotesHotButNeverLocalRoots() {
    PeerSelectionState s =
        PeerSelectionState.of(peers(1, 2, 3), peers(1, 2, 3), peers(1, 2, 3))
            .withLocalRoots(peers(1));
    // active 3 > target 1; local root p1 is protected, so demote p2 and p3.
    assertEquals(Optional.of(new DemoteHot(peers(2, 3))), decide(s, targets(3, 3, 1)));
  }

  @Test
  void aboveEstablishedDemotesWarm() {
    PeerSelectionState s = PeerSelectionState.of(peers(1, 2, 3, 4), peers(1, 2, 3, 4), peers(1));
    // established 4 > target 2; warm = {2,3,4}; demote the first two.
    assertEquals(Optional.of(new DemoteWarm(peers(2, 3))), decide(s, targets(4, 2, 2)));
  }

  @Test
  void aboveKnownForgetsColdButNeverLocalRoots() {
    PeerSelectionState s =
        PeerSelectionState.of(peers(1, 2, 3, 4, 5), peers(1), Set.of()).withLocalRoots(peers(2));
    // known 5 > target 3; cold = {2,3,4,5}, p2 is a protected local root → forget {3,4}.
    assertEquals(Optional.of(new ForgetCold(peers(3, 4))), decide(s, targets(3, 1, 0)));
  }

  @Test
  void belowKnownRequestsPeerShareWhenThereIsSomeoneToAsk() {
    PeerSelectionState s = PeerSelectionState.of(peers(1, 2), peers(1), Set.of());
    assertEquals(Optional.of(new RequestPeerShare(3)), decide(s, targets(5, 1, 0))); // 5 - 2
  }

  @Test
  void belowKnownWithNoEstablishedFallsThroughToConnect() {
    // No established peers to ask → no peer-share; connect to cold (root) peers instead.
    PeerSelectionState s = PeerSelectionState.of(peers(1, 2), Set.of(), Set.of());
    assertEquals(Optional.of(new PromoteCold(peers(1, 2))), decide(s, targets(5, 3, 0)));
  }

  @Test
  void inProgressPromotionCoversTheGap() {
    // established 0, target 3, but 3 cold peers already being promoted → no new PromoteCold.
    PeerSelectionState s =
        PeerSelectionState.of(peers(1, 2, 3), Set.of(), Set.of())
            .withInProgress(
                new PeerSelectionState.InProgress(peers(1, 2, 3), Set.of(), Set.of(), Set.of()));
    assertEquals(Optional.empty(), decide(s, targets(3, 3, 0)));
  }

  @Test
  void quiescentWhenWithinTarget() {
    PeerSelectionState s = PeerSelectionState.of(peers(1, 2), peers(1, 2), peers(1, 2));
    assertEquals(Optional.empty(), decide(s, targets(2, 2, 2)));
  }

  @Test
  void convergesToTargetsOverTicks() {
    // 10 known cold peers; drive the loop until quiescent, applying each action.
    PeerSelectionState s =
        PeerSelectionState.of(peers(1, 2, 3, 4, 5, 6, 7, 8, 9, 10), Set.of(), Set.of());
    PeerSelectionTargets t = targets(10, 4, 2);
    for (int i = 0; i < 50; i++) {
      Optional<PeerSelectionAction> a = decide(s, t);
      if (a.isEmpty()) {
        break;
      }
      s = apply(s, a.get());
    }
    assertTrue(decide(s, t).isEmpty(), "governor reaches a quiescent state");
    assertEquals(4, s.established().size(), "established converges to target");
    assertEquals(2, s.active().size(), "active converges to target");
  }

  /**
   * Apply an action to the set-state (the driver's job; modelled here for the convergence test).
   */
  private static PeerSelectionState apply(PeerSelectionState s, PeerSelectionAction a) {
    Set<PeerAddress> known = new LinkedHashSet<>(s.known());
    Set<PeerAddress> est = new LinkedHashSet<>(s.established());
    Set<PeerAddress> act = new LinkedHashSet<>(s.active());
    switch (a) {
      case PromoteCold pc -> est.addAll(pc.peers()); // cold → warm (now established)
      case PromoteWarm pw -> act.addAll(pw.peers()); // warm → hot (now active)
      case DemoteHot dh -> act.removeAll(dh.peers()); // hot → warm
      case DemoteWarm dw -> est.removeAll(dw.peers()); // warm → cold
      case ForgetCold fc -> known.removeAll(fc.peers()); // drop from known
      case RequestPeerShare ignored -> {
        /* no set change in this model */
      }
    }
    return new PeerSelectionState(known, est, act, s.localRoots(), s.inProgress());
  }
}
