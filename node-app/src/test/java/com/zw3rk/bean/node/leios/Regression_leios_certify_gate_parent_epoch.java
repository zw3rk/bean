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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The certify gate binds the committee to the ANNOUNCING PARENT's epoch, as the verifier does.
 *
 * <p>Rule: a CertRB is checked against the committee of the parent ledger state, i.e. the epoch of
 * the announcing parent, not of the certifying block. Prototype consensus {@code cbd10033} ({@code
 * Ouroboros/Consensus/Storage/LedgerDB/Forker.hs:596-648}: {@code getLeiosCommittee ls} with {@code
 * ls = ledgerState} of the forker tip, before the certifying block is ticked); bean's {@code
 * LeiosLedgerCertVerifier.verify} uses {@code slotToEpoch(parentSlot)}. Leios is absent from the
 * cardano-ledger pins (a8202cd7f3 and conway-1.22.1.0), so there is no pin/relay difference.
 */
final class Regression_leios_certify_gate_parent_epoch {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  /** The devnet slot→epoch mapping: 86 400-slot epochs from genesis, epoch 1 opening at 86 400. */
  private static final EpochSchedule EPOCHS = EpochSchedule.fromGenesis(86_400);

  private static final long EPOCH_0 = 0L;

  private static final long EPOCH_1 = 1L;

  /** The last slot of epoch 0 — {@code EPOCHS.epochOf} answers 0 here and 1 one slot later. */
  private static final long LAST_SLOT_OF_EPOCH_0 = 86_399L;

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

  private static final byte[] P1 = pool(1); // 300 of 400 — quorum on its own

  private static final byte[] P2 = pool(2);

  /** Committee A: bean (100) + P1 (300). P1 alone is exactly τ = 3/4. */
  private static LeiosBlsStakeDistribution distA() {
    return LeiosTestStake.keyed(List.of(new PoolStake(P0, 100), new PoolStake(P1, 300)));
  }

  /** Committee B: A plus P2 (400) — every seat renumbers and P1 alone is only 300/800. */
  private static LeiosBlsStakeDistribution distB() {
    return LeiosTestStake.keyed(
        List.of(new PoolStake(P0, 100), new PoolStake(P1, 300), new PoolStake(P2, 400)));
  }

  private static Mempool emptyMempool() {
    return new Mempool(new HashMap<>(), null, -1, 1 << 20);
  }

  /** A producer running bean's pool P0, seated under committee A derived for {@code epoch}. */
  private static LeiosProducerService serviceForEpoch(long epoch) {
    return LeiosProducerService.build(
            epoch,
            EPOCHS::epochOf,
            distA(),
            LeiosTestStake.operators(List.of(P0)),
            List.of(P0),
            PARAMS,
            emptyMempool(),
            new LeiosProducerStore())
        .orElseThrow();
  }

  /** Register {@code rbHash} as an announcer at {@code slot} AND hold its EB closure. */
  private static void announceWithClosure(LeiosProducerService svc, byte[] rbHash, long slot) {
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
    svc.onRbAnnouncement(rbHash, slot, eb.id());
    svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
    svc.sink().ebFetched(eb, List.of(new byte[48]));
  }

  /** The committee a distribution yields, from the same construction production uses. */
  private static LeiosCommittee committeeOf(LeiosBlsStakeDistribution dist, long epoch) {
    return LeiosProducerService.buildCommitteeState(
            epoch, dist, LeiosTestStake.operators(List.of(P0)), List.of(P0))
        .orElseThrow()
        .committee();
  }

  /** {@code pool}'s vote for {@code rbHash}, stamped with its seat on {@code committee}. */
  private static DemoLeiosNotify.Vote voteOf(
      byte[] poolId, byte[] rbHash, LeiosCommittee committee) {
    byte[] sig =
        BlsVote.signDemoVote(LeiosTestStake.secretFor(poolId), LeiosVoteTally.preimage(rbHash));
    return new DemoLeiosNotify.Vote(rbHash, committee.voterId(poolId).orElseThrow(), sig);
  }

