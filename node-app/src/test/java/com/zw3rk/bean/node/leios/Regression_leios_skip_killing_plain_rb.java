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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The forge veto declines a slot only when the parent announced, the closure is already held, and
 * {@link LeiosProducerService#certifyFor} will not embed. A parent that announced nothing still
 * forges. A missing closure still forges: that child also ends the EB, and it is outside the
 * accepted policy. A ready certificate is embedded, and the skip counter does not move.
 */
final class Regression_leios_skip_killing_plain_rb {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  @Test
  void policyCorners() {
    assertFalse(LeiosProducerService.declineOpenEb(true, true, true));
    assertTrue(LeiosProducerService.declineOpenEb(false, true, true));
    assertFalse(LeiosProducerService.declineOpenEb(false, false, true));
    assertFalse(LeiosProducerService.declineOpenEb(false, true, false));
  }

  @Test
  void defaultForgesThePlainRbLikeUpstream() {
    Harness h = new Harness();
    byte[] rbHash = rb(6);
    h.announceWithClosure(rbHash, 1000);
    ForgeLoop.LeiosCertifySource source = h.svc.certifySource();

    assertTrue(source.certFor(1005, rbHash, 1000).isEmpty());
    assertFalse(source.declinePlainRb(1005, rbHash, 1000), "default OFF: closure held, still forge");
    assertEquals(0, h.svc.killingChildSkips());

    // Gap met, closure held, no votes: the live no-cert-ready case.
    assertTrue(source.certFor(1011, rbHash, 1000).isEmpty());
    assertTrue(h.svc.status().contains("last-skip=no-cert-ready"), h.svc.status());
    assertFalse(source.declinePlainRb(1011, rbHash, 1000), "default OFF: forge the plain RB");
    assertEquals(0, h.svc.killingChildSkips());

    h.svc.setDeclinePlainRb(true);
    assertTrue(source.certFor(1011, rbHash, 1000).isEmpty());
    assertTrue(source.declinePlainRb(1011, rbHash, 1000), "flag ON: decline");
    assertEquals(1, h.svc.killingChildSkips());
  }

  @Test
  void readyCertEmbedsWithTheDeclineOnOrOff() {
    for (boolean on : new boolean[] {false, true}) {
      Harness h = new Harness();
      h.svc.setDeclinePlainRb(on);
      byte[] rbHash = rb(6);
      h.announceWithClosure(rbHash, 1000);
      ForgeLoop.LeiosCertifySource source = h.svc.certifySource();
      h.tip = Optional.of(rbHash);
      h.svc.onForgeTick(1003);
      h.svc.onDemoVotes(List.of(h.remoteVote(rbHash, 0)));
      assertTrue(source.certFor(1011, rbHash, 1000).isPresent(), "decline=" + on);
      assertFalse(source.declinePlainRb(1011, rbHash, 1000), "decline=" + on);
      assertEquals(0, h.svc.killingChildSkips());
    }
  }

  @Test
  void closureHeldWithoutACertDeclinesAndTheOtherGatesDoNot() {
    Harness h = new Harness();
    h.svc.setDeclinePlainRb(true);
    byte[] rbHash = rb(6);
    h.announceWithClosure(rbHash, 1000);
    ForgeLoop.LeiosCertifySource source = h.svc.certifySource();

    assertFalse(source.declinePlainRb(1005, rbHash, 1000), "no paired certifyFor → do not decline");
    assertEquals(0, h.svc.killingChildSkips());

    assertTrue(source.certFor(1005, rbHash, 1000).isEmpty(), "gap is inside the certification floor");
    assertTrue(source.declinePlainRb(1005, rbHash, 1000), "closure held and no cert → decline");
    assertEquals(1, h.svc.killingChildSkips());
    assertTrue(h.svc.status().contains("slot-skips=1"), h.svc.status());
    assertTrue(h.svc.status().contains("last-skip=gap"), h.svc.status());

    byte[] other = rb(7);
    assertTrue(source.certFor(1005, other, 1000).isEmpty());
    assertFalse(source.declinePlainRb(1005, other, 1000), "a parent that did not announce still forges");
    assertEquals(1, h.svc.killingChildSkips());
    assertTrue(h.svc.status().contains("last-skip=parent-not-announcer"), h.svc.status());

    byte[] bare = rb(8);
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(91), 48)));
    h.svc.onRbAnnouncement(bare, 2000, eb.id());
    // Gap is checked before closure, so a too-fresh child is reported as gap, not no-closure.
    // Past the floor the missing closure is the reason, and it is not declined.
    assertTrue(source.certFor(2011, bare, 2000).isEmpty());
    assertFalse(
        source.declinePlainRb(2011, bare, 2000),
        "a missing closure is not this veto; that child still forges");
    assertEquals(1, h.svc.killingChildSkips());
    assertTrue(h.svc.status().contains("last-skip=no-closure"), h.svc.status());

    h.tip = Optional.of(rbHash);
    h.svc.onForgeTick(1003);
    h.svc.onDemoVotes(List.of(h.remoteVote(rbHash, 0)));
    assertTrue(source.certFor(1011, rbHash, 1000).isPresent(), "quorum and gap met → embed");
    assertFalse(source.declinePlainRb(1011, rbHash, 1000), "a ready cert is not declined");
    assertEquals(1, h.svc.killingChildSkips());
    assertTrue(h.svc.status().contains("embeds=1"), h.svc.status());
  }

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n + i);
    }
    return b;
  }

  private static byte[] rb(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 3 + i);
    }
    return b;
  }

  private static final class Harness {
    final byte[] p0 = pool(0);
    final byte[] p1 = pool(40);
    final LeiosProducerService svc;
    Optional<byte[]> tip = Optional.empty();

    Harness() {
      List<PoolStake> dist = List.of(new PoolStake(p0, 100), new PoolStake(p1, 300));
      svc =
          LeiosProducerService.build(
                  0,
                  LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(dist),
                  LeiosTestStake.operators(List.of(p0)),
                  List.of(p0),
                  PARAMS,
                  new Mempool(new HashMap<>(), null, -1, 1 << 20),
                  new LeiosProducerStore())
              .orElseThrow();
      svc.setSelectedTipSupplier(() -> tip);
    }

    void announceWithClosure(byte[] rbHash, long slot) {
      EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
      svc.onRbAnnouncement(rbHash, slot, eb.id());
      svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
      svc.sink().ebFetched(eb, List.of(new byte[48]));
    }

    DemoLeiosNotify.Vote remoteVote(byte[] rbHash, int voterId) {
      byte[] sig =
          BlsVote.signDemoVote(LeiosTestStake.secretFor(p1), LeiosVoteTally.preimage(rbHash));
      return new DemoLeiosNotify.Vote(rbHash, voterId, sig);
    }
  }
}
