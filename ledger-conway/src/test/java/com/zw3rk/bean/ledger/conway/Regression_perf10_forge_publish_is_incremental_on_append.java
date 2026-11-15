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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>T22's copy-on-write publish re-copied the entire mempool on every admit.</b>
 *
 * <p>{@code refreshForgeSnapshot()} runs at the end of every mutating operation and did a full
 * {@code List.copyOf(accepted.values())} plus a full {@code Set.copyOf(localOriginIds)} — under
 * the monitor. Measured at n=44k that is 2.91 ms per mutation; the 2026-08-28 profile of the
 * magic-164 producer under a transaction flood attributed ~12% of application CPU to it. Because
 * the cost is paid per mutation and scales with the pool, ingest degrades quadratically exactly
 * when the pool is deep and throughput matters most.
 *
 * <p>The usual mutation is an APPEND of one transaction. Publishing an append does not require
 * re-copying what was already published: indices below the published length are frozen, so a new
 * immutable view can share the backing array and only the tail is written. Removals and clears
 * still rebuild — they are rare (a drain is ~3/min, one per adopted block) and cannot share a
 * prefix.
 *
 * <p>The publish contract is unchanged: readers still see an immutable list, still at most one
 * committed mutation behind, still without taking the monitor.
 */
final class Regression_perf10_forge_publish_is_incremental_on_append {

  private static final int PRELOAD = 20_000;
  private static final int APPENDS = 2_000;

  /** Pre-fix an append republished ~20k entries; a full copy alone is ~80 KB of array. */
  private static final long BUDGET_BYTES_PER_APPEND = 4 * 1024;

  private static byte[] id(int n) {
    return Blake2b.hash256(ByteBuffer.allocate(4).putInt(n).array());
  }

  private static Transaction.Output out(long coin) {
    byte[] noCredential = new byte[29];
    Arrays.fill(noCredential, (byte) 0x80);
    return new Transaction.Output(noCredential, Transaction.Value.ada(coin));
  }

  /** Tx {@code n}; the coin carries n: the id is the body hash, so distinct n are distinct txs. */
  private static Transaction typed(int n) {
    return new Transaction(id(n), List.of(), List.of(out(1000L + n)), 0);
  }

  private static Mempool.Tx tx(int n) {
    return MempoolTxs.of(typed(n));
  }

  /** The real id of tx {@code n} (HC29: the hash of its body). */
  private static byte[] txId(int n) {
    return MempoolTxs.txId(typed(n));
  }

  private static long allocatedBytes() {
    var bean = ManagementFactory.getThreadMXBean();
    Assumptions.assumeTrue(
        bean instanceof com.sun.management.ThreadMXBean, "no allocation counters on this JVM");
    var sun = (com.sun.management.ThreadMXBean) bean;
    Assumptions.assumeTrue(sun.isThreadAllocatedMemorySupported(), "allocation counters disabled");
    sun.setThreadAllocatedMemoryEnabled(true);
    return sun.getThreadAllocatedBytes(Thread.currentThread().getId());
  }

  @Test
  @DisplayName("(-) admitting into a deep mempool must not re-copy the whole pool per admit")
  void appendPublishDoesNotScaleWithPoolDepth() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    for (int i = 0; i < PRELOAD; i++) {
      assertTrue(mempool.add(tx(i)), "preloaded");
    }
    assertEquals(PRELOAD, mempool.forgeSnapshot().size());

    // Built before the window: encoding and decoding a tx's bytes (HC29) is not the publish.
    List<Mempool.Tx> appended = new java.util.ArrayList<>(APPENDS);
    for (int i = 0; i < APPENDS; i++) {
      appended.add(tx(PRELOAD + i));
    }
    long before = allocatedBytes();
    for (int i = 0; i < APPENDS; i++) {
      assertTrue(mempool.add(appended.get(i)), "appended");
    }
    long perAppend = (allocatedBytes() - before) / APPENDS;

    assertTrue(
        perAppend < BUDGET_BYTES_PER_APPEND,
        "publishing one appended tx into a "
            + PRELOAD
            + "-tx mempool allocated "
            + perAppend
            + " bytes; budget is "
            + BUDGET_BYTES_PER_APPEND
            + ". This is paid under the monitor on every admit.");
  }

  @Test
  @DisplayName("(+) the published view stays exactly the held set across append/remove/re-append")
  void publishedViewTracksTheHeldSetExactly() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    for (int i = 0; i < 50; i++) {
      assertTrue(mempool.add(tx(i)));
    }
    assertSnapshotMatches(mempool, expected(0, 50));

    // A removal cannot share a prefix — it must rebuild, and it must not leave the drained tx
    // visible to the forge.
    mempool.remove(List.of(txId(10), txId(20), txId(30)));
    List<byte[]> afterRemove = new ArrayList<>();
    for (int i = 0; i < 50; i++) {
      if (i != 10 && i != 20 && i != 30) {
        afterRemove.add(txId(i));
      }
    }
    assertSnapshotMatches(mempool, afterRemove);

    // Appending after a rebuild must resume sharing without resurrecting the removed entries.
    for (int i = 50; i < 60; i++) {
      assertTrue(mempool.add(tx(i)));
    }
    List<byte[]> afterReAppend = new ArrayList<>(afterRemove);
    for (int i = 50; i < 60; i++) {
      afterReAppend.add(txId(i));
    }
    assertSnapshotMatches(mempool, afterReAppend);
  }

  @Test
  @DisplayName("(+) an older published view is never mutated by a later append")
  void anAlreadyPublishedViewIsImmutableAcrossLaterAppends() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    for (int i = 0; i < 10; i++) {
      assertTrue(mempool.add(tx(i)));
    }
    List<Mempool.Tx> held = mempool.forgeSnapshot();
    assertEquals(10, held.size());

    // Sharing a backing array is only safe if a published view can never observe a later write.
    for (int i = 10; i < 5_000; i++) {
      assertTrue(mempool.add(tx(i)));
    }
    assertEquals(10, held.size(), "the earlier view must not have grown");
    for (int i = 0; i < 10; i++) {
      assertArrayEqualsHex(txId(i), held.get(i).transaction().txId(), "element " + i + " changed");
    }
  }

  private static List<byte[]> expected(int from, int toExclusive) {
    List<byte[]> ids = new ArrayList<>();
    for (int i = from; i < toExclusive; i++) {
      ids.add(txId(i));
    }
    return ids;
  }

  private static void assertSnapshotMatches(Mempool mempool, List<byte[]> want) {
    for (List<Mempool.Tx> view : List.of(mempool.forgeSnapshot(), mempool.serveSnapshot())) {
      assertEquals(want.size(), view.size(), "published size");
      for (int i = 0; i < want.size(); i++) {
        assertArrayEqualsHex(want.get(i), view.get(i).transaction().txId(), "at index " + i);
      }
    }
    assertEquals(want.size(), mempool.snapshot().size(), "synchronized view agrees");
  }

  private static void assertArrayEqualsHex(byte[] want, byte[] got, String why) {
    assertTrue(
        Arrays.equals(want, got),
        why + ": want " + java.util.HexFormat.of().formatHex(want).substring(0, 12));
  }
}
