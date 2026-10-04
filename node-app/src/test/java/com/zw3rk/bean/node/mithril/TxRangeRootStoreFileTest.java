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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2s;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link TxRangeRootStoreFile} — the real {@code ctx-ranges.bin}/{@code ctx-ranges.ckpt}-backed
 * {@link TxRangeRootStore} (plan §5 MW3). Cross-checks every fold against an independent
 * reimplementation of the exact algorithm the class Javadoc specifies (append-merge then
 * right-to-left bag, {@code Blake2s256(right||left)}), and exercises the crash-truncate contract
 * the frozen interface's class Javadoc requires ("truncate {@code ctx-ranges.bin} to {@code
 * Checkpoint#recordCount()} ... on open").
 */
final class TxRangeRootStoreFileTest {

  private static final int NETWORK_MAGIC = 764824073; // mainnet, data/mithril provenance

  private static byte[] hash(int fill) {
    byte[] h = new byte[TxRangeRootStore.HASH_SIZE];
    java.util.Arrays.fill(h, (byte) fill);
    return h;
  }

  /** Independent reimplementation of the map-leaf + fold, to cross-check the store's own fold. */
  private static byte[] mapLeaf(long start, byte[] root) {
    String key = start + "-" + (start + TxRangeRootStore.BLOCK_RANGE_LENGTH);
    return Blake2s.hash256(key.getBytes(StandardCharsets.US_ASCII), root);
  }

  private static byte[] expectedRoot(List<TxRangeRootStore.RangeRoot> ranges) {
    List<byte[]> leaves = new ArrayList<>();
    for (TxRangeRootStore.RangeRoot r : ranges) {
      leaves.add(mapLeaf(r.start(), r.root()));
    }
    return MithrilMmr.computeRoot(leaves);
  }

