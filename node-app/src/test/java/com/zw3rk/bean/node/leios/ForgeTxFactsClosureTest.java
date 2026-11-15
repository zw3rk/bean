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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.node.forge.ForgeTxFacts;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Plan item 1, the EB closure fact: the served bytes and the reference are computed once per
 * (transaction value, wire generation) and an EB built from the cache is identical to a fresh one,
 * on every wire generation, with its own arrays. W42 changes the representation, so the wire
 * generation keys the entry; a re-enveloped copy of a transaction is a different value with no
 * facts.
 */
final class ForgeTxFactsClosureTest {

  private static final long SLOT = 42L;
  private static final long BUDGET = 1_000_000L;

  @AfterEach
  void restore() {
    System.clearProperty(ForgeTxFacts.PROPERTY);
  }

  /** One EB as the store holds it: its id, references and served closure bytes. */
  private record Built(byte[] id, List<EndorserBlock.TxRef> refs, List<byte[]> served) {}

  private static Built build(Mempool mempool, List<Mempool.Tx> txs, WireGeneration wire) {
    LeiosProducerStore store = new LeiosProducerStore();
    LeiosProducerNotifier notifier = new LeiosProducerNotifier(mempool, store, BUDGET);
    EndorserBlock eb = notifier.forgeFrom(SLOT, txs, SLOT + 10, BUDGET, wire, BUDGET).orElseThrow();
    List<Integer> idx = new ArrayList<>();
    for (int i = 0; i < eb.referenceCount(); i++) {
      idx.add(i);
    }
    return new Built(eb.id(), eb.references(), store.txs(eb.id(), idx));
  }

  private static void assertSameEb(Built expected, Built actual, String ctx) {
    assertArrayEquals(expected.id(), actual.id(), ctx + ": eb id");
    assertEquals(expected.refs(), actual.refs(), ctx + ": references");
    assertEquals(expected.served().size(), actual.served().size(), ctx + ": closure size");
    for (int i = 0; i < expected.served().size(); i++) {
      assertArrayEquals(expected.served().get(i), actual.served().get(i), ctx + ": entry " + i);
    }
  }

  @Test
  void aCachedClosureBuildsTheSameEbOnEveryWireGeneration() {
    Mempool mempool = mempool(6);
    List<Mempool.Tx> txs = mempool.forgeSnapshot();
    assertEquals(6, txs.size());
    for (WireGeneration wire : new WireGeneration[] {WireGeneration.W36, WireGeneration.W42}) {
      System.setProperty(ForgeTxFacts.PROPERTY, "false");
      Built fresh = build(mempool, txs, wire);
      System.setProperty(ForgeTxFacts.PROPERTY, "true");
      Built cold = build(mempool, txs, wire);
      Built warm = build(mempool, txs, wire);
      assertSameEb(fresh, cold, wire + " cold");
      assertSameEb(fresh, warm, wire + " warm");
    }
  }

  @Test
  void theWireGenerationKeysTheEntry() {
    System.setProperty(ForgeTxFacts.PROPERTY, "true");
    Mempool mempool = mempool(3);
    List<Mempool.Tx> txs = mempool.forgeSnapshot();
    Built w42First = build(mempool, txs, WireGeneration.W42);
    Built w36 = build(mempool, txs, WireGeneration.W36); // the cache now holds W42 entries
    Built w42Again = build(mempool, txs, WireGeneration.W42);
    System.setProperty(ForgeTxFacts.PROPERTY, "false");
    assertSameEb(build(mempool, txs, WireGeneration.W36), w36, "W36 after W42");
    assertSameEb(build(mempool, txs, WireGeneration.W42), w42Again, "W42 after W36");
    assertSameEb(w42First, w42Again, "W42 stable");
    assertFalse(Arrays.equals(w36.served().get(0), w42First.served().get(0)), "W42 differs");
  }

  @Test
  void eachEbGetsItsOwnClosureArrays() {
    System.setProperty(ForgeTxFacts.PROPERTY, "true");
    Mempool mempool = mempool(2);
    List<Mempool.Tx> txs = mempool.forgeSnapshot();
    Built a = build(mempool, txs, WireGeneration.W42);
    // Corrupt the first EB's served bytes: a later EB must not see it.
    a.served().get(0)[0] ^= (byte) 0xFF;
    Built b = build(mempool, txs, WireGeneration.W42);
    System.setProperty(ForgeTxFacts.PROPERTY, "false");
    assertSameEb(
        build(mempool, txs, WireGeneration.W42), b, "after a caller mutated an earlier EB");
  }

  @Test
  void aReEnvelopedCopyCarriesNoFactsAndServesItsOwnBytes() {
    System.setProperty(ForgeTxFacts.PROPERTY, "true");
    Mempool mempool = mempool(1);
    Mempool.Tx conway = mempool.forgeSnapshot().get(0);
    Built first = build(mempool, List.of(conway), WireGeneration.W42); // facts now on 'conway'
    Mempool.Tx dijkstra = conway.asDijkstraShape();
    assertNotSame(conway.forgeFacts(), dijkstra.forgeFacts(), "a copy never shares facts");
    assertEquals(null, dijkstra.forgeFacts().closureEntry(WireGeneration.W42));

    Built onCopy = build(mempool, List.of(dijkstra), WireGeneration.W42);
    System.setProperty(ForgeTxFacts.PROPERTY, "false");
    assertSameEb(
        build(mempool, List.of(dijkstra), WireGeneration.W42), onCopy, "re-enveloped copy");
    assertSameEb(build(mempool, List.of(conway), WireGeneration.W42), first, "original");
  }

  @Test
  void aMalformedEnvelopeStillThrowsAndIsNeverCached() {
    System.setProperty(ForgeTxFacts.PROPERTY, "true");
    Mempool.Tx tx = mempool(1).forgeSnapshot().get(0);
    Mempool.Tx malformed =
        new Mempool.Tx(
            tx.transaction(),
            tx.witnessSet(),
            tx.rawBody(),
            tx.rawWitnessSet(),
            tx.rawAuxiliaryData(),
            new byte[] {0x00},
            true,
            1);
    Mempool mempool = mempool(1);
    for (int i = 0; i < 2; i++) {
      org.junit.jupiter.api.Assertions.assertThrows(
          RuntimeException.class,
          () -> build(mempool, List.of(malformed), WireGeneration.W42),
          "attempt " + i);
    }
    assertTrue(malformed.forgeFacts().closureEntry(WireGeneration.W42) == null);
  }

  // ── fixtures ──────────────────────────────────────────────────────────────────────────────────

  private static Mempool mempool(int n) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (int i = 0; i < n; i++) {
      tip.put(new Transaction.Input(filled(32, 0x0A + i), 0), UtxoEntry.ofCoin(5000));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    for (int i = 0; i < n; i++) {
      assertTrue(mempool.add(Mempool.Tx.decode(standaloneTx(filled(32, 0x0A + i), 5000, i))));
    }
    return mempool;
  }

  private static byte[] standaloneTx(byte[] inputId, long coin, int aux) {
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
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(coin)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
