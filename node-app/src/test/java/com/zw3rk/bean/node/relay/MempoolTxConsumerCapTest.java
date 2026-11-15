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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The #23 <b>mempool ingest cap</b> — the max the inbound (N2N-relayed) ingest path enforces so a
 * full mempool can never generate unbounded diffusion load. {@link MempoolTxConsumer#receive} drops
 * a peer-relayed tx BEFORE any decode/validate work once the mempool already holds {@code cap}
 * transactions, reading the mempool's own {@link Mempool#size()} getter (no mempool internals are
 * touched). A generous default ({@link MempoolTxConsumer#DEFAULT_INGEST_CAP}) never throttles
 * honest traffic; {@code cap ≤ 0} disables the gate (byte budget only).
 */
final class MempoolTxConsumerCapTest {

  @Test
  void admitsBelowTheCap_thenDropsAtTheCap() {
    byte[] txA = standaloneTx(filled(32, 0x0A), 5_000);
    byte[] txB = standaloneTx(filled(32, 0x0B), 5_000);
    Mempool mempool = fullValidationMempoolWith(txA, txB);
    MempoolTxConsumer consumer = new MempoolTxConsumer(mempool, /* cap= */ 1);

    consumer.receive(txA);
    assertEquals(1, mempool.size(), "below the cap ⇒ the inbound tx is admitted");

    consumer.receive(txB);
    assertEquals(
        1, mempool.size(), "at the cap ⇒ the further inbound tx is dropped (never admitted)");
  }

  @Test
  void capOfZeroDisablesTheGate() {
    byte[] txA = standaloneTx(filled(32, 0x0A), 5_000);
    byte[] txB = standaloneTx(filled(32, 0x0B), 5_000);
    Mempool mempool = fullValidationMempoolWith(txA, txB);
    // cap 0 ⇒ disabled: the same two-tx flow that stops at 1 above now admits both.
    MempoolTxConsumer consumer = new MempoolTxConsumer(mempool, /* cap= */ 0);

    consumer.receive(txA);
    consumer.receive(txB);
    assertEquals(2, mempool.size(), "cap ≤ 0 disables the gate ⇒ both admitted (byte budget only)");
  }

  @Test
  void aDroppedRelayedTxIsCounted_soTheGateIsNotInvisible() {
    // D2 (2026-08-29): the drop was a bare `return` — no log, no counter. During a live flood the
    // node showed "INSERT-relayed 0" and there was no way to tell "peers sent nothing" from "we
    // silently binned everything they sent". A gate that can stop all inbound traffic must say so.
    byte[] txA = standaloneTx(filled(32, 0x0A), 5_000);
    byte[] txB = standaloneTx(filled(32, 0x0B), 5_000);
    Mempool mempool = fullValidationMempoolWith(txA, txB);
    MempoolTxConsumer consumer = new MempoolTxConsumer(mempool, /* cap= */ 1);

    assertEquals(0, consumer.droppedAtCap(), "nothing dropped before the cap is reached");
    consumer.receive(txA);
    assertEquals(0, consumer.droppedAtCap(), "an admitted tx is not a drop");

    consumer.receive(txB);
    assertEquals(1, consumer.droppedAtCap(), "the shed relayed tx is counted");
    consumer.receive(txB);
    assertEquals(2, consumer.droppedAtCap(), "every shed relayed tx is counted");
  }

  @Test
  void defaultCapIsGenerous_soHonestTrafficIsNeverThrottled() {
    // The default is far above a healthy mempool's depth, so normal operation never hits it.
    assertTrue(
        MempoolTxConsumer.DEFAULT_INGEST_CAP >= 2_048,
        "the default ingest cap must be generous (never throttle honest bursts)");
  }

  private static Mempool fullValidationMempoolWith(byte[]... standaloneTxs) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] raw : standaloneTxs) {
      for (Transaction.Input input : Mempool.Tx.decode(raw).transaction().inputs()) {
        tip.put(input, UtxoEntry.ofCoin(5_000));
      }
    }
    return new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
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
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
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
