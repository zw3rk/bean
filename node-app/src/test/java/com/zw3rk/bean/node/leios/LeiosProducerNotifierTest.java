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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosBlockNotify;
import com.zw3rk.bean.network.protocols.leios.LeiosFetch;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * T2.1 (producer side) / T2.3 — {@link LeiosProducerNotifier}: on a forge tick it forges the EB from
 * the mempool's {@link Mempool#ebTxRefs()} under the byte budget and publishes it to the {@link
 * LeiosProducerStore} (so it is announced + served). An empty mempool yields no EB.
 */
final class LeiosProducerNotifierTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] standaloneTx(byte[] inputId, long coin) {
    byte[] body =
        new CborWriter()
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
            .writeBytes(filled(29, 0x10))
            .writeUInt(1)
            .writeUInt(coin)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static Mempool mempoolWith(byte[]... inputIds) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] in : inputIds) {
      tip.put(new Transaction.Input(in, 0), UtxoEntry.ofCoin(5000));
    }
    Mempool mempool = new Mempool(tip, null, -1, 1 << 20);
    for (byte[] in : inputIds) {
      mempool.add(Mempool.Tx.decode(standaloneTx(in, 5000)));
    }
    return mempool;
  }

  @Test
  void forgesAndPublishesAnEbFromTheMempool() {
    byte[] in0 = filled(32, 0x0A);
    byte[] in1 = filled(32, 0x0B);
    Mempool mempool = mempoolWith(in0, in1);
    LeiosProducerStore store = new LeiosProducerStore();
    LeiosProducerNotifier notifier =
        new LeiosProducerNotifier(mempool, store, /* maxEbTxBytes */ 1 << 20);

    Optional<EndorserBlock> eb = notifier.onForgeTick(100L);
    assertTrue(eb.isPresent(), "a non-empty mempool yields an EB");
    assertEquals(2, eb.get().referenceCount(), "both txs referenced under the budget");

    // The store now announces the EB and serves its body byte-identically.
    List<LeiosBlockNotify> offers = store.poll(10);
    assertEquals(1, offers.size());
    LeiosBlockNotify.BlockOffer offer = (LeiosBlockNotify.BlockOffer) offers.get(0);
    assertArrayEquals(eb.get().id(), offer.ebHash());
    assertEquals(100L, offer.slot());

    Optional<LeiosFetch.Block> served = store.block(eb.get().id());
    assertTrue(served.isPresent());
    assertArrayEquals(eb.get().encode(), served.get().eb().encode());
    assertEquals(2, served.get().txs().size(), "the referenced tx bodies are served too");
  }

  @Test
  void emptyMempoolYieldsNoEb() {
    Mempool mempool = new Mempool(new HashMap<>(), null, -1, 1 << 20);
    LeiosProducerStore store = new LeiosProducerStore();
    LeiosProducerNotifier notifier = new LeiosProducerNotifier(mempool, store, 1 << 20);
    assertTrue(notifier.onForgeTick(1L).isEmpty(), "no txs ⇒ no EB");
    assertTrue(store.poll(10).isEmpty(), "nothing announced");
  }

  @Test
  void respectsTheByteBudget() {
    byte[] in0 = filled(32, 0x0A);
    byte[] in1 = filled(32, 0x0B);
    Mempool mempool = mempoolWith(in0, in1);
    LeiosProducerStore store = new LeiosProducerStore();
    // A tiny budget admits only the first tx (mempool order is preserved, not reordered to fit).
    int oneTx = mempool.snapshot().get(0).size();
    LeiosProducerNotifier notifier = new LeiosProducerNotifier(mempool, store, oneTx);
    EndorserBlock eb = notifier.onForgeTick(7L).orElseThrow();
    assertEquals(1, eb.referenceCount(), "only the first tx fits the budget");
  }
}
