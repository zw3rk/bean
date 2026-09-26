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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.MempoolPruneBlockSink;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>M-BATCH2</b> — a block that fails to decode inside a reorg batch must poison the chunk's
 * spent-input union, exactly as an unenumerable block does.
 *
 * <p>{@code MempoolPruneBlockSink.applyBlock} catches a body that fails to decode ({@code
 * blockTxIds} throws), logs it and withdraws readiness. Inside a batch that catch left {@code
 * pendingSpentInputs} untouched, so the chunk's union was still advertised as complete although one
 * block's spends were never seen. With R1 armed the flush then takes the no-op fast path and a held
 * transaction whose input the undecodable block spent stays in the mempool. When the undecodable
 * block was the only block in the chunk, the flush saw no applied block and skipped the prune
 * entirely.
 *
 * <p>{@code Regression_mbatch_batch_flush_carries_the_spent_union} pins the flush; its (+) case
 * builds the sink without a closure resolver, which poisons every block, so it cannot see this
 * accumulation-site gap. These cases wire a resolver so a decodable Conway block yields a complete
 * union, and observe the hand-off through the mempool's R1 decline counters ({@code SPENT_NULL} is
 * the poison arriving at {@code pruneConfirmed}).
 */
final class Regression_mbatch2_undecodable_block_poisons_the_batch_union {

  private static final long MAX_BYTES = 1L << 30;
  private static final WitnessSet NO_WITS = new WitnessSet(List.of());

  @Test
  @DisplayName("(-) an undecodable block after a decodable one forces the full pass")
  void anUndecodableBlockMidChunkForcesTheFullPass() {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(baseIn(0), UtxoEntry.ofCoin(1000));
    live.put(baseIn(5), UtxoEntry.ofCoin(1000));
    Mempool mempool = heldSpending(live, 5);

    MempoolPruneBlockSink sink = resolvingSink(mempool);
    sink.beginReorgBatch();
    sink.applyBlock(new LedgerPoint(1000, hash32(1000)), conwayBlock(List.of(body(0))));
    // The UTxO fold consumed baseIn(5) through a block this sink cannot decode.
    live.remove(baseIn(5));
    sink.applyBlock(new LedgerPoint(1001, hash32(1001)), UNACCOUNTABLE_BLOCK);
    sink.endReorgBatch();

    assertTrue(
        mempool.r1DeclineSummary().contains("SPENT_NULL"),
        "the flush must hand pruneConfirmed the null poison: " + mempool.r1DeclineSummary());
    assertFalse(
        mempool.hasTx(txId(5)), "the held tx whose input the chunk spent must be revalidated away");
  }

  @Test
  @DisplayName("(-) a lone undecodable block still flushes the full pass")
  void aLoneUndecodableBlockStillFlushes() {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(baseIn(5), UtxoEntry.ofCoin(1000));
    Mempool mempool = heldSpending(live, 5);

    MempoolPruneBlockSink sink = resolvingSink(mempool);
    sink.beginReorgBatch();
    live.remove(baseIn(5));
    sink.applyBlock(new LedgerPoint(1001, hash32(1001)), UNACCOUNTABLE_BLOCK);
    sink.endReorgBatch();

    assertTrue(
        mempool.r1DeclineSummary().contains("SPENT_NULL"),
        "a chunk whose only block failed to decode is not a pure rollback: it must still flush,"
            + " poisoned: "
            + mempool.r1DeclineSummary());
    assertFalse(mempool.hasTx(txId(5)), "the full pass drops the held tx whose input is gone");
  }

  @Test
  @DisplayName("(+) a fully decodable chunk hands over a complete union")
  void aDecodableChunkHandsOverACompleteUnion() {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(baseIn(0), UtxoEntry.ofCoin(1000));
    live.put(baseIn(5), UtxoEntry.ofCoin(1000));
    Mempool mempool = heldSpending(live, 5);

    MempoolPruneBlockSink sink = resolvingSink(mempool);
    sink.beginReorgBatch();
    sink.applyBlock(new LedgerPoint(1000, hash32(1000)), conwayBlock(List.of(body(0))));
    sink.endReorgBatch();

    assertFalse(
        mempool.r1DeclineSummary().contains("SPENT_NULL"),
        "a complete union is not poisoned: " + mempool.r1DeclineSummary());
    assertTrue(mempool.hasTx(txId(5)), "the untouched held tx survives");
  }

  private static Mempool heldSpending(Map<Transaction.Input, UtxoEntry> live, int i) {
    Mempool mempool = new Mempool(live, null, -1, MAX_BYTES);
    mempool.setRevalNoopDetector(true);
    mempool.setCurrentSlot(0);
    Transaction held = new Transaction(txId(i), List.of(baseIn(i)), List.of(out(1000)), 0);
    assertTrue(mempool.add(new Mempool.Tx(held, NO_WITS, 100)));
    return mempool;
  }

  /** A sink with an (empty) closure resolver, so a non-CertRB block's union is complete. */
  private static MempoolPruneBlockSink resolvingSink(Mempool mempool) {
    return new MempoolPruneBlockSink(
        mempool, (slot, ebHash) -> Optional.empty(), parentHash -> Optional.empty());
  }

  /** Bytes the per-block collector cannot enumerate — it reports null (the poison). */
  private static final byte[] UNACCOUNTABLE_BLOCK = new byte[] {0x01, 0x02, 0x03};

  // ---- wire builders (mirrored from Regression_leios_adopt_throughput_under_load) --------------

  private static Transaction.Input baseIn(int i) {
    return new Transaction.Input(id32(i), 0);
  }

  private static Transaction.Output out(long coin) {
    return new Transaction.Output(filled(29, 0x80), Transaction.Value.ada(coin));
  }

  /** A Conway tx body {@code {0:[inputs], 1:[outputs], 2:fee}} spending {@code baseIn(i)}. */
  private static byte[] body(int i) {
    return bodySpending(i, 1000);
  }

  private static byte[] bodySpending(int i, long coin) {
    byte[] outEnc =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(enterpriseAddr(i))
            .writeUInt(1)
            .writeUInt(coin)
            .toByteArray();
    CborWriter w =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(baseIn(i).txId())
            .writeUInt(baseIn(i).index());
    // The fee (key 2) is required for the block-body decoder to accept the transaction, so the
    // per-block collector can enumerate its spends (a complete union).
    w.writeUInt(1).writeArrayHeader(1).writeEncoded(outEnc).writeUInt(2).writeUInt(0);
    return w.toByteArray();
  }

  private static byte[] enterpriseAddr(int i) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    a[1] = (byte) i;
    a[2] = (byte) (i >>> 8);
    return a;
  }

  private static byte[] txId(int i) {
    return ConwayTx.txId(body(i));
  }

  private static byte[] bareHeader() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }

  private static byte[] conwayBlock(List<byte[]> bodies) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(bareHeader());
    w.writeArrayHeader(bodies.size());
    for (byte[] b : bodies) {
      w.writeEncoded(b);
    }
    w.writeArrayHeader(bodies.size());
    for (int i = 0; i < bodies.size(); i++) {
      w.writeMapHeader(0);
    }
    w.writeMapHeader(0);
    w.writeArrayHeader(0);
    return w.toByteArray();
  }

  private static byte[] id32(int n) {
    byte[] a = new byte[32];
    a[0] = (byte) n;
    a[1] = (byte) (n >>> 8);
    a[2] = (byte) (n >>> 16);
    a[3] = (byte) (n >>> 24);
    return a;
  }

  private static byte[] hash32(long slot) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (slot >>> (8 * i));
    }
    h[31] = (byte) 0xB1;
    return h;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }
}
