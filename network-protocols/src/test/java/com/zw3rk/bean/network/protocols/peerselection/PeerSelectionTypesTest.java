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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Value-type tests for the peer-selection governor: targets, churn, state derivation, pick policy.
 */
final class PeerSelectionTypesTest {

  private static PeerAddress peer(int n) {
    return new PeerAddress.Ipv4(0x0A000000L + n, 3001);
  }

  private static Set<PeerAddress> peers(int... ns) {
    Set<PeerAddress> s = new java.util.LinkedHashSet<>();
    for (int n : ns) {
      s.add(peer(n));
    }
    return s;
  }

  // ---- PeerSelectionTargets ---------------------------------------------------------------

  @Test
  void deadlineAndSyncDefaultsMatchUpstream() {
    PeerSelectionTargets d = PeerSelectionTargets.defaultDeadline();
    assertEquals(60, d.root());
    assertEquals(150, d.known());
    assertEquals(30, d.established());
    assertEquals(20, d.active());
    assertEquals(15, d.knownBig());
    assertEquals(10, d.establishedBig());
    assertEquals(5, d.activeBig());

    PeerSelectionTargets s = PeerSelectionTargets.defaultSync();
    assertEquals(0, s.root());
    assertEquals(150, s.known());
    assertEquals(10, s.established());
    assertEquals(5, s.active());
    assertEquals(100, s.knownBig());
    assertEquals(40, s.establishedBig());
    assertEquals(30, s.activeBig());
  }

  @Test
  void targetsEnforceOrderingInvariant() {
    // active > established
    assertThrows(
        IllegalArgumentException.class, () -> new PeerSelectionTargets(0, 10, 3, 5, 0, 0, 0));
    // established > known
    assertThrows(
        IllegalArgumentException.class, () -> new PeerSelectionTargets(0, 5, 10, 2, 0, 0, 0));
    // root > known
    assertThrows(
        IllegalArgumentException.class, () -> new PeerSelectionTargets(20, 5, 3, 2, 0, 0, 0));
    // active over the hard cap (100)
    assertThrows(
        IllegalArgumentException.class, () -> new PeerSelectionTargets(0, 500, 200, 150, 0, 0, 0));
  }

  // ---- Churn ------------------------------------------------------------------------------

  @Test
  void decreaseRemovesTwentyPercentAtLeastOne() {
    assertEquals(16, Churn.decrease(20)); // 20 - max(1, 4) = 16
    assertEquals(2, Churn.decrease(3)); // 3 - max(1, 0) = 2 (at least 1)
    assertEquals(0, Churn.decrease(1)); // 1 - 1 = 0
    assertEquals(0, Churn.decrease(0)); // never below 0
    assertEquals(10, Churn.decreaseWithMin(10, 20)); // min-decrease dominates 20% (4): 20 - 10
  }

  @Test
  void churnReducePropagatesDownward() {
    // From deadline (active 20, established 30, known 150): each tier −20%, the upper drop feeding
    // the lower as its minimum. active 20→16 (−4); established 30→24 (−6 ≥ 4); known 150→120 (−30 ≥
    // 6).
    PeerSelectionTargets reduced = Churn.reduce(PeerSelectionTargets.defaultDeadline());
    assertEquals(16, reduced.active());
    assertEquals(24, reduced.established());
    assertEquals(120, reduced.known());
  }

  // ---- PeerSelectionState -----------------------------------------------------------------

  @Test
  void stateDerivesColdWarmHotAndStatus() {
    PeerSelectionState s = PeerSelectionState.of(peers(1, 2, 3, 4), peers(1, 2, 3), peers(1));
    assertEquals(peers(4), s.cold());
    assertEquals(peers(2, 3), s.warm());
    assertEquals(peers(1), s.hot());
    assertEquals(PeerStatus.HOT, s.status(peer(1)));
    assertEquals(PeerStatus.WARM, s.status(peer(2)));
    assertEquals(PeerStatus.COLD, s.status(peer(4)));
    assertEquals(PeerStatus.COLD, s.status(peer(99))); // unknown peer reads as cold
  }

  @Test
  void stateRejectsBrokenNesting() {
    // established not a subset of known
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PeerSelectionState(
                peers(1), peers(1, 2), Set.of(), Set.of(), PeerSelectionState.InProgress.none()));
    // active not a subset of established
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PeerSelectionState(
                peers(1, 2), peers(1), peers(2), Set.of(), PeerSelectionState.InProgress.none()));
    // local roots not a subset of known
    assertThrows(
        IllegalArgumentException.class,
        () -> PeerSelectionState.of(peers(1), Set.of(), Set.of()).withLocalRoots(peers(2)));
  }

  // ---- PeerSelectionPolicy ----------------------------------------------------------------

  @Test
  void deterministicPolicyPicksFirstNInStableOrder() {
    PeerSelectionPolicy p = PeerSelectionPolicy.deterministic();
    PeerSelectionPolicy.Pick w =
        PeerSelectionPolicy.Pick.WORST; // ignored by the deterministic policy
    assertEquals(peers(1, 2), p.pick(w, peers(5, 3, 1, 4, 2), 2)); // lowest two by stable order
    assertEquals(Set.of(), p.pick(w, peers(1, 2), 0));
    assertEquals(Set.of(), p.pick(w, Set.of(), 3));
    assertEquals(peers(1, 2), p.pick(w, peers(1, 2), 5)); // count over size → all
  }

  @Test
  void deterministicPolicyOrdersIpv4BeforeIpv6() {
    PeerAddress v4 = new PeerAddress.Ipv4(0xFFFFFFFFL, 65535); // a "large" IPv4
    PeerAddress v6 = new PeerAddress.Ipv6(0L, 0L, 0L, 0L, 0); // a "small" IPv6
    Set<PeerAddress> pick =
        PeerSelectionPolicy.deterministic().pick(PeerSelectionPolicy.Pick.BEST, Set.of(v6, v4), 1);
    assertTrue(pick.contains(v4), "IPv4 sorts before IPv6 regardless of word values");
  }

  @Test
  void byQualityPicksWorstToRemoveAndBestToAdd() {
    MutablePeerMetrics metrics = new MutablePeerMetrics();
    metrics.recordFailure(peer(2)); // peer 2 has failed once → lowest quality
    metrics.recordFailure(peer(2));
    metrics.markTepid(peer(3)); // peer 3 is tepid → below pristine peers 1 and 4
    PeerSelectionPolicy p = PeerSelectionPolicy.byQuality(metrics);

    // WORST (e.g. forget/demote): the most-failed peer first, then the tepid one.
    assertEquals(peers(2, 3), p.pick(PeerSelectionPolicy.Pick.WORST, peers(1, 2, 3, 4), 2));
    // BEST (e.g. promote): the pristine peers (1, 4) first — never the failed/tepid ones.
    assertEquals(peers(1, 4), p.pick(PeerSelectionPolicy.Pick.BEST, peers(1, 2, 3, 4), 2));
  }
}
