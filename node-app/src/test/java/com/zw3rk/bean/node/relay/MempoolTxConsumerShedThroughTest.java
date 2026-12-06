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
import static org.junit.jupiter.api.Assertions.assertFalse;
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
 * I7 — the ingest gate must not starve the armed I6 at-cap shed
 * ({@code -Dcardano.bean.mempool.ingest.shedThrough}).
 *
 * <p>Measured on the live magic-164 flood (2026-08-29, node bundle {@code fb8187d24}): with the
 * mempool's {@code atCapShedOldest} armed and the ingest cap equal to the tx-count cap (both
 * 10,000), every fresh relayed transaction arriving at the cap was shed by {@link
 * MempoolTxConsumer#receive} <em>before decode</em> — 65,536+ counted pre-decode drops while
 * INSERT-relayed ran at ~30/s against ~300/s offered. The at-cap shed policy, armed precisely so a
 * full pool keeps churning (evict the oldest, admit the fresh), never saw a single relayed tx: the
 * gate in front of it discarded the freshest instead. Ingest looked serialised; it was silently
 * binned.
 *
 * <p>The fix is opt-in and rolls back without a rebuild: with {@code
 * -Dcardano.bean.mempool.ingest.shedThrough} armed AND the mempool's own at-cap shed armed, the
 * gate stands down and the mempool's policy governs the cap. Default off — today's pre-decode shed,
 * byte for byte. The flag alone is not enough (fail-safe): without the mempool policy, admitting at
 * the cap burns validation on a guaranteed reject, which is exactly what the gate exists to avoid.
 */
final class MempoolTxConsumerShedThroughTest {

  @Test
  void shedThroughWithArmedPolicy_displacesTheOldestAtCap() {
    byte[] txA = standaloneTx(filled(32, 0x0A), 5_000);
    byte[] txB = standaloneTx(filled(32, 0x0B), 5_000);
    byte[] txC = standaloneTx(filled(32, 0x0C), 5_000);
    Mempool mempool = fullValidationMempoolWith(txA, txB, txC);
    mempool.setMaxTxCount(2);
    mempool.setAtCapShedOldest(true);
    assertTrue(
        mempool.atCapShedOldestArmed(),
        "the armed I6 policy must be readable lock-free by the ingest gate");
    MempoolTxConsumer consumer =
        new MempoolTxConsumer(mempool, /* cap= */ 2, /* shedThrough= */ true);

    consumer.receive(txA);
    consumer.receive(txB);
    assertEquals(2, mempool.size(), "filled to the cap");

    // At the cap: the gate stands down, admit runs, and the I6 shed evicts the OLDEST (txA) to
    // admit the fresh txC — the pool churns instead of binning the freshest pre-decode.
    consumer.receive(txC);
    assertEquals(2, mempool.size(), "still at the cap — one in, one out");
    assertTrue(mempool.hasTx(txIdOf(txC)), "the fresh relayed tx is admitted at the cap");
    assertFalse(mempool.hasTx(txIdOf(txA)), "the oldest held tx was shed to make room");
    assertEquals(0, consumer.droppedAtCap(), "nothing was binned pre-decode");
  }

  @Test
  void shedThroughOff_keepsTodaysPreDecodeShed_evenWithThePolicyArmed() {
    // Rollback semantics: the flag off (the default) is today's behaviour byte for byte, even when
    // the mempool policy is armed — so the live producer can disarm without a rebuild.
    byte[] txA = standaloneTx(filled(32, 0x0A), 5_000);
    byte[] txB = standaloneTx(filled(32, 0x0B), 5_000);
    byte[] txC = standaloneTx(filled(32, 0x0C), 5_000);
    Mempool mempool = fullValidationMempoolWith(txA, txB, txC);
    mempool.setMaxTxCount(2);
    mempool.setAtCapShedOldest(true);
    MempoolTxConsumer consumer =
        new MempoolTxConsumer(mempool, /* cap= */ 2, /* shedThrough= */ false);

    consumer.receive(txA);
    consumer.receive(txB);
    consumer.receive(txC);
    assertEquals(2, mempool.size(), "at the cap the gate sheds pre-decode (today's behaviour)");
    assertTrue(mempool.hasTx(txIdOf(txA)), "the oldest stays — nothing displaced it");
    assertFalse(mempool.hasTx(txIdOf(txC)), "the fresh relayed tx was binned at the gate");
    assertEquals(1, consumer.droppedAtCap(), "and the gate drop is counted, as before");
  }

  @Test
  void shedThroughWithoutArmedPolicy_stillShedsAtTheGate() {
    // Fail-safe: the flag alone must not open the gate. Without the mempool's at-cap policy an
    // at-cap admit is a guaranteed reject that still costs decode+validation — the exact work the
    // gate exists to avoid under a flood.
    byte[] txA = standaloneTx(filled(32, 0x0A), 5_000);
    byte[] txB = standaloneTx(filled(32, 0x0B), 5_000);
    byte[] txC = standaloneTx(filled(32, 0x0C), 5_000);
    Mempool mempool = fullValidationMempoolWith(txA, txB, txC);
    mempool.setMaxTxCount(2);
    // atCapShedOldest deliberately NOT armed. The default policy is SHED now (CapacityPolicy
    // AtCapPolicy), so the precondition is disarmed explicitly instead of left to the default.
    mempool.setAtCapShedOldest(false);
    assertFalse(mempool.atCapShedOldestArmed(), "the precondition: the at-cap policy is disarmed");
    MempoolTxConsumer consumer =
        new MempoolTxConsumer(mempool, /* cap= */ 2, /* shedThrough= */ true);

    consumer.receive(txA);
    consumer.receive(txB);
    consumer.receive(txC);
    assertEquals(2, mempool.size(), "gate sheds: shed-through requires the armed mempool policy");
    assertFalse(mempool.hasTx(txIdOf(txC)), "the fresh tx was not admitted");
    assertEquals(1, consumer.droppedAtCap(), "the pre-decode drop is counted");
  }

  @Test
  void aMempoolRejectionOfARelayedTxIsCounted_soSilentDiscardIsVisible() {
    // STRICT admission logs nothing on a reject, and this consumer used to discard the admit
    // Result entirely — so on the live flood, "REJECTED=0 in the log" coexisted with hundreds of
    // relayed txs/s silently refused (at-cap count rejects, stale inputs). The counter makes the
    // relayed path's refusals observable without changing what is admitted.
    byte[] txA = standaloneTx(filled(32, 0x0A), 5_000);
    Mempool mempool = fullValidationMempoolWith(txA);
    MempoolTxConsumer consumer = new MempoolTxConsumer(mempool, /* cap= */ 0);

    assertEquals(0, consumer.rejectedByMempool(), "nothing rejected yet");
    consumer.receive(txA);
    assertEquals(0, consumer.rejectedByMempool(), "an admitted tx is not a rejection");

    consumer.receive(new byte[] {0x00, 0x01, 0x02}); // undecodable — admit rejects it
    assertEquals(1, consumer.rejectedByMempool(), "the mempool's rejection is counted");
    consumer.receive(new byte[] {(byte) 0xFF, 0x01});
    assertEquals(2, consumer.rejectedByMempool(), "every rejection is counted");
  }

  private static byte[] txIdOf(byte[] standaloneTx) {
    return Mempool.Tx.decode(standaloneTx).transaction().txId();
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
