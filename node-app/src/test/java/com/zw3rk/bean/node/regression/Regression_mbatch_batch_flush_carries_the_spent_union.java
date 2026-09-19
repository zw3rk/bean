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

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>M-BATCH</b> — the deferred flush must hand {@code pruneConfirmed} the spent-input union it
 * accumulated, not a fresh empty list.
 *
 * <p>{@code MempoolPruneBlockSink.endReorgBatch} copied the confirmed ids out of the buffer
 * ({@code List.copyOf(pendingIds)}) and then did {@code pendingSpentInputs = new ArrayList<>()}
 * <b>before</b> calling {@code pruneConfirmed(ids, pendingSpentInputs, slot)} — so the argument it
 * passed was the freshly-emptied list and every spend the chunk accumulated was discarded. The ids
 * were carried; the spends were not.
 *
 * <p>That is wrong in two distinct ways, and the second is the worse one.
 *
 * <ul>
 *   <li><b>The union is lost.</b> An empty spend set tells the R1 no-op detector that the chunk
 *       touched nothing, so it skips the revalidation pass — and the pass it skips is exactly the
 *       one that would have dropped a held transaction whose input the chunk spent. The mempool
 *       goes on serving and forging a transaction whose input is already gone.
 *   <li><b>The poison is destroyed.</b> {@code null} is the sink's fail-closed signal that one
 *       block in the chunk could not be accounted for, and {@code pruneConfirmed} answers it by
 *       declining the fast path ({@code SPENT_NULL}) and taking the full pass. Assigning a new
 *       empty list turns that {@code null} into a <em>trusted</em> empty set, which is the one
 *       value that licenses the skip the poison exists to prevent.
 * </ul>
 *
 * <p>R1 is default-off, so today both reduce to the full pass and nothing is lost live; the sink is
 * nonetheless reporting something it did not observe, and arming R1 turns that into dropped
 * transactions. {@code ReorgCoordinator} brackets every branch apply, so this is the normal reorg
 * path, not an edge case.
 *
 * <p>Sibling: {@code Regression_r1_prune_sink_reports_spent_inputs_or_declines} pins the PER-BLOCK
 * collector ({@code blockSpentInputsOrNull}) — complete union or {@code null}. This pins what the
 * BATCH does with what that collector returned.
 */
final class Regression_mbatch_batch_flush_carries_the_spent_union {

  private static final long MAX_BYTES = 1L << 30;
  private static final WitnessSet NO_WITS = new WitnessSet(List.of());

  // ---- (−) a chunk that spends a held tx's input must drop it at the flush ---------------------

  @Test
  @DisplayName("(-) R1 on: a batched foreign block spending a held input drops the held tx")
  void aBatchedForeignSpendDropsTheHeldTx() {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(baseIn(0), UtxoEntry.ofCoin(1000));
    live.put(baseIn(1), UtxoEntry.ofCoin(1000));
    Mempool mempool = new Mempool(live, null, -1, MAX_BYTES);
    mempool.setRevalNoopDetector(true); // R1 armed: the skip is now reachable
    mempool.setCurrentSlot(0);

    // Held: a transaction spending baseIn(1).
    Transaction held = new Transaction(txId(1), List.of(baseIn(1)), List.of(out(1000)), 0);
    assertTrue(mempool.add(new Mempool.Tx(held, NO_WITS, 100)));
    assertEquals(1, mempool.size());

    // A FOREIGN block that also spends baseIn(1) under a different tx id — a double-spend of the
    // held transaction's input. It confirms nothing bean holds, so only the spent-input union can
    // reveal that the held tx is now dead.
    byte[] foreign = conflictingBody(1);
    live.remove(baseIn(1)); // the fold has consumed it; the held tx no longer resolves

    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    sink.beginReorgBatch();
    sink.applyBlock(new LedgerPoint(1000, hash32(1000)), conwayBlock(List.of(foreign)));
    assertEquals(1, mempool.size(), "deferred: nothing drains mid-batch");
    sink.endReorgBatch();

    assertEquals(
        0,
        mempool.size(),
        "the flush must carry the chunk's spent-input union, so the held double-spend is"
            + " revalidated away — discarding the union lets it survive and be forged");
    assertFalse(mempool.hasTx(txId(1)), "the held tx's input is gone; it must not still be held");
  }

  // ---- (+) the null poison must survive the flush and force the full pass ----------------------

  @Test
  @DisplayName("(+) a poisoned chunk still declines the fast path at the flush")
  void anUnaccountableBlockInTheChunkStillForcesTheFullPass() {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(baseIn(0), UtxoEntry.ofCoin(1000));
    live.put(baseIn(5), UtxoEntry.ofCoin(1000));
    Mempool mempool = new Mempool(live, null, -1, MAX_BYTES);
    mempool.setRevalNoopDetector(true);
    mempool.setCurrentSlot(0);

    // A held tx the chunk does NOT touch, so the pool genuinely looks untouched — which is exactly
    // the shape that earns a no-op verdict when the spend set is (wrongly) reported as empty.
    Transaction untouched = new Transaction(txId(5), List.of(baseIn(5)), List.of(out(1000)), 0);
    assertTrue(mempool.add(new Mempool.Tx(untouched, NO_WITS, 100)));

    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    sink.beginReorgBatch();
    sink.applyBlock(new LedgerPoint(1000, hash32(1000)), conwayBlock(List.of(body(0))));
    // One unaccountable block poisons the chunk: its spends cannot be enumerated, so the union is
    // incomplete and the whole chunk must take the full pass.
    sink.applyBlock(new LedgerPoint(1001, hash32(1001)), UNACCOUNTABLE_BLOCK);
    sink.endReorgBatch();

    assertEquals(
        0,
        mempool.revalNoopVerdicts(),
        "a poisoned chunk must decline the no-op fast path — replacing the null with a fresh empty"
            + " list turns the fail-closed signal into a licence to skip");
    assertTrue(mempool.hasTx(txId(5)), "the untouched held tx survives either way");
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

  /** A Conway tx body {@code {0:[inputs], 1:[outputs]}} spending {@code baseIn(i)}. */
  private static byte[] body(int i) {
    return bodySpending(i, 1000);
  }

  /**
   * A DIFFERENT transaction spending the same {@code baseIn(i)} — a distinct body (its output coin
   * differs) and therefore a distinct id, so the block confirms an id bean does not hold while
   * still consuming the held transaction's input.
   */
  private static byte[] conflictingBody(int i) {
    return bodySpending(i, 999);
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
            .writeMapHeader(2)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(baseIn(i).txId())
            .writeUInt(baseIn(i).index());
    w.writeUInt(1).writeArrayHeader(1).writeEncoded(outEnc);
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