  @Test
  void freshStoreIsEmpty(@TempDir Path dir) throws IOException {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      assertEquals(0L, store.settledEnd());
      assertTrue(store.peaks().isEmpty());
    }
  }

  @Test
  void appendOneRangeProducesOnePeakEqualToItsMapLeaf(@TempDir Path dir) throws IOException {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      byte[] root = hash(0x11);
      store.append(0, root);
      assertEquals(15L, store.settledEnd());
      List<TxRangeRootStore.Peak> peaks = store.peaks();
      assertEquals(1, peaks.size());
      assertEquals(0, peaks.get(0).height());
      assertArrayEquals(mapLeaf(0, root), peaks.get(0).root());
    }
  }

  @Test
  void appendRejectsNonAscendingStart(@TempDir Path dir) throws IOException {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      store.append(30, hash(1));
      assertThrows(IllegalArgumentException.class, () -> store.append(30, hash(2)));
      assertThrows(IllegalArgumentException.class, () -> store.append(15, hash(2)));
    }
  }

  @Test
  void appendRejectsAWrongSizedRoot(@TempDir Path dir) throws IOException {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      assertThrows(IllegalArgumentException.class, () -> store.append(0, new byte[16]));
    }
  }

  @Test
  void foldOverSevenRangesMatchesAnIndependentMmrFold(@TempDir Path dir) throws IOException {
    // 7 is not a power of two, so this exercises the bagging path (more than one peak remains).
    List<TxRangeRootStore.RangeRoot> ranges = new ArrayList<>();
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      for (int i = 0; i < 7; i++) {
        long start = i * (long) TxRangeRootStore.BLOCK_RANGE_LENGTH;
        byte[] root = hash(0x20 + i);
        ranges.add(new TxRangeRootStore.RangeRoot(start, root));
        store.append(start, root);
      }
      assertArrayEquals(expectedRoot(ranges), store.rootWithTail(List.of()));
    }
  }

  @Test
  void rootWithTailContinuesThePersistedPeaksWithTheTailThenBags(@TempDir Path dir)
      throws IOException {
    List<TxRangeRootStore.RangeRoot> settled = new ArrayList<>();
    List<TxRangeRootStore.RangeRoot> tail = new ArrayList<>();
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      for (int i = 0; i < 3; i++) {
        long start = i * (long) TxRangeRootStore.BLOCK_RANGE_LENGTH;
        byte[] root = hash(0x30 + i);
        settled.add(new TxRangeRootStore.RangeRoot(start, root));
        store.append(start, root);
      }
      for (int i = 3; i < 5; i++) {
        long start = i * (long) TxRangeRootStore.BLOCK_RANGE_LENGTH;
        tail.add(new TxRangeRootStore.RangeRoot(start, hash(0x40 + i)));
      }
      List<TxRangeRootStore.RangeRoot> all = new ArrayList<>(settled);
      all.addAll(tail);
      assertArrayEquals(expectedRoot(all), store.rootWithTail(tail));
      // rootWithTail must not mutate the store's own persisted state.
      assertEquals(45L, store.settledEnd());
      assertEquals(2, store.peaks().size()); // 3 settled leaves -> peaks at height 1 and height 0
    }
  }

  @Test
  void rootWithTailRejectsATailElementBelowSettledEnd(@TempDir Path dir) throws IOException {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      store.append(0, hash(1));
      assertThrows(
          IllegalArgumentException.class,
          () -> store.rootWithTail(List.of(new TxRangeRootStore.RangeRoot(0, hash(2)))));
    }
  }

  @Test
  void rootWithTailRejectsAnUnalignedOrOutOfOrderTailElement(@TempDir Path dir) throws IOException {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      store.append(0, hash(1));
      assertThrows(
          IllegalArgumentException.class,
          () -> store.rootWithTail(List.of(new TxRangeRootStore.RangeRoot(20, hash(2)))));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              store.rootWithTail(
                  List.of(
                      new TxRangeRootStore.RangeRoot(30, hash(2)),
                      new TxRangeRootStore.RangeRoot(15, hash(3)))));
    }
  }

  @Test
  void rebuildPeaksAtReproducesAStrictPrefix(@TempDir Path dir) throws IOException {
    List<TxRangeRootStore.RangeRoot> ranges = new ArrayList<>();
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      for (int i = 0; i < 5; i++) {
        long start = i * (long) TxRangeRootStore.BLOCK_RANGE_LENGTH;
        byte[] root = hash(0x50 + i);
        ranges.add(new TxRangeRootStore.RangeRoot(start, root));
        store.append(start, root);
      }
      // prefixEnd = 45 (start of range index 3): only ranges with start < 45, i.e. indices 0,1,2.
      List<TxRangeRootStore.Peak> rebuilt = store.rebuildPeaksAt(45);
      List<TxRangeRootStore.RangeRoot> expected = ranges.subList(0, 3);
      List<byte[]> leaves = new ArrayList<>();
      for (TxRangeRootStore.RangeRoot r : expected) {
        leaves.add(mapLeaf(r.start(), r.root()));
      }
      // Fold the expected prefix the same way append does, to compare peak-for-peak.
      java.util.ArrayDeque<TxRangeRootStore.Peak> manual = new java.util.ArrayDeque<>();
      for (byte[] leaf : leaves) {
        TxRangeRootStore.Peak cur = new TxRangeRootStore.Peak(0, leaf);
        while (!manual.isEmpty() && manual.peekLast().height() == cur.height()) {
          TxRangeRootStore.Peak left = manual.removeLast();
          cur =
              new TxRangeRootStore.Peak(cur.height() + 1, Blake2s.hash256(left.root(), cur.root()));
        }
        manual.addLast(cur);
      }
      assertEquals(new ArrayList<>(manual), rebuilt);
    }
  }

  @Test
  void rebuildPeaksAtNeverMutatesTheStore(@TempDir Path dir) throws IOException {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      store.append(0, hash(1));
      store.append(15, hash(2));
      List<TxRangeRootStore.Peak> before = store.peaks();
      store.rebuildPeaksAt(15); // prefix of 1 range
      assertEquals(before, store.peaks());
      assertEquals(30L, store.settledEnd());
    }
  }

  @Test
  void stateSurvivesACleanCloseAndReopen(@TempDir Path dir) throws IOException {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      store.append(0, hash(1));
      store.append(15, hash(2));
      store.append(30, hash(3));
    }
    try (TxRangeRootStoreFile reopened = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      assertEquals(45L, reopened.settledEnd());
      assertEquals(2, reopened.peaks().size()); // 3 leaves -> peaks at height 1 and height 0
      byte[] rootAfterReopen = reopened.rootWithTail(List.of());
      reopened.append(45, hash(4)); // still appendable after reopen
      assertEquals(60L, reopened.settledEnd());
      assertTrue(rootAfterReopen.length == TxRangeRootStore.HASH_SIZE);
    }
  }

  @Test
  void aNetworkMagicMismatchOnReopenIsRefused(@TempDir Path dir) throws IOException {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      store.append(0, hash(1));
    }
    IOException e =
        assertThrows(IOException.class, () -> TxRangeRootStoreFile.open(dir, NETWORK_MAGIC + 1));
    assertTrue(e.getMessage().contains("networkMagic"), e.getMessage());
  }

  // ---- crash-truncate (plan §5 MW3 gate) ---------------------------------------------------

  @Test
  void aTornTrailingRecordBeyondTheCheckpointIsTruncatedOnOpen(@TempDir Path dir)
      throws IOException {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      store.append(0, hash(1));
      store.append(15, hash(2));
    }
    // Simulate a crash that landed the 3rd record's bytes (durably fsynced) but never reached the
    // matching checkpoint commit: append one more raw record directly to ctx-ranges.bin, bypassing
    // the store's own API so the checkpoint is NOT updated to match.
    Path dataFile = dir.resolve("ctx-ranges.bin");
    byte[] tornRecord = new TxRangeRootStore.RangeRoot(30, hash(3)).encode();
    try (FileChannel ch = FileChannel.open(dataFile, StandardOpenOption.WRITE)) {
      ch.write(java.nio.ByteBuffer.wrap(tornRecord), ch.size());
    }
    long sizeWithTornRecord = Files.size(dataFile);
    assertTrue(
        sizeWithTornRecord > TxRangeRootStore.HEADER_SIZE + 2L * TxRangeRootStore.RECORD_SIZE);

    try (TxRangeRootStoreFile reopened = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      // The torn 3rd record must be invisible: state matches exactly the pre-crash 2-record store.
      assertEquals(30L, reopened.settledEnd());
      assertEquals(1, reopened.peaks().size());
      // And the on-disk file itself was physically truncated back.
      assertEquals(
          TxRangeRootStore.HEADER_SIZE + 2L * TxRangeRootStore.RECORD_SIZE, Files.size(dataFile));
      // The store remains writable and ascending-only from the recovered position.
      reopened.append(30, hash(3));
      assertEquals(45L, reopened.settledEnd());
    }
  }

  @Test
  void aCorruptCheckpointCrcIsRefusedRatherThanSilentlyTrusted(@TempDir Path dir)
      throws IOException {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      store.append(0, hash(1));
    }
    Path checkpointFile = dir.resolve("ctx-ranges.ckpt");
    byte[] bytes = Files.readAllBytes(checkpointFile);
    bytes[10] ^= 0x01; // flip one body byte; the trailing CRC32 must catch it
    Files.write(checkpointFile, bytes);

    IOException e =
        assertThrows(IOException.class, () -> TxRangeRootStoreFile.open(dir, NETWORK_MAGIC));
    assertTrue(e.getMessage().contains("ctx-ranges.ckpt"), e.getMessage());
  }

  @Test
  void aMissingCheckpointWithAnExistingDataFileIsRefused(@TempDir Path dir) throws IOException {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      store.append(0, hash(1));
    }
    Files.delete(dir.resolve("ctx-ranges.ckpt"));
    assertThrows(IOException.class, () -> TxRangeRootStoreFile.open(dir, NETWORK_MAGIC));
  }

  @Test
  void aDataFileShorterThanItsCheckpointClaimsIsRefused(@TempDir Path dir) throws IOException {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      store.append(0, hash(1));
      store.append(15, hash(2));
    }
    Path dataFile = dir.resolve("ctx-ranges.bin");
    try (FileChannel ch = FileChannel.open(dataFile, StandardOpenOption.WRITE)) {
      ch.truncate(
          TxRangeRootStore.HEADER_SIZE + TxRangeRootStore.RECORD_SIZE); // drop the 2nd record
    }
    assertThrows(IOException.class, () -> TxRangeRootStoreFile.open(dir, NETWORK_MAGIC));
  }
}