  /** Fixture: epoch-0 announce, certificate ready, closure held; returns the announcing RB. */
  private static byte[] ready(LeiosProducerService svc, long announceSlot, long committeeEpoch) {
    svc.enableDemoWire();
    byte[] rbX = rb(1);
    announceWithClosure(svc, rbX, announceSlot);
    svc.onDemoVotes(List.of(voteOf(P1, rbX, committeeOf(distA(), committeeEpoch))));
    return rbX;
  }

  /** (-) Red before the fix: the parent announced in epoch 0, the leader slot opens epoch 1. */
  @Test
  @DisplayName("a parent-epoch certificate is embedded at the first slot of the next epoch")
  void parentEpochCertificateIsEmbeddedAcrossTheBoundary() {
    LeiosProducerService svc = serviceForEpoch(EPOCH_0);
    long announceSlot = 86_380L;
    byte[] rbX = ready(svc, announceSlot, EPOCH_0);
    long slot = 86_400L;
    assertEquals(EPOCH_0, EPOCHS.epochOf(announceSlot));
    assertEquals(EPOCH_1, EPOCHS.epochOf(slot));
    assertTrue(
        svc.certifyFor(slot, rbX, announceSlot).isPresent(),
        "the verifier uses the committee of the announcing parent's epoch (0), which is the one"
            + " in force, so the certificate is valid for peers");
  }

  /**
   * (+) Neighbour: a committee of the child's epoch does not certify a parent of the epoch before.
   */
  @Test
  @DisplayName("a committee of another epoch than the parent's is still refused")
  void committeeOfAnotherEpochThanTheParentIsRefused() {
    LeiosProducerService svc = serviceForEpoch(EPOCH_1);
    long announceSlot = 86_380L;
    byte[] rbX = ready(svc, announceSlot, EPOCH_1);
    assertTrue(
        svc.certifyFor(86_400L, rbX, announceSlot).isEmpty(),
        "committee epoch 1, parent epoch 0: peers verify against epoch 0's committee");
  }

  /** (+) Neighbour: same epoch still embeds. */
  @Test
  @DisplayName("a same-epoch certificate is still embedded")
  void sameEpochStillEmbeds() {
    LeiosProducerService svc = serviceForEpoch(EPOCH_0);
    long announceSlot = 86_380L;
    byte[] rbX = ready(svc, announceSlot, EPOCH_0);
    assertTrue(svc.certifyFor(86_391L, rbX, announceSlot).isPresent());
  }

  /**
   * (+) An identical committee relabelled to epoch 1 still certifies a parent announced in epoch 0.
   *
   * <p>The relabel keeps the content, so the certificate verifies under epoch 0's committee at a
   * peer ({@code LeiosLedgerCertVerifier.verify}, {@code slotToEpoch(parentSlot)}; prototype {@code
   * cbd10033} {@code Forker.hs:596-648}). Red before the content-validity range: the label alone
   * says epoch 1 and the gate refused a valid certificate.
   */
  @Test
  @DisplayName(
      "a committee relabelled for the next epoch still certifies a parent of the epoch before")
  void relabelledIdenticalCommitteeStillCertifiesTheEarlierParent() {
    LeiosProducerService svc = serviceForEpoch(EPOCH_0);
    long announceSlot = 86_380L;
    byte[] rbX = ready(svc, announceSlot, EPOCH_0);
    org.junit.jupiter.api.Assertions.assertFalse(svc.refreshCommittee(EPOCH_1, distA()));
    assertEquals(EPOCH_1, svc.currentCommitteeState().sourceEpoch());
    assertTrue(
        svc.certifyFor(86_407L, rbX, announceSlot).isPresent(),
        "identical content, valid under epoch 0 for peers: embed");
  }
}
