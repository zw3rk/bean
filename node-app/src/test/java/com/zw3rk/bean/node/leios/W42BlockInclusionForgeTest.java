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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Under {@link WireGeneration#W42} the forged closure serves {@link TxEnvelope#blockInclusionOf}
 * and the EB reference is the hash and length of those bytes. The reservation still excludes by
 * transaction id. Below W42 the served bytes stay the mempool envelope.
 */
final class W42BlockInclusionForgeTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final long SLOT = 42L;
  private static final long BUDGET = 1_000_000L;

  @Test
  void w42ServesTheSpliceAndReservesByTransactionId() {
    Mempool.Tx tx = admitted();
    byte[] standalone = tx.standaloneCbor().orElseThrow();
    byte[] expected = handInclusion(standalone);
    LeiosProducerStore store = new LeiosProducerStore();
    LeiosProducerNotifier notifier = notifier(store);
    EndorserBlock eb =
        notifier
            .forgeFrom(SLOT, List.of(tx), SLOT + 10, BUDGET, WireGeneration.W42, BUDGET)
            .orElseThrow();

    byte[] served = store.txs(eb.id(), List.of(0)).get(0);
    assertArrayEquals(expected, served);
    assertFalse(Arrays.equals(served, standalone));
    EndorserBlock.TxRef ref = eb.references().get(0);
    assertArrayEquals(Blake2b.hash256(served), ref.txHash());
    assertEquals(served.length, ref.txSize());
    assertFalse(Arrays.equals(ref.txHash(), tx.transaction().txId()));
    assertTrue(notifier.isTransactionReserved(tx.transaction().txId(), SLOT));
  }

  @Test
  void w36ServesTheMempoolEnvelope() {
    Mempool.Tx tx = admitted();
    byte[] standalone = tx.standaloneCbor().orElseThrow();
    LeiosProducerStore store = new LeiosProducerStore();
    EndorserBlock eb =
        notifier(store)
            .forgeFrom(SLOT, List.of(tx), SLOT + 10, BUDGET, WireGeneration.W36, BUDGET)
            .orElseThrow();
    byte[] served = store.txs(eb.id(), List.of(0)).get(0);
    assertArrayEquals(standalone, served);
    assertArrayEquals(Blake2b.hash256(standalone), eb.references().get(0).txHash());
    assertEquals(standalone.length, eb.references().get(0).txSize());
  }

  @Test
  void trueAndFalseInclusionBytesDoNotHashEqual() {
    byte[] body = HEX.parseHex("a10000");
    byte[] wits = HEX.parseHex("a0");
    byte[] aux = HEX.parseHex("bfff");
    byte[] yes = TxEnvelope.blockInclusion(body, wits, aux, true);
    byte[] no = TxEnvelope.blockInclusion(body, wits, aux, false);
    assertFalse(Arrays.equals(Blake2b.hash256(yes), Blake2b.hash256(no)));
  }

  @Test
  void aMalformedEnvelopePublishesNothing() {
    Mempool.Tx tx = admitted();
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
    LeiosProducerStore store = new LeiosProducerStore();
    LeiosProducerNotifier notifier = notifier(store);
    assertThrows(
        RuntimeException.class,
        () ->
            notifier.forgeFrom(
                SLOT, List.of(tx, malformed), SLOT + 10, BUDGET, WireGeneration.W42, BUDGET));
    assertEquals(0, notifier.reservationCount());
    assertTrue(store.poll(4).isEmpty());
    assertTrue(store.txs(new byte[32], List.of(0)).isEmpty());
  }

  /**
   * {@code 0x84 ‖ body ‖ wits ‖ aux|f6 ‖ f5|f4}, independent of {@link TxEnvelope#blockInclusion}.
   */
  private static byte[] handInclusion(byte[] mempoolEnvelope) {
    TxEnvelope.Parts parts = TxEnvelope.read(mempoolEnvelope);
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    o.write(0x84);
    o.writeBytes(parts.body());
    o.writeBytes(parts.witnessSet());
    if (parts.auxiliaryData() == null) {
      o.write(0xf6);
    } else {
      o.writeBytes(parts.auxiliaryData());
    }
    o.write(parts.valid() ? 0xf5 : 0xf4);
    return o.toByteArray();
  }

  private static LeiosProducerNotifier notifier(LeiosProducerStore store) {
    return new LeiosProducerNotifier(mempool(), store, BUDGET);
  }

  private static Mempool.Tx admitted() {
    return mempool().snapshot().get(0);
  }

  private static Mempool mempool() {
    byte[] input = filled(32, 0x0A);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(new Transaction.Input(input, 0), UtxoEntry.ofCoin(5000));
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.add(Mempool.Tx.decode(standaloneTx(input, 5000)));
    return mempool;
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
