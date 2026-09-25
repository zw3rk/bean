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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (S-FLUSH, delete half): {@code delete} must not treat every memtable {@code Present}
 * as unflushed.
 *
 * <p><b>The defect.</b> {@code LsmUtxoStore.delete} removed a memtable {@code Present} outright, no
 * tombstone, on the assumption that the key had never reached a run. That is only true while the
 * memtable copy is the only copy. It is not after a re-put at or below the flushed frontier (what a
 * below-frontier restore writes, at the rollback target), nor after a flush that published its run
 * but did not drop the memtable. In each case removing the memtable copy uncovers the older copy
 * beneath — in a run, or on the overlay in the immutable base — and the spent output reads as live
 * again.
 *
 * <p><b>The rule.</b> A memtable {@code Present} written above the flushed frontier is the only
 * copy (every run holds only entries at or below it) and may be removed; at or below the frontier
 * the spend is a tombstone. The plain create-then-spend inside the volatile window keeps its
 * tombstone-free fast path.
 */
final class Regression_s_flush_delete_tombstones_a_shadowing_memtable_present {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  private static byte[] txId(int n) {
    byte[] id = new byte[32];
    id[31] = (byte) n;
    return id;
  }

  /**
   * (−) The key is in a published run AND Present in the memtable. A spend must not uncover the
   * run's copy — live, after a flush, or after a reopen.
   */
  @Test
  void aSpendOfAMemtablePresentThatAlsoLivesInARunIsATombstone(@TempDir Path dir) throws Exception {
    byte[] k = txId(1);
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BPK)) {
      store.put(k, 0, new byte[] {7}, 10);
      store.flush(10); // k is now in a run, and gone from the memtable
      store.put(k, 0, new byte[] {7}, 10); // re-put at the frontier — memtable Present over a run

      store.delete(k, 0, 20);
      assertFalse(
          store.lookup(k, 0) instanceof UtxoLookup.Present,
          "the spend uncovered the run's copy — a spent output is live again");

      store.flush(20);
      assertFalse(store.lookup(k, 0) instanceof UtxoLookup.Present, "resurrected by the flush");
    }
    try (LsmUtxoStore reopened = LsmUtxoStore.open(dir, BPK)) {
      assertFalse(reopened.lookup(k, 0) instanceof UtxoLookup.Present, "resurrected on reopen");
      // Still writable.
      reopened.put(txId(2), 0, new byte[] {8}, 30);
      reopened.flush(30);
      assertArrayEquals(new byte[] {8}, reopened.get(txId(2), 0).orElseThrow());
    }
  }

  /**
   * (−) Overlay-over-base: a below-frontier restore re-puts a base value at the rollback target.
   * Spending it again must leave the overlay answering {@code Tombstone}, because {@code Absent}
   * sends the caller down to the base, which still holds the spent output.
   */
  @Test
  void aSpendOfARestoredBaseValueIsATombstone(@TempDir Path dir) throws Exception {
    byte[] k = txId(1);
    try (LsmUtxoStore overlay = LsmUtxoStore.create(dir, BPK)) {
      overlay.setBaseFloor((txId, ix) -> Arrays.equals(txId, k) && ix == 0);
      overlay.flush(10); // the durable frontier is at slot 10
      overlay.put(k, 0, new byte[] {7}, 5); // restore to a target below it: the base value again

      overlay.delete(k, 0, 20);
      assertInstanceOf(
          UtxoLookup.Tombstone.class,
          overlay.lookup(k, 0),
          "Absent here lets the caller fall through to the base and read the spent output");

      overlay.flush(20);
      assertInstanceOf(UtxoLookup.Tombstone.class, overlay.lookup(k, 0));
    }
  }

  /** (+) An unflushed create spent inside the volatile window still cancels out, no tombstone. */
  @Test
  void anUnflushedCreateThatIsSpentStillCancelsOut(@TempDir Path dir) throws Exception {
    byte[] k = txId(1);
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BPK)) {
      store.put(txId(9), 0, new byte[] {9}, 5);
      store.flush(5); // a run exists, but it does not hold k
      store.put(k, 0, new byte[] {7}, 10);

      store.delete(k, 0, 11);
      assertInstanceOf(UtxoLookup.Absent.class, store.lookup(k, 0));
      assertEquals(0, store.memtableSize(), "the fast path still leaves nothing behind");
    }
  }

  /** (+) A memtable Present over a run TOMBSTONE may be removed: the run already says spent. */
  @Test
  void aMemtablePresentOverARunTombstoneStillReadsSpent(@TempDir Path dir) throws Exception {
    byte[] k = txId(1);
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BPK)) {
      store.put(k, 0, new byte[] {7}, 10);
      store.flush(10);
      store.delete(k, 0, 20);
      store.flush(20); // newest run: tombstone
      store.put(k, 0, new byte[] {7}, 15); // a restore re-puts the value

      store.delete(k, 0, 30);
      assertFalse(store.lookup(k, 0) instanceof UtxoLookup.Present);
    }
  }
}
