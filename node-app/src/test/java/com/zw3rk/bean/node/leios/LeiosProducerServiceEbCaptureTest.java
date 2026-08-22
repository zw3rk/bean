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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * B3.4b capture gate (lode/plan/leios-block-adoption-milestone.md) — the producer's Leios follow
 * sink <b>retains</b> each fetched EB's referenced transaction bodies (keyed by EB hash + announce
 * slot) instead of discarding them, so the RB-adoption path can fold an EB's carried spends into the
 * producer's UTxO. Before this, {@code ebFetched} used {@code referencedTxs} only for voting and
 * threw the bytes away — leaving the producer's live UTxO incomplete on a Leios net (the {@code
 * from-genesis-utxo-eb-gap} defect) so it forged double-spends.
 *
 * <p>This is the self-contained first half of B3.4b; the fold-at-adoption wiring in the follow-sink
 * composition is coordinated with {@code fix/leios-mempool-drain} (both touch that seam). Purely
 * offline (real blst for the committee key derivation; no network/node/snapshot).
 */
final class LeiosProducerServiceEbCaptureTest {

  // LeiosParams(sigmaCNum, sigmaCDen, committeeTarget, sizeEbTx, ..., tauNum, tauDen) — the same
  // shape LeiosT2ProductionIT uses; σ_c = 2/4, τ = 3/4.
  private static final LeiosParams PARAMS =
      new LeiosParams(2, 4, 4, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /** A live producer service with one local committee pool (enough to drive the consumer sink). */
  private static LeiosProducerService service(byte[] poolId) {
    Mempool mempool = new Mempool(Map.of(), null, -1, 1 << 20); // empty tip; we never forge here
    LeiosProducerStore store = new LeiosProducerStore();
    List<PoolStake> dist = List.of(new PoolStake(poolId, 1000));
    return LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(dist),
                  LeiosTestStake.operators(List.of(poolId)),
                  List.of(poolId),
                  PARAMS,
                  mempool,
                  store).orElseThrow();
  }

  @Test
  void ebFetchedRetainsTheReferencedTxBodiesForTheAdoptingProducer() {
    byte[] poolId = fill(28, 0xA1);
    LeiosProducerService svc = service(poolId);
    LeiosFollowSink sink = svc.sink();

    EndorserBlock eb =
        new EndorserBlock(
            List.of(
                new EndorserBlock.TxRef(fill(32, 0x11), 120),
                new EndorserBlock.TxRef(fill(32, 0x22), 340)));
    byte[] ebHash = eb.id();
    long slot = 100;
    List<byte[]> txBodies = List.of(fill(48, 0x51), fill(64, 0x62));

    // A producer learns the announce slot, then fetches the EB body + its referenced tx bytes.
    sink.announced(new LeiosAnnounce.BlockAnnouncement(slot, ebHash, 0));
    sink.ebFetched(eb, txBodies);

    // The tx bodies must now be retrievable by the EB's (announce slot, hash) identity — the
    // RB-adoption seam — and by EB hash alone.
    List<byte[]> bySlot = svc.ebTxsFor(slot, ebHash).orElseThrow();
    assertEquals(2, bySlot.size(), "both referenced tx bodies retained");
    assertArrayEquals(txBodies.get(0), bySlot.get(0));
    assertArrayEquals(txBodies.get(1), bySlot.get(1));
    // P1: the SAME slot with a DIFFERENT EB hash must not resolve to this EB's closure.
    assertTrue(
        svc.ebTxsFor(slot, fill(32, 0x7E)).isEmpty(),
        "a different EB announced at the same slot must not serve this closure");

    List<byte[]> byHash = svc.ebTxsForEbHash(ebHash).orElseThrow();
    assertEquals(2, byHash.size());
    assertArrayEquals(txBodies.get(1), byHash.get(1));
  }

  @Test
  void ebFetchedWithoutAPriorAnnouncementCapturesNothing() {
    byte[] poolId = fill(28, 0xA1);
    LeiosProducerService svc = service(poolId);

    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(fill(32, 0x11), 120)));
    // No announced() first ⇒ the fetch sink cannot derive the election id (slot unknown), so it
    // returns early and captures nothing — consistent with the existing voting-context behaviour.
    svc.sink().ebFetched(eb, List.of(fill(48, 0x51)));

    assertTrue(svc.ebTxsForEbHash(eb.id()).isEmpty(), "no capture without an announcement");
    assertTrue(svc.ebTxsFor(100, eb.id()).isEmpty());
  }
}
