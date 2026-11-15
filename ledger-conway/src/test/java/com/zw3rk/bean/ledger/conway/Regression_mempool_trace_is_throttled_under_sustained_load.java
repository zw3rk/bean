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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>LF-7 mempool tracing must cost O(log n) lines under a sustained at-cap flood, not O(n).</b>
 *
 * <p>Why: LF-7 justified always-on mutation tracing with "mutations are infrequent — bounded by tx
 * throughput, not a hot read path". At the tx-count cap that assumption inverts. Every admit forces
 * an evict, so each transaction emits <b>two</b> lines — the {@code EVICT(at-cap-oldest)} and the
 * {@code INSERT}. Measured on the magic-164 producer at ~600 tx/s with the pool pinned at its
 * 10,000 cap: 9,953 of the last 20,000 lines were the single {@code EVICT(at-cap-oldest)} line and
 * {@code node.log} grew at 493 MB/h, which nearly filled the producer's disk.
 *
 * <p>The fix is a throttle, not a silence: {@code -Dcardano.bean.mempool.trace=false} would take
 * the diagnostically valuable INSERT/DROP lines with it, and the operator relies on those. Each
 * per-transaction class logs its first occurrence and then one per power of two, with a counter
 * accessor so the suppressed rate stays observable — the established {@code
 * MempoolTxConsumer.droppedAtCap} idiom.
 *
 * <p>And the throttle must not blind the facility it protects: a <b>local-origin</b> transaction is
 * never throttled, because LF-7's stated purpose is pinning where a <em>submitted</em> transaction
 * was lost, and N2C submissions are operator-driven and rare while the relayed side is the flood.
 *
 * <p>Pure logging: no admission verdict, no held set and no counter changes here, so this needs no
 * flag.
 */
final class Regression_mempool_trace_is_throttled_under_sustained_load {

  private static final long COIN = 2_000_000L;
  private static final byte[] NO_WITS = new CborWriter().writeMapHeader(0).toByteArray();

  /** Admits at the cap, i.e. the number of evict+insert pairs the flood produces. */
  private static final int FLOOD = 1_000;

  // ---- (-) the heart of the fix: a sustained at-cap flood must not log per transaction ---------

  @Test
  @DisplayName("(-) a sustained at-cap flood logs O(log n) lines, not two per transaction")
  void sustainedAtCapFloodDoesNotLogPerTransaction() {
    int cap = 32;
    Mempool mempool = atCapPool(cap, FLOOD + cap + 2);

    long linesBefore = mempool.tracedLineCount();
    for (int i = 0; i < FLOOD; i++) {
      assertInstanceOf(
          Mempool.Accepted.class, mempool.admit(stx(baseInput(cap + i)), false), "at-cap admit");
    }
    long emitted = mempool.tracedLineCount() - linesBefore;

    // Unthrottled this is 2 * FLOOD = 2000 lines. Throttled, each of the two classes logs the
    // first occurrence and then one per power of two: 2 * (floor(log2(1000)) + 1) = 20. The bound
    // is deliberately generous so the assertion is about the ORDER, not an exact line count.
    assertTrue(
        emitted <= 32,
        "a "
            + FLOOD
            + "-transaction at-cap flood must not log per transaction, but emitted "
            + emitted
            + " lines");
  }

  @Test
  @DisplayName("(+) nothing becomes invisible: the per-class counters stay exact")
  void throttledClassesRemainObservableThroughTheirCounters() {
    int cap = 32;
    Mempool mempool = atCapPool(cap, FLOOD + cap + 2);

    long evictsBefore = mempool.atCapEvictCount();
    long insertsBefore = mempool.relayedInsertCount();
    for (int i = 0; i < FLOOD; i++) {
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(stx(baseInput(cap + i)), false));
    }

    assertEquals(
        FLOOD,
        mempool.atCapEvictCount() - evictsBefore,
        "every at-cap shed is counted even when its line is throttled");
    assertEquals(
        FLOOD,
        mempool.relayedInsertCount() - insertsBefore,
        "every relayed insert is counted even when its line is throttled");
  }

  // ---- (+) the throttle must not blind LF-7's actual purpose ------------------------------------

  @Test
  @DisplayName("(+) a local-origin INSERT is never throttled and never counted as relayed")
  void localOriginInsertsAreAlwaysLogged() {
    Mempool mempool = new Mempool(baseOf(8), null, -1, 1 << 22);
    mempool.setMaxTxCount(8);

    long linesBefore = mempool.tracedLineCount();
    for (int i = 0; i < 6; i++) {
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(stx(baseInput(i)), true), "local");
    }

    assertEquals(
        6,
        mempool.tracedLineCount() - linesBefore,
        "every local-origin submission must still get its own INSERT line");
    assertEquals(0, mempool.relayedInsertCount(), "a local insert is not a relayed insert");
  }

  // ---- helpers ---------------------------------------------------------------------------------

  /** A full-validation pool with the live producer's at-cap policy armed, filled to {@code cap}. */
  private static Mempool atCapPool(int cap, int baseSize) {
    Mempool mempool = new Mempool(baseOf(baseSize), null, -1, 1 << 26);
    mempool.setMaxTxCount(cap);
    mempool.setAtCapShedOldest(true);
    for (int i = 0; i < cap; i++) {
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(stx(baseInput(i)), false), "fill");
    }
    assertEquals(cap, mempool.size(), "pool at the cap");
    return mempool;
  }

  private static Transaction.Input baseInput(int i) {
    byte[] id = new byte[32];
    id[0] = (byte) i;
    id[1] = (byte) (i >> 8);
    id[2] = (byte) (i >> 16);
    return new Transaction.Input(id, 0);
  }

  private static Map<Transaction.Input, UtxoEntry> baseOf(int n) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (int i = 0; i < n; i++) {
      base.put(baseInput(i), UtxoEntry.ofCoin(COIN));
    }
    return base;
  }

  /** A standalone Conway tx spending {@code input} into one no-credential output, fee 0. */
  private static byte[] stx(Transaction.Input input) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input.txId())
            .writeUInt(input.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.noCredential()) // no-credential output — spendable with no witness
            .writeUInt(1)
            .writeUInt(COIN)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(NO_WITS)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    java.util.Arrays.fill(out, (byte) value);
    return out;
  }
}
