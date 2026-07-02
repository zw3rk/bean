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
package com.zw3rk.bean.network.protocols.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * B3.4b (lode/plan/leios-block-adoption-milestone.md) — {@link LeiosRelayStore#txsForSlot} exposes a
 * demo-wire producer's fetched EB tx bodies keyed by the demo point's slot, so an {@code
 * EbFoldingBlockSink} can fold them into the UTxO at RB adoption on the demo wire (the prototype's
 * wire). This is the demo-wire counterpart to the CIP-wire capture (`LeiosProducerService.ebTxsForSlot`).
 */
final class LeiosRelayStoreTxsForSlotTest {

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  @Test
  void txsForSlotReturnsTheFetchedEbBodiesForItsSlot() {
    DemoLeiosFetch.Block eb =
        new DemoLeiosFetch.Block(
            List.of(new DemoLeiosFetch.TxRef(h(1), 3), new DemoLeiosFetch.TxRef(h(2), 2)));
    DemoPoint point = new DemoPoint(4242, eb.computeEbHash());
    List<byte[]> txBodies = List.of(new byte[] {1, 2, 3}, new byte[] {4, 5});

    LeiosRelayStore store = new LeiosRelayStore();
    store.putEb(point, eb); // followed EB body
    store.putTxs(point, txBodies); // its fetched tx bodies

    List<byte[]> got = store.txsForSlot(4242).orElseThrow();
    assertEquals(2, got.size(), "both fetched tx bodies retrievable by the EB's slot");
    assertArrayEquals(txBodies.get(0), got.get(0));
    assertArrayEquals(txBodies.get(1), got.get(1));
  }

  @Test
  void txsForSlotIsEmptyWhenNothingToFold() {
    LeiosRelayStore store = new LeiosRelayStore();
    assertTrue(store.txsForSlot(9999).isEmpty(), "unknown slot ⇒ empty (RB-only apply)");

    // An EB present but with no tx bodies fetched yet ⇒ still nothing to fold for its slot.
    DemoLeiosFetch.Block eb =
        new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(h(1), 1)));
    DemoPoint point = new DemoPoint(50, eb.computeEbHash());
    store.putEb(point, eb);
    assertTrue(store.txsForSlot(50).isEmpty(), "EB body present but no txs fetched ⇒ empty");
  }
}
