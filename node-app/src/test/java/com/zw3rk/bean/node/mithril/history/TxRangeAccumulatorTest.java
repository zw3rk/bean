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
package com.zw3rk.bean.node.mithril.history;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.BlockSource;
import com.zw3rk.bean.node.mithril.MithrilMmr;
import com.zw3rk.bean.node.mithril.TxRangeRootStoreFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link TxRangeAccumulator} — range closing, empty-range skipping, and leaf ordering. */
final class TxRangeAccumulatorTest {

  private static final int MAGIC = 764_824_073;

  private static byte[] hash32(int fill) {
    byte[] b = new byte[32];
    java.util.Arrays.fill(b, (byte) fill);
    return b;
  }

  private static BlockSource block(long blockNo, byte[]... txHashes) {
    return new BlockSource(
        blockNo,
        blockNo,
        hash32((int) (blockNo + 1)),
        hash32((int) blockNo),
        List.of(txHashes),
        new byte[0]);
  }

  private static byte[] leafHex(byte[] txHash) {
    return java.util.HexFormat.of().formatHex(txHash).getBytes(StandardCharsets.US_ASCII);
  }

  @Test
  void emptyWindowsAdvanceSettledEndWithoutBecomingLeaves(@TempDir Path dir) throws Exception {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, MAGIC)) {
      TxRangeAccumulator acc = new TxRangeAccumulator(store, 0);
      byte[] tx0a = hash32(0xA0);
      byte[] tx0b = hash32(0xA1);
      acc.accept(block(0, tx0a, tx0b)); // range [0,15)
      for (long b = 1; b < 45; b++) {
        acc.accept(block(b)); // ranges [15,30) and [30,45) stay empty
      }
      byte[] tx45a = hash32(0xB0);
      byte[] tx45b = hash32(0xB1);
      acc.accept(block(45, tx45a, tx45b)); // opens range [45,60)
      assertEquals(45, acc.openRangeStart());
      assertEquals(45, store.settledEnd(), "[0,15) appended, [15,45) closed as empty windows");
      acc.accept(block(60)); // forces [45,60) to close
      assertEquals(60, store.settledEnd());

      byte[] range0Root = MithrilMmr.computeRoot(List.of(leafHex(tx0a), leafHex(tx0b)));
      byte[] range45Root = MithrilMmr.computeRoot(List.of(leafHex(tx45a), leafHex(tx45b)));
      byte[] expected =
          MithrilMmr.computeRoot(List.of(masterLeaf(0, range0Root), masterLeaf(45, range45Root)));
      assertArrayEquals(expected, store.rootWithTail(List.of()), "empty windows are not leaves");
    }
  }

  @Test
  void aLeadingRunOfEmptyWindowsIsClosedWhenTheFirstBlockIsFarAhead(@TempDir Path dir)
      throws Exception {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, MAGIC)) {
      TxRangeAccumulator acc = new TxRangeAccumulator(store, 0);
      acc.accept(block(3299)); // mainnet's first 3299 blocks carry no transaction
      assertEquals(3285, store.settledEnd(), "219 empty windows [0,3285) are settled");
      assertEquals(3285, acc.openRangeStart());
    }
  }

  @Test
  void singleTransactionRangeStoresTheRawLeafAsItsRoot(@TempDir Path dir) throws Exception {
    // Upstream: a one-leaf MKTree has no merge step, so the range root is the raw 64-byte ASCII
    // leaf (mainnet [3300,3315) is such a range). Plan section 8 item 1: v2 records hold it.
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, MAGIC)) {
      TxRangeAccumulator acc = new TxRangeAccumulator(store, 0);
      byte[] tx = hash32(0x01);
      acc.accept(block(0, tx));
      acc.accept(block(15)); // closes [0,15)
      assertEquals(15, store.settledEnd());
      assertArrayEquals(
          masterLeaf(0, leafHex(tx)),
          store.rootWithTail(List.of()),
          "the master leaf hashes the raw 64-byte root exactly as upstream");
    }
  }

  @Test
  void aStaleBlockBelowTheOpenRangeIsIgnored(@TempDir Path dir) throws Exception {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, MAGIC)) {
      TxRangeAccumulator acc = new TxRangeAccumulator(store, 0);
      acc.accept(block(0, hash32(0x01), hash32(0x02)));
      acc.accept(block(15)); // [0,15) closed and appended
      acc.accept(block(3, hash32(0x03))); // a re-fed block of the already-settled range
      assertFalse(
          acc.hasPendingTxs(), "an already-settled block must not leak into the open range");
      assertEquals(15, store.settledEnd());
    }
  }

  @Test
  void aRestoredOpenRangeCompletesToTheSameRootAsAnUnbrokenRun(@TempDir Path dir) throws Exception {
    byte[] a = hash32(0x31);
    byte[] b = hash32(0x32);
    byte[] c = hash32(0x33);
    Path dirB = dir.resolve("b");
    Path dirA = dir.resolve("a");
    java.nio.file.Files.createDirectories(dirA);
    java.nio.file.Files.createDirectories(dirB);
    byte[] unbroken;
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dirA, MAGIC)) {
      TxRangeAccumulator acc = new TxRangeAccumulator(store, 0);
      acc.accept(block(2, a, b));
      acc.accept(block(9, c));
      acc.accept(block(15));
      unbroken = store.rootWithTail(List.of());
    }
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dirB, MAGIC)) {
      TxRangeAccumulator first = new TxRangeAccumulator(store, 0);
      first.accept(block(2, a, b));
      List<TxRangeAccumulator.TxEntry> open = first.pendingSnapshot();
      assertEquals(2, open.size());
      // "restart": a fresh accumulator takes over the open range
      TxRangeAccumulator second = new TxRangeAccumulator(store, store.settledEnd(), open);
      second.accept(block(9, c));
      second.accept(block(15));
      assertArrayEquals(unbroken, store.rootWithTail(List.of()));
    }
  }

  /**
   * The master-MMR leaf for one range: {@code Blake2s256(ASCII "{start}-{end}" || perRangeRoot)}.
   */
  private static byte[] masterLeaf(long start, byte[] perRangeRoot) {
    String key =
        start
            + "-"
            + (start + com.zw3rk.bean.node.mithril.TxRangeRootStore.BLOCK_RANGE_LENGTH);
    return com.zw3rk.bean.crypto.Blake2s.hash256(
        key.getBytes(StandardCharsets.US_ASCII), perRangeRoot);
  }

  @Test
  void sortsTransactionHashesLexicographicallyWithinOneBlockNotByInsertionOrder(@TempDir Path dir)
      throws Exception {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, MAGIC)) {
      byte[] high = hash32(0xFF); // lexicographically last
      byte[] low = hash32(0x01); // lexicographically first
      TxRangeAccumulator acc = new TxRangeAccumulator(store, 0);
      acc.accept(block(0, high, low)); // inserted high-then-low
      acc.accept(block(15)); // forces [0,15) to close

      byte[] sortedRangeRoot = MithrilMmr.computeRoot(List.of(leafHex(low), leafHex(high)));
      byte[] insertionOrderWrongRoot = MithrilMmr.computeRoot(List.of(leafHex(high), leafHex(low)));
      byte[] sortedExpected = masterLeaf(0, sortedRangeRoot); // the only range -> n=1 outer tree
      byte[] insertionOrderWrong = masterLeaf(0, insertionOrderWrongRoot);
      byte[] actual = store.rootWithTail(List.of());
      assertArrayEquals(
          sortedExpected, actual, "must sort hashes lexicographically, not keep insertion order");
      assertNotEquals(
          java.util.HexFormat.of().formatHex(insertionOrderWrong),
          java.util.HexFormat.of().formatHex(actual),
          "sanity: the two orderings must actually differ, or this test proves nothing");
    }
  }

  @Test
  void ordersByBlockNumberBeforeHashAcrossMultipleBlocksInOneRange(@TempDir Path dir)
      throws Exception {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, MAGIC)) {
      // Block 5's tx hash sorts lexicographically BEFORE block 2's, but block number must still
      // win.
      byte[] block2Tx = hash32(0xEE);
      byte[] block5Tx = hash32(0x11);
      TxRangeAccumulator acc = new TxRangeAccumulator(store, 0);
      acc.accept(block(2, block2Tx));
      acc.accept(block(5, block5Tx));
      acc.accept(block(15)); // close [0,15)

      byte[] rangeRoot = MithrilMmr.computeRoot(List.of(leafHex(block2Tx), leafHex(block5Tx)));
      byte[] expected = masterLeaf(0, rangeRoot);
      assertArrayEquals(expected, store.rootWithTail(List.of()));
    }
  }

  @Test
  void aDanglingOpenRangeIsNeverForceClosed(@TempDir Path dir) throws Exception {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, MAGIC)) {
      TxRangeAccumulator acc = new TxRangeAccumulator(store, 0);
      acc.accept(block(0, hash32(0x01)));
      assertTrue(acc.hasPendingTxs());
      assertEquals(0, store.settledEnd(), "an open range must never be appended early");
    }
  }

  @Test
  void rejectsAMisalignedStartingPoint(@TempDir Path dir) throws Exception {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, MAGIC)) {
      org.junit.jupiter.api.Assertions.assertThrows(
          IllegalArgumentException.class, () -> new TxRangeAccumulator(store, 7));
    }
  }
}
