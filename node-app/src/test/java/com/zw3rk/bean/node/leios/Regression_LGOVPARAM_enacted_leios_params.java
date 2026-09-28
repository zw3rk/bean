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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.node.genesis.DijkstraGenesis.LeiosGenesisParams;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * L-GOVPARAM (2026-09-21 review): the governed Leios parameters (committee size, τ, EB limits) were
 * read once from the genesis FILE, so an enacted {@code ParameterChange} was ignored — bean kept
 * the old seat table and certified at the old threshold. They now come per epoch from {@link
 * LeiosParamsSchedule}: a change enacted entering epoch {@code e} is in force for {@code e} onwards
 * and for nothing before it.
 */
final class Regression_LGOVPARAM_enacted_leios_params {

  private static final EpochSchedule EPOCHS = EpochSchedule.fromGenesis(86_400);

  private static final long EPOCH_1_FIRST_SLOT = 86_400L;

  /** Genesis: τ = 3/4, committee size 3. */
  private static final LeiosParams GENESIS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4, 3, 10);

  /** Enacted from epoch 1: τ = 4/5, committee size 2. */
  private static final LeiosParams ENACTED =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 4, 5, 2, 10);

  private static final byte[] P0 = pool(0); // bean's own pool
  private static final byte[] P1 = pool(1);
  private static final byte[] P2 = pool(2);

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

  @AfterEach
  void resetPrototype() {
    LeiosPrototype.resetForTesting();
  }

  private static LeiosProducerService service(long epoch, LeiosBlsStakeDistribution dist) {
    LeiosProducerService svc =
        LeiosProducerService.build(
                epoch,
                EPOCHS::epochOf,
                dist,
                LeiosTestStake.operators(List.of(P0)),
                List.of(P0),
                GENESIS,
                new Mempool(new HashMap<>(), null, -1, 1 << 20),
                new LeiosProducerStore())
            .orElseThrow();
    svc.setParamsSource(e -> e >= 1 ? ENACTED : GENESIS);
    return svc;
  }

  /** Bean (100) + P1 (300): P1 alone is exactly 3/4 of 400 — quorum at τ=3/4, not at τ=4/5. */
  private static LeiosBlsStakeDistribution distA() {
    return LeiosTestStake.keyed(List.of(new PoolStake(P0, 100), new PoolStake(P1, 300)));
  }

  private static LeiosBlsStakeDistribution distB() {
    return LeiosTestStake.keyed(
        List.of(new PoolStake(P0, 100), new PoolStake(P1, 300), new PoolStake(P2, 400)));
  }

  /** Announce an RB in {@code epoch}, deliver P1's vote alone, and ask for a certificate. */
  private static boolean certifiesWithP1Alone(long epoch, long announceSlot) {
    LeiosProducerService svc = service(epoch, distA());
    svc.enableDemoWire();
    byte[] rbX = rb(1);
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
    svc.onRbAnnouncement(rbX, announceSlot, eb.id());
    svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(announceSlot, eb.id(), 0));
    svc.sink().ebFetched(eb, List.of(new byte[48]));
    LeiosCommittee committee =
        LeiosProducerService.buildCommitteeState(
                epoch, distA(), LeiosTestStake.operators(List.of(P0)), List.of(P0))
            .orElseThrow()
            .committee();
    byte[] sig = BlsVote.signDemoVote(LeiosTestStake.secretFor(P1), LeiosVoteTally.preimage(rbX));
    svc.onDemoVotes(
        List.of(new DemoLeiosNotify.Vote(rbX, committee.voterId(P1).orElseThrow(), sig)));
    return svc.certifyFor(announceSlot + 11, rbX, announceSlot).isPresent();
  }

  @Test
  @DisplayName("(-) an enacted τ raise is applied: 3/4 of the stake no longer certifies")
  void enactedTauIsApplied() {
    assertFalse(
        certifiesWithP1Alone(1, EPOCH_1_FIRST_SLOT + 100),
        "τ = 4/5 is in force in epoch 1, so P1's 300/400 = 3/4 must not certify; the genesis"
            + " file's 3/4 would");
  }

  @Test
  @DisplayName("(+) before the enactment boundary the genesis τ still holds")
  void genesisTauHoldsBeforeTheBoundary() {
    assertTrue(certifiesWithP1Alone(0, 1_000), "epoch 0 still runs τ = 3/4");
  }

  @Test
  @DisplayName("(+) an enacted committee size seats one epoch later, not at the enactment boundary")
  void enactedCommitteeSizeIsApplied() {
    LeiosPrototype.arm(LeiosPrototype.W36);
    LeiosProducerService svc = service(0, distB());
    assertEquals(3, svc.committeeSize(), "epoch 0: genesis committee size 3 seats all three");
    svc.refreshCommittee(1, distB());
    assertEquals(3, svc.committeeSize(),
        "epoch 1 keeps the size captured with the mark (genesis 3)");
    svc.refreshCommittee(2, distB());
    assertEquals(2, svc.committeeSize(),
        "epoch 2 seats the size enacted entering epoch 1");
  }

  // ---- LeiosParamsSchedule: the overlay itself -----------------------------------------------

  private static final LeiosGenesisParams FILE =
      new LeiosGenesisParams(
          1_000,
          4_000,
          40_000,
          900,
          new Ratio(BigInteger.valueOf(3), BigInteger.valueOf(4)),
          100_000,
          1_000_000,
          1,
          1,
          4_000_000);

  /** {@code {2: 7, 43: size, 44: #6.30([n, d]), 46: txs}} — key 2 is not a Leios key. */
  private static byte[] update(long size, long n, long d, long txs) {
    CborWriter w = new CborWriter().writeMapHeader(4);
    w.writeUInt(2).writeUInt(7);
    w.writeUInt(43).writeUInt(size);
    w.writeUInt(44).writeTag(30).writeArrayHeader(2).writeUInt(n).writeUInt(d);
    w.writeUInt(46).writeUInt(txs);
    return w.toByteArray();
  }

  @Test
  @DisplayName("(+) the schedule takes effect exactly at the entering epoch and folds in order")
  void scheduleTakesEffectAtTheEnteringEpoch() {
    LeiosParamsSchedule s = new LeiosParamsSchedule(FILE, 1_000, 90_112);
    s.enact(5, List.of(update(500, 4, 5, 2_000_000)));
    assertEquals(900, s.paramsFor(4).committeeSize(), "epoch 4 is before the enactment");
    assertEquals(3, s.paramsFor(4).tauNum());
    LeiosParams e5 = s.paramsFor(5);
    assertEquals(500, e5.committeeSize());
    assertEquals(4, e5.tauNum());
    assertEquals(5, e5.tauDen());
    assertEquals(2_000_000, e5.sizeEbTx());
    assertEquals(4, e5.lVote(), "untouched keys keep the genesis value");
    s.enact(8, List.of(update(600, 9, 10, 3_000_000)));
    assertEquals(500, s.paramsFor(7).committeeSize());
    assertEquals(600, s.paramsFor(99).committeeSize());
    // A re-crossing of epoch 5 that enacts nothing clears it; epoch 8's change still stands.
    s.enact(5, List.of());
    assertEquals(900, s.paramsFor(7).committeeSize());
    assertEquals(600, s.paramsFor(8).committeeSize());
  }
}
