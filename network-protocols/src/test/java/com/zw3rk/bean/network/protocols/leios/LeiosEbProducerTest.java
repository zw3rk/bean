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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosEbProducer;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The Level 3 producer side: {@link LeiosEbProducer} forges a demo-wire Endorser Block from
 * transactions. Asserts (a) each reference is {@code (Blake2b256(tx), size)} — the convention the
 * follower verifies, so producer and consumer agree on the EB hash <b>byte-exact</b>; (b) packing
 * respects the byte budget in mempool order; and (c) forging into a {@link LeiosRelayStore} makes
 * the EB available to serve (announce + body + txs), so a peer fetches exactly what was forged.
 */
final class LeiosEbProducerTest {

  private static byte[] body(int seed, int len) {
    byte[] b = new byte[len];
    for (int i = 0; i < len; i++) {
      b[i] = (byte) (seed * 7 + i);
    }
    return b;
  }

  @Test
  void forgePacksTxsWithByteExactReferences() {
    List<byte[]> txs = List.of(body(1, 30), body(2, 20), body(3, 40));
    LeiosEbProducer.ForgedEb forged = LeiosEbProducer.forge(txs, 4242, 10_000);

    assertEquals(4242, forged.point().slot());
    assertEquals(3, forged.eb().references().size());
    assertEquals(3, forged.txBodies().size());
    for (int i = 0; i < txs.size(); i++) {
      DemoLeiosFetch.TxRef ref = forged.eb().references().get(i);
      assertArrayEquals(
          Blake2b.hash256(txs.get(i)), ref.txHash(), "ref " + i + " hashes its tx (tx_hash)");
      assertEquals(txs.get(i).length, ref.txSize(), "ref " + i + " carries its tx size");
      assertArrayEquals(txs.get(i), forged.txBodies().get(i), "tx body kept in reference order");
    }
    assertEquals(90, forged.eb().totalTxBytes());

    // Byte-exact: a follower rebuilding the EB from the same references recomputes the same hash —
    // producer and consumer agree on the EB hash (the offered/served point).
    DemoLeiosFetch.Block rebuilt = new DemoLeiosFetch.Block(forged.eb().references());
    assertArrayEquals(forged.point().ebHash(), rebuilt.computeEbHash());
    // Forging is deterministic.
    assertArrayEquals(
        forged.point().ebHash(), LeiosEbProducer.forge(txs, 4242, 10_000).point().ebHash());
  }

  @Test
  void budgetCapsThePackInMempoolOrder() {
    // 10 + 10 = 20 fits; +10 = 30 > 25 ⇒ the third is left out (no reordering).
    List<byte[]> txs = List.of(body(1, 10), body(2, 10), body(3, 10));
    LeiosEbProducer.ForgedEb forged = LeiosEbProducer.forge(txs, 1, 25);
    assertEquals(2, forged.eb().references().size());
    assertEquals(2, forged.txBodies().size());
    assertEquals(20, forged.eb().totalTxBytes());
  }

  @Test
  void forgeIntoStoreAnnouncesAndServesTheForgedEb() {
    List<byte[]> txs = List.of(body(5, 12), body(6, 8));
    LeiosRelayStore store = new LeiosRelayStore();
    LeiosEbProducer.ForgedEb forged = LeiosEbProducer.forgeInto(store, txs, 700, 10_000);
    DemoPoint point = forged.point();

    // The store now holds (serves) the forged EB body...
    DemoLeiosFetch.Block served = store.block(point).orElseThrow();
    assertArrayEquals(point.ebHash(), served.computeEbHash());
    // ...and its tx bodies, in reference order (a peer selecting the first 2 gets exactly these).
    List<byte[]> servedTxs = store.txs(point, DemoLeiosFetch.selectFirst(2));
    assertEquals(2, servedTxs.size());
    assertArrayEquals(txs.get(0), servedTxs.get(0));
    assertArrayEquals(txs.get(1), servedTxs.get(1));
  }

  @Test
  void emptyTxsProducesAnEmptyButValidEb() {
    LeiosEbProducer.ForgedEb forged = LeiosEbProducer.forge(List.of(), 9, 1_000);
    assertEquals(0, forged.eb().references().size());
    assertEquals(9, forged.point().slot());
    assertEquals(32, forged.point().ebHash().length, "still a Blake2b-256 hash of the empty EB");
  }

  @Test
  void negativeBudgetIsRejected() {
    assertThrows(
        IllegalArgumentException.class, () -> LeiosEbProducer.forge(List.of(body(1, 4)), 1, -1));
  }

  @Test
  void forgedTxBodiesAreDefensivelyCopied() {
    byte[] mutable = body(1, 8);
    LeiosEbProducer.ForgedEb forged = LeiosEbProducer.forge(List.of(mutable), 1, 1_000);
    byte[] before = forged.txBodies().get(0).clone();
    mutable[0] ^= 0xFF; // mutating the caller's array must not affect the forged EB
    assertArrayEquals(before, forged.txBodies().get(0));
    assertTrue(forged.point().ebHash().length == 32);
  }
}
