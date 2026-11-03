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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The certifying pre-build asks the certify decision AHEAD of the slot ({@link
 * LeiosProducerService#certifyAheadReason}): the same gates as {@code certifyFor}, read-only. Where
 * the slot certifies, the ahead question says so; where a gate refuses, it names the same gate;
 * asking it changes nothing the slot then decides.
 */
final class Regression_certify_ahead_agrees_with_certify_for {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static final EpochSchedule EPOCHS = EpochSchedule.fromGenesis(86_400);

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n * 11 + i + 1);
    }
    return b;
  }

  private static byte[] rb(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 17 + i);
    }
    return b;
  }

  private static final byte[] P0 = pool(0); // bean's own pool

  private static final byte[] P1 = pool(1); // 300 of 400: quorum on its own

  private static LeiosBlsStakeDistribution dist() {
    return LeiosTestStake.keyed(List.of(new PoolStake(P0, 100), new PoolStake(P1, 300)));
  }

  private static LeiosProducerService service() {
    return service(0L);
  }

  /** A producer seated under the committee derived for {@code epoch}. */
  private static LeiosProducerService service(long epoch) {
    LeiosProducerService svc =
        LeiosProducerService.build(
                epoch,
                EPOCHS::epochOf,
                dist(),
                LeiosTestStake.operators(List.of(P0)),
                List.of(P0),
                PARAMS,
                new Mempool(new HashMap<>(), null, -1, 1 << 20),
                new LeiosProducerStore())
            .orElseThrow();
    svc.enableDemoWire();
    return svc;
  }

  private static void announceWithClosure(LeiosProducerService svc, byte[] rbHash, long slot) {
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
    svc.onRbAnnouncement(rbHash, slot, eb.id());
    svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
    svc.sink().ebFetched(eb, List.of(new byte[48]));
  }

  private static void quorum(LeiosProducerService svc, byte[] rbHash) {
    quorum(svc, rbHash, 0L);
  }

  private static void quorum(LeiosProducerService svc, byte[] rbHash, long committeeEpoch) {
    LeiosCommittee committee =
        LeiosProducerService.buildCommitteeState(
                committeeEpoch, dist(), LeiosTestStake.operators(List.of(P0)), List.of(P0))
            .orElseThrow()
            .committee();
    byte[] sig =
        BlsVote.signDemoVote(LeiosTestStake.secretFor(P1), LeiosVoteTally.preimage(rbHash));
    svc.onDemoVotes(
        List.of(new DemoLeiosNotify.Vote(rbHash, committee.voterId(P1).orElseThrow(), sig)));
  }

  /** (+) A ready certificate: ahead says it will certify, and the slot then does. */
  @Test
  void aReadyCertificateIsLikelyAndTheSlotCertifies() {
    LeiosProducerService svc = service();
    byte[] rbX = rb(1);
    announceWithClosure(svc, rbX, 1_000L);
    quorum(svc, rbX);
    assertNull(svc.certifyAheadReason(1_020L, rbX, 1_000L));
    assertNull(svc.certifyAheadReason(1_020L, rbX, 1_000L), "asking twice changes nothing");
    assertTrue(svc.certifyFor(1_020L, rbX, 1_000L).isPresent());
  }

  /** (-) Each refusing gate is named, and the slot refuses too. */
  @Test
  void eachRefusingGateIsNamedAndTheSlotRefusesToo() {
    LeiosProducerService svc = service();
    byte[] rbX = rb(1);
    announceWithClosure(svc, rbX, 1_000L);
    assertEquals("no-quorum", svc.certifyAheadReason(1_020L, rbX, 1_000L));
    assertTrue(svc.certifyFor(1_020L, rbX, 1_000L).isEmpty());
    quorum(svc, rbX);
    long minGap = PARAMS.minCertificationGap();
    String tooFresh = svc.certifyAheadReason(1_000L + minGap - 1, rbX, 1_000L);
    assertTrue(tooFresh != null && tooFresh.startsWith("gap<"), tooFresh);
    assertTrue(svc.certifyFor(1_000L + minGap - 1, rbX, 1_000L).isEmpty());
    byte[] unknown = rb(2);
    assertEquals("parent-not-announcer", svc.certifyAheadReason(1_020L, unknown, 1_000L));
    assertTrue(svc.certifyFor(1_020L, unknown, 1_000L).isEmpty());
    assertEquals("no-parent", svc.certifyAheadReason(1_020L, null, 1_000L));
  }

  /** (-) An announced EB whose closure is not held: no-closure, as at the slot. */
  @Test
  void aClosureNotHeldIsNamed() {
    LeiosProducerService svc = service();
    byte[] rbX = rb(1);
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
    svc.onRbAnnouncement(rbX, 1_000L, eb.id());
    assertEquals("no-closure", svc.certifyAheadReason(1_020L, rbX, 1_000L));
    assertNull(svc.prepareCertifyingClosure(rbX), "nothing held, nothing decoded");
  }

  /**
   * (-) A held closure that does not decode is not pre-decoded: the slot decodes and reports it.
   */
  @Test
  void anUndecodableClosureIsNotPrepared() {
    LeiosProducerService svc = service();
    byte[] rbX = rb(1);
    announceWithClosure(svc, rbX, 1_000L); // a 48-byte zero entry: not a transaction
    assertNull(svc.prepareCertifyingClosure(rbX));
    assertNull(svc.prepareCertifyingClosure(rb(2)), "unknown parent");
  }

  /** (-) An unobtainable certified closure on record: closure-gap first, as at the slot. */
  @Test
  void anUnobtainableClosureGapRefusesFirst() {
    LeiosProducerService svc = service();
    byte[] rbX = rb(1);
    announceWithClosure(svc, rbX, 1_000L);
    quorum(svc, rbX);
    LeiosClosureDivergence divergence = new LeiosClosureDivergence();
    svc.setClosureDivergence(divergence);
    divergence.record(
        LeiosClosureDivergence.Kind.UNOBTAINABLE,
        new com.zw3rk.bean.ledger.conway.LedgerPoint(990L, rb(3)),
        rb(4),
        "test");
    assertEquals("closure-gap", svc.certifyAheadReason(1_020L, rbX, 1_000L));
    assertTrue(svc.certifyFor(1_020L, rbX, 1_000L).isEmpty());
  }

  /**
   * (-) W42: a certificate whose slot crossed into the next epoch is refused (cross-epoch); a
   * committee of another epoch than the parent's is refused (committee-epoch); each as at the slot.
   */
  @Test
  void crossEpochAndCommitteeEpochAreNamed() {
    long announceSlot = 86_380L; // epoch 0
    LeiosProducerService svc = service(1L); // the committee in force was derived for epoch 1
    byte[] rbX = rb(1);
    announceWithClosure(svc, rbX, announceSlot);
    quorum(svc, rbX, 1L);
    assertEquals("committee-epoch", svc.certifyAheadReason(86_399L, rbX, announceSlot));
    assertTrue(svc.certifyFor(86_399L, rbX, announceSlot).isEmpty());
    com.zw3rk.bean.ledger.conway.LeiosPrototype.arm(
        com.zw3rk.bean.ledger.conway.LeiosPrototype.W42);
    try {
      assertEquals("cross-epoch", svc.certifyAheadReason(86_400L, rbX, announceSlot));
      assertTrue(svc.certifyFor(86_400L, rbX, announceSlot).isEmpty());
    } finally {
      com.zw3rk.bean.ledger.conway.LeiosPrototype.resetForTesting();
    }
  }
}
