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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The forge's announcement→certification gap stopped being a compiled constant in {@code
 * prototype-2026w36}. Under w35 upstream hardcodes {@code minCertificationGap = 10}; under w36 the
 * same function derives it from the governed period lengths and the era's slot length
 * (ouroboros-consensus {@code 5ed44e5f25b3abb42425d0a6e44947d9fb6f6295}, {@code
 * ouroboros-consensus/src/ouroboros-consensus/LeiosDemoTypes.hs:2145-2159}), and the musashi-shaped
 * values make it 47.
 *
 * <p>Reading the constant where the network reads a parameter certifies EBs the network considers
 * too fresh: the block carries a certificate its peers reject, and the leader slot is lost. So the
 * certify gate reads the gap off the params it was built with.
 */
final class Regression_w36_certification_gap_from_params {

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

  private final byte[] p0 = pool(0);
  private final byte[] p1 = pool(40);

  /** The compiled w35 parameters: gap 10. */
  private static final LeiosParams W35 =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  /** The musashi-shaped w36 parameters read from a dijkstra-genesis: gap 47. */
  private static final LeiosParams W36 =
      LeiosParams.fromDijkstraGenesis(1000, 4000, 40_000, 500, 3, 4, 65_536, 10_000_000, 90_000,
          1000);

  private LeiosProducerService service(LeiosParams params) {
    List<PoolStake> dist = List.of(new PoolStake(p0, 100), new PoolStake(p1, 300));
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                LeiosTestStake.keyed(dist),
                LeiosTestStake.operators(List.of(p0)),
                List.of(p0),
                params,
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

  private DemoLeiosNotify.Vote p1Vote(byte[] rbHash) {
    byte[] sig =
        BlsVote.signDemoVote(LeiosTestStake.secretFor(p1), LeiosVoteTally.preimage(rbHash));
    return new DemoLeiosNotify.Vote(rbHash, 0, sig);
  }

  @Test
  void theTwoGenerationsImplyDifferentGaps() {
    assertEquals(10, W35.minCertificationGap());
    assertEquals(47, W36.minCertificationGap(), "ceil((3*1000 + 4000 + 40000)/1000)");
  }

  @Test
  void w35CertifiesElevenSlotsAfterTheAnnouncement() {
    LeiosProducerService svc = service(W35);
    byte[] rbHash = rb(1);
    long announceSlot = 1000;
    announceWithClosure(svc, rbHash, announceSlot);
    svc.onDemoVotes(List.of(p1Vote(rbHash)));

    assertFalse(svc.certifyFor(announceSlot + 10, rbHash, announceSlot).isPresent(), "10 is not >10");
    assertTrue(svc.certifyFor(announceSlot + 11, rbHash, announceSlot).isPresent());
  }

  @Test
  void w36WaitsForTheGovernedGapInsteadOfTheCompiledTen() {
    LeiosProducerService svc = service(W36);
    byte[] rbHash = rb(2);
    long announceSlot = 2000;
    announceWithClosure(svc, rbHash, announceSlot);
    svc.onDemoVotes(List.of(p1Vote(rbHash)));

    assertFalse(
        svc.certifyFor(announceSlot + 11, rbHash, announceSlot).isPresent(),
        "11 slots clears the COMPILED w35 gap and would certify an EB this network calls too"
            + " fresh — the certificate would be rejected and the leader slot lost");
    assertFalse(svc.certifyFor(announceSlot + 47, rbHash, announceSlot).isPresent(), "47 is not >47");
    assertTrue(svc.certifyFor(announceSlot + 48, rbHash, announceSlot).isPresent());
  }
}
