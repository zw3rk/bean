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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;
import org.junit.jupiter.api.Test;

/**
 * C17: a hot to warm demotion that closes the link (a capture link's only way to stop ChainSync) is
 * the node's own clean close, not a remote drop. The peer must stay in the known set and must not
 * be failure-recorded or cooled off.
 *
 * <p>Rule: ouroboros-network peer selection (not in the cardano-ledger pin or relays tree, so no
 * file:line at a8202cd7f3 / conway-1.22.1.0): a demotion is governor-initiated and never counts as
 * a peer failure; only an unrequested connection loss does.
 */
final class PeerSelectionLoopHotDemotionTest {

  private static final Executor INLINE = Runnable::run;

  private static PeerAddress peer(int n) {
    return new PeerAddress.Ipv4(0x0A000000L + n, 3001);
  }

  /** A link whose deactivate closes it, as {@code RealLink.deactivate} does. */
  private static final class ClosingConn implements PeerConnection {
    final PeerAddress peer;
    final boolean closeOnDeactivate;
    volatile boolean alive = true;
    int deactivated;
    int closes;

    ClosingConn(PeerAddress peer, boolean closeOnDeactivate) {
      this.peer = peer;
      this.closeOnDeactivate = closeOnDeactivate;
    }

    @Override
    public PeerAddress peer() {
      return peer;
    }

    @Override
    public boolean isAlive() {
      return alive;
    }

    @Override
    public boolean isPeerSharingCapable() {
      return false;
    }

    @Override
    public void activate() {}

    @Override
    public void deactivate() {
      deactivated++;
      if (closeOnDeactivate) {
        alive = false;
      }
    }

    @Override
    public List<PeerAddress> sharePeers(int amount) {
      return List.of();
    }

    @Override
    public void close() {
      closes++;
      alive = false;
    }
  }

  private static final class Cm implements ConnectionManager {
    final boolean closeOnDeactivate;
    final Map<PeerAddress, ClosingConn> made = new HashMap<>();

    Cm(boolean closeOnDeactivate) {
      this.closeOnDeactivate = closeOnDeactivate;
    }

    @Override
    public Optional<PeerConnection> connect(PeerAddress p) {
      ClosingConn c = made.get(p);
      if (c != null && !c.alive) {
        return Optional.empty(); // a redial is not the subject of this test
      }
      return Optional.of(made.computeIfAbsent(p, x -> new ClosingConn(x, closeOnDeactivate)));
    }
  }

  private static PeerSelectionLoop demoteOne(Cm cm) {
    Set<PeerAddress> roots = Set.of(peer(1), peer(2));
    PeerSelectionLoop loop =
        new PeerSelectionLoop(
            cm,
            new PeerSelectionTargets(0, 2, 2, 2, 0, 0, 0),
            PeerSelectionPolicy.deterministic(),
            INLINE,
            roots,
            Set.of());
    loop.runUntilSettled(100);
    assertEquals(2, loop.activePeers().size());
    loop.setTargets(new PeerSelectionTargets(0, 2, 2, 1, 0, 0, 0));
    for (int i = 0; i < 3; i++) {
      loop.tick(); // dispatch DemoteHot, drain its completion, run the reap
    }
    return loop;
  }

  @Test
  void aCleanHotDemotionThatClosedTheLinkKeepsThePeerKnown() {
    Cm cm = new Cm(true);
    PeerSelectionLoop loop = demoteOne(cm);
    List<PeerAddress> demoted = new ArrayList<>();
    cm.made.forEach(
        (p, c) -> {
          if (c.deactivated > 0) demoted.add(p);
        });
    assertEquals(1, demoted.size(), "exactly one peer was demoted");
    assertTrue(
        loop.knownPeers().contains(demoted.get(0)),
        "a peer we demoted ourselves is not forgotten or cooled off as a remote drop");
    assertEquals(
        1,
        cm.made.get(demoted.get(0)).closes,
        "the demoted connection is closed so wrapper bookkeeping (connection cap) is released");
  }

  @Test
  void aLinkThatDropsOnItsOwnIsStillReapedAndForgotten() {
    Cm cm = new Cm(false);
    PeerSelectionLoop loop = demoteOne(cm);
    ClosingConn c = cm.made.get(peer(1));
    c.alive = false;
    loop.tick();
    assertTrue(!loop.knownPeers().contains(peer(1)), "a genuine drop still cools the peer off");
  }
}
