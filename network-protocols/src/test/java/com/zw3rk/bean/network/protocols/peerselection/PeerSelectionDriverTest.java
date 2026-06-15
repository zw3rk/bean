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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Drives the {@link PeerSelectionGovernor} through {@link PeerSelectionDriver} against an in-memory
 * fake {@link ConnectionManager}, asserting the control loop: convergence (establish + activate to
 * target), PeerSharing growth, bounded-retry-then-forget on failure, and demotion (deactivate +
 * close) when targets drop.
 */
final class PeerSelectionDriverTest {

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

  // ---- fakes ------------------------------------------------------------------------------

  private static final class FakeConn implements PeerConnection {
    final PeerAddress peer;
    final List<PeerAddress> shareResult;
    int activated;
    int deactivated;
    int closed;

    FakeConn(PeerAddress peer, List<PeerAddress> shareResult) {
      this.peer = peer;
      this.shareResult = shareResult;
    }

    @Override
    public PeerAddress peer() {
      return peer;
    }

    @Override
    public void activate() {
      activated++;
    }

    @Override
    public void deactivate() {
      deactivated++;
    }

    @Override
    public List<PeerAddress> sharePeers(int amount) {
      return shareResult;
    }

    @Override
    public void close() {
      closed++;
    }
  }

  private static final class FakeCm implements ConnectionManager {
    final Set<PeerAddress> failing;
    final List<PeerAddress> shareResult;
    final Map<PeerAddress, Integer> attempts = new HashMap<>();
    final Map<PeerAddress, FakeConn> made = new HashMap<>();

    FakeCm(Set<PeerAddress> failing, List<PeerAddress> shareResult) {
      this.failing = failing;
      this.shareResult = shareResult;
    }

    @Override
    public Optional<PeerConnection> connect(PeerAddress peer) {
      attempts.merge(peer, 1, Integer::sum);
      if (failing.contains(peer)) {
        return Optional.empty();
      }
      FakeConn c = new FakeConn(peer, shareResult);
      made.put(peer, c);
      return Optional.of(c);
    }
  }

  // ---- tests ------------------------------------------------------------------------------

  @Test
  void convergesByEstablishingAndActivatingToTarget() {
    FakeCm cm = new FakeCm(Set.of(), List.of());
    PeerSelectionDriver driver =
        new PeerSelectionDriver(
            cm,
            targets(6, 4, 2),
            PeerSelectionPolicy.deterministic(),
            peers(1, 2, 3, 4, 5, 6),
            Set.of());

    driver.runUntilQuiescent(100);

    assertEquals(4, driver.establishedPeers().size(), "established reaches target");
    assertEquals(2, driver.activePeers().size(), "active reaches target");
    // Exactly the 2 active peers were activated on their connections.
    long activated = cm.made.values().stream().filter(c -> c.activated > 0).count();
    assertEquals(2, activated);
  }

  @Test
  void peerShareGrowsTheKnownSet() {
    // Start with 2 root peers; once one is established, PeerSharing returns three fresh peers.
    FakeCm cm = new FakeCm(Set.of(), List.copyOf(peers(10, 11, 12)));
    PeerSelectionDriver driver =
        new PeerSelectionDriver(
            cm, targets(5, 3, 0), PeerSelectionPolicy.deterministic(), peers(1, 2), Set.of());

    driver.runUntilQuiescent(100);

    assertTrue(
        driver.knownPeers().containsAll(peers(10, 11, 12)), "shared peers joined the known set");
    assertEquals(5, driver.knownPeers().size());
    assertEquals(
        3, driver.establishedPeers().size(), "established reaches target from the grown set");
  }

  @Test
  void failingPeerIsRetriedThenForgotten() {
    FakeCm cm = new FakeCm(peers(2), List.of()); // peer 2 never connects
    PeerSelectionDriver driver =
        new PeerSelectionDriver(
            cm, targets(3, 2, 0), PeerSelectionPolicy.deterministic(), peers(1, 2, 3), Set.of());

    driver.runUntilQuiescent(100);

    assertFalse(driver.knownPeers().contains(peer(2)), "a peer that never connects is forgotten");
    assertEquals(
        PeerSelectionDriver.MAX_CONNECT_RETRIES,
        cm.attempts.get(peer(2)),
        "it was retried exactly MAX_CONNECT_RETRIES times before being forgotten");
    assertEquals(peers(1, 3), driver.establishedPeers(), "the reachable peers are established");
  }

  @Test
  void loweringTargetsDemotesAndCloses() {
    FakeCm cm = new FakeCm(Set.of(), List.of());
    PeerSelectionDriver driver =
        new PeerSelectionDriver(
            cm, targets(4, 4, 4), PeerSelectionPolicy.deterministic(), peers(1, 2, 3, 4), Set.of());
    driver.runUntilQuiescent(100);
    assertEquals(4, driver.activePeers().size());

    // Drop the active target → two hot peers are deactivated (hot → warm).
    driver.setTargets(targets(4, 4, 2));
    driver.runUntilQuiescent(100);
    assertEquals(2, driver.activePeers().size());
    assertEquals(4, driver.establishedPeers().size(), "deactivated peers stay established (warm)");
    assertEquals(2, cm.made.values().stream().filter(c -> c.deactivated > 0).count());

    // Drop the established target → two warm peers are closed (warm → cold).
    driver.setTargets(targets(4, 2, 2));
    driver.runUntilQuiescent(100);
    assertEquals(2, driver.establishedPeers().size());
    assertEquals(2, cm.made.values().stream().filter(c -> c.closed > 0).count());
    assertEquals(4, driver.knownPeers().size(), "closed peers return to cold, still known");
  }
}
