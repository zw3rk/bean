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

import com.zw3rk.bean.consensus.leios.LeiosBlsStake;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * rc-2026w45 (ouroboros-consensus {@code 1f2984cc}, {@code leiosQuorumPossible}): no EB while the
 * keyed committee seats hold less than the quorum threshold. The threshold here is τ = 3/4 and the
 * committee covers the whole stake (σ_c = 1), so the seats are exactly the listed pools.
 */
final class LeiosProducerServiceQuorumGateTest {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4);

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n + i);
    }
    return b;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] standaloneTx(byte[] inputId) {
    byte[] body =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(5000)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] wits = new com.zw3rk.bean.cbor.CborWriter().writeMapHeader(0).toByteArray();
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static Mempool armedMempool(byte[]... inputs) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] in : inputs) {
      tip.put(new Transaction.Input(in, 0), UtxoEntry.ofCoin(5000));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    for (byte[] in : inputs) {
      mempool.add(Mempool.Tx.decode(standaloneTx(in)));
    }
    return mempool;
  }

  /** Pool 1 is keyed and local with {@code keyedStake}; pool 2 holds the rest and has no key. */
  private static LeiosProducerService service(Mempool mempool, long keyedStake, long keylessStake) {
    // (keylessStake may be 0: pool 2 then holds a zero-weight keyless seat.)
    byte[] p0 = pool(1);
    byte[] p1 = pool(2);
    long total = keyedStake + keylessStake;
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                LeiosTestStake.distribution(
                    List.of(
                        LeiosTestStake.keyed(p0, keyedStake, total),
                        LeiosTestStake.keyless(p1, keylessStake, total)),
                    total),
                LeiosTestStake.operators(List.of(p0)),
                List.of(p0),
                PARAMS,
                mempool,
                new LeiosProducerStore())
            .orElseThrow();
    svc.enableDemoWire();
    return svc;
  }

  @Test
  void keyedSeatsBelowTheThresholdHoldTheEbBack() {
    Mempool mempool = armedMempool(filled(32, 0x21), filled(32, 0x22));
    LeiosProducerService svc = service(mempool, 74, 26); // 74/100 < 3/4

    assertTrue(svc.announceOverflow(500, mempool.snapshot()).isEmpty(), "no EB, nil announcement");
    assertTrue(svc.reserveOverflowAnnouncement(501, mempool.snapshot()).isEmpty());
    assertTrue(svc.prepareEbAhead(502, mempool.snapshot()).isEmpty(), "no pre-build either");
    assertEquals(2, svc.ebsHeldNoReachableQuorum(), "two decisions counted; the pre-build is not");
    assertEquals(2, mempool.snapshot().size(), "the overflow stays in the mempool");
    String metrics = renderGateMetrics(svc);
    assertTrue(metrics.contains("bean_leios_eb_held_no_quorum_total 2\n"), metrics);
    assertTrue(metrics.contains("bean_leios_eb_quorum_reachable 0\n"), metrics);
  }

  @Test
  void keyedSeatsExactlyAtTheThresholdStillAnnounce() {
    Mempool mempool = armedMempool(filled(32, 0x23), filled(32, 0x24));
    LeiosProducerService svc = service(mempool, 75, 25); // 75/100 == 3/4: the >= boundary

    assertTrue(svc.announceOverflow(500, mempool.snapshot()).isPresent());
    assertEquals(0, svc.ebsHeldNoReachableQuorum());
    assertTrue(renderGateMetrics(svc).contains("bean_leios_eb_quorum_reachable 1\n"));
  }

  @Test
  void aReachableQuorumAnnouncesExactlyAsBefore() {
    Mempool mempool = armedMempool(filled(32, 0x25), filled(32, 0x26));
    LeiosProducerService svc = service(mempool, 100, 0); // every seat keyed
    assertTrue(svc.prepareEbAhead(501, mempool.snapshot()).isPresent());
    assertTrue(svc.reserveOverflowAnnouncement(500, mempool.snapshot()).isPresent());
    assertEquals(0, svc.ebsHeldNoReachableQuorum());

    // And with the committee splitting 90/10 the reachable quorum still announces.
    LeiosProducerService svc2 = service(mempool, 90, 10);
    assertTrue(svc2.announceOverflow(500, mempool.snapshot()).isPresent());
    assertEquals(0, svc2.ebsHeldNoReachableQuorum());
  }

  @Test
  void theOverrideAnnouncesWhateverTheCommittee() {
    Mempool mempool = armedMempool(filled(32, 0x27), filled(32, 0x28));
    LeiosProducerService svc = service(mempool, 74, 26);
    svc.setEbRequiresReachableQuorum(false);

    assertTrue(svc.announceOverflow(500, mempool.snapshot()).isPresent());
    assertEquals(0, svc.ebsHeldNoReachableQuorum());
    svc.setEbRequiresReachableQuorum(true);
    assertTrue(svc.announceOverflow(501, mempool.snapshot()).isEmpty(), "back on: held again");
  }

  @Test
  void keyedStakeIsJudgedAgainstTheLedgerTotalNotTheSeatedSum() {
    // The committee seats sum to 80 of a ledger total of 100 (σ_c < 1 elsewhere would do the
    // same): 60 keyed / 100 = 60% < 75% even though 60 / 80 = 75% would pass.
    byte[] p0 = pool(1);
    byte[] p1 = pool(2);
    var dist =
        LeiosTestStake.distribution(
            List.<LeiosBlsStake>of(
                LeiosTestStake.keyed(p0, 60, 100), LeiosTestStake.keyless(p1, 20, 100)),
            100);
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                dist,
                LeiosTestStake.operators(List.of(p0)),
                List.of(p0),
                PARAMS,
                armedMempool(filled(32, 0x29)),
                new LeiosProducerStore())
            .orElseThrow();
    svc.enableDemoWire();
    assertTrue(
        svc.announceOverflow(500, armedMempool(filled(32, 0x2A)).snapshot()).isEmpty(),
        "60 of 100 total is below 3/4");
    assertEquals(1, svc.ebsHeldNoReachableQuorum());
  }

  private static String renderGateMetrics(LeiosProducerService svc) {
    var section = svc.registerQuorumGateMetrics();
    try {
      return com.zw3rk.bean.node.perf.MetricsSections.shared().render();
    } finally {
      section.close();
    }
  }
}
