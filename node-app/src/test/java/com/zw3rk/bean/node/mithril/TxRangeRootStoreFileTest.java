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
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link TxRangeRootStoreFile} — the real {@code ctx-ranges.bin}/{@code ctx-ranges.ckpt}-backed
 * {@link TxRangeRootStore} (plan §5 MW3). Cross-checks every fold against an independent
 * reimplementation of the exact algorithm the class Javadoc specifies (append-merge then
 * right-to-left bag, {@code Blake2s256(right||left)}), and exercises the fail-closed open rule the
 * frozen interface's class Javadoc requires (refuse on any inconsistency; tolerate and discard only
 * an uncommitted tail of at most one complete-or-partial record beyond the checkpoint's committed
 * prefix, never reading it).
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
  void appendRejectsAStartThatIsNotExactlySettledEnd(@TempDir Path dir) throws IOException {
    // Frozen interface, REVIEW round-2 (Low), now the stated contract: start must equal
    // settledEnd() EXACTLY -- not "greater than the last start" -- so a caller cannot skip ahead
    // over an unrecorded (not-yet-decided-empty) window.
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      assertThrows(
          IllegalArgumentException.class,
          () -> store.append(30, hash(1)),
          "settledEnd() is 0; appending at 30 skips over an undecided window");
      store.append(0, hash(1));
      assertThrows(IllegalArgumentException.class, () -> store.append(0, hash(2)));
      assertThrows(IllegalArgumentException.class, () -> store.append(30, hash(2)));
      store.append(15, hash(2)); // the one value that equals settledEnd() now succeeds
      assertEquals(30L, store.settledEnd());
    }
  }

  @Test
  void appendRejectsAnUnalignedStart(@TempDir Path dir) throws IOException {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      assertThrows(IllegalArgumentException.class, () -> store.append(7, hash(1)));
    }
  }

  // ---- v2: 32- or 64-byte roots, the empty-range primitive (round-2 architect decision items 1,2)

  @Test
  void appendAcceptsARawSixtyFourByteSingleLeafRoot(@TempDir Path dir) throws IOException {
    // Round-2 item 1 (plan §8): a one-tx range's MKTree has no merge step, so its root is the raw,
    // un-hashed 64-byte leaf -- the real mainnet [3300,3315) case (High finding). v1's fixed
    // HASH_SIZE-byte RangeRoot could not hold this at all; v2's RangeRoot accepts either length.
    byte[] rawLeaf = new byte[TxRangeRootStore.RAW_SINGLE_LEAF_SIZE];
    java.util.Arrays.fill(rawLeaf, (byte) 0x61);
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      store.append(0, rawLeaf);
      assertEquals(15L, store.settledEnd());
      List<TxRangeRootStore.Peak> peaks = store.peaks();
      assertEquals(1, peaks.size());
      assertArrayEquals(mapLeaf(0, rawLeaf), peaks.get(0).root());
      // Survives a reopen: the committed prefix's variable-length record is parsed correctly.
    }
    try (TxRangeRootStoreFile reopened = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      assertEquals(15L, reopened.settledEnd());
      assertArrayEquals(mapLeaf(0, rawLeaf), reopened.peaks().get(0).root());
      reopened.append(15, hash(1)); // a mixed-length sequence (64-byte then 32-byte) round-trips
      assertEquals(30L, reopened.settledEnd());
    }
  }

  @Test
  void appendEmptyAdvancesSettledEndWithoutARecordOrAPeak(@TempDir Path dir) throws IOException {
    // Round-2 item 2: mainnet blocks 0-3,299 are 220 consecutive empty windows; without this
    // primitive settledEnd could never advance past 0 for that whole prefix.
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      for (long s = 0;
          s < 220 * (long) TxRangeRootStore.BLOCK_RANGE_LENGTH;
          s += TxRangeRootStore.BLOCK_RANGE_LENGTH) {
        store.appendEmpty(s);
      }
      assertEquals(220L * TxRangeRootStore.BLOCK_RANGE_LENGTH, store.settledEnd());
      assertTrue(store.peaks().isEmpty(), "an empty window is never a leaf (round-2 item 2)");
      // A non-empty range can follow immediately, at exactly the advanced settledEnd().
      store.append(store.settledEnd(), hash(1));
      assertEquals(1, store.peaks().size());
    }
  }

  @Test
  void appendEmptyRejectsAStartThatIsNotExactlySettledEnd(@TempDir Path dir) throws IOException {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      assertThrows(IllegalArgumentException.class, () -> store.appendEmpty(15));
      store.appendEmpty(0);
      assertThrows(IllegalArgumentException.class, () -> store.appendEmpty(0));
    }
  }

  @Test
  void appendEmptyThenAppendThenReopenSurvives(@TempDir Path dir) throws IOException {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      store.appendEmpty(0);
      store.append(15, hash(1));
      store.appendEmpty(30);
    }
    try (TxRangeRootStoreFile reopened = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      assertEquals(45L, reopened.settledEnd());
      assertEquals(1, reopened.peaks().size());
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
  void rootWithTailAllowsAGapForAnAlreadyDecidedEmptyWindow(@TempDir Path dir) throws IOException {
    // Frozen interface, REVIEW round-5 (Medium #2): a tail may skip a BLOCK_RANGE_LENGTH-aligned
    // window the caller has already decided is empty -- not an error, unlike a v1-era stricter
    // "no gap at all" reading. Settled: range 0. Tail: ranges 30 and 60 (15 is the gap, empty).
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      store.append(0, hash(1));
      List<TxRangeRootStore.RangeRoot> tail =
          List.of(
              new TxRangeRootStore.RangeRoot(30, hash(2)),
              new TxRangeRootStore.RangeRoot(60, hash(3)));
      byte[] root = store.rootWithTail(tail); // must not throw
      List<TxRangeRootStore.RangeRoot> expected =
          List.of(new TxRangeRootStore.RangeRoot(0, hash(1)));
      List<TxRangeRootStore.RangeRoot> all = new ArrayList<>(expected);
      all.addAll(tail);
      assertArrayEquals(expectedRoot(all), root);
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

  @Test
  void aMissingDataFileWithAnExistingCheckpointIsRefused(@TempDir Path dir) throws IOException {
    // Round-2 findings, Low (b): the OTHER direction of the checkpoint/data mismatch -- a present
    // checkpoint with no data file must never be silently treated as "fresh" (that would overwrite
    // the checkpoint's committed state with an empty one, a silent history loss).
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      store.append(0, hash(1));
    }
    Files.delete(dir.resolve("ctx-ranges.bin"));
    IOException e =
        assertThrows(IOException.class, () -> TxRangeRootStoreFile.open(dir, NETWORK_MAGIC));
    assertTrue(e.getMessage().contains("ctx-ranges.bin"), e.getMessage());
  }

  @Test
  void aTrailingSpanLargerThanOneRecordIsRefusedNotGuessed(@TempDir Path dir) throws IOException {
    // The frozen interface's bound: AT MOST ONE record (complete or torn) may lie beyond the
    // committed prefix (the single-writer invariant: only one append is ever in flight). More than
    // MAX_RECORD_SIZE bytes beyond it can never be "just one interrupted append" and is refused
    // rather than guessed at.
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      store.append(0, hash(1));
    }
    Path dataFile = dir.resolve("ctx-ranges.bin");
    try (FileChannel ch = FileChannel.open(dataFile, StandardOpenOption.WRITE)) {
      // Append two full 32-byte-root records' worth of garbage beyond the committed prefix (2 x 41
      // = 82 bytes > MAX_RECORD_SIZE's 73).
      byte[] garbage = new byte[2 * (8 + 1 + TxRangeRootStore.HASH_SIZE)];
      java.util.Arrays.fill(garbage, (byte) 0xAB);
      ch.write(java.nio.ByteBuffer.wrap(garbage), ch.size());
    }
    IOException e =
        assertThrows(IOException.class, () -> TxRangeRootStoreFile.open(dir, NETWORK_MAGIC));
    assertTrue(e.getMessage().contains("more than one record"), e.getMessage());
  }

  @Test
  void aTornSixtyFourByteRecordBeyondTheCheckpointIsTruncatedOnOpen(@TempDir Path dir)
      throws IOException {
    // The v2 analogue of the existing 32-byte crash-truncate gate: a torn trailing record with a
    // 64-byte (single-leaf) root is exactly one record (73 bytes, within MAX_RECORD_SIZE) and must
    // be tolerated the same way.
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      store.append(0, hash(1));
    }
    byte[] rawLeaf = new byte[TxRangeRootStore.RAW_SINGLE_LEAF_SIZE];
    java.util.Arrays.fill(rawLeaf, (byte) 0x62);
    Path dataFile = dir.resolve("ctx-ranges.bin");
    byte[] tornRecord = new TxRangeRootStore.RangeRoot(15, rawLeaf).encode();
    assertEquals(73, tornRecord.length);
    try (FileChannel ch = FileChannel.open(dataFile, StandardOpenOption.WRITE)) {
      ch.write(java.nio.ByteBuffer.wrap(tornRecord), ch.size());
    }
    try (TxRangeRootStoreFile reopened = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      assertEquals(15L, reopened.settledEnd()); // the torn 64-byte record is invisible
      assertEquals(1, reopened.peaks().size());
      reopened.append(15, rawLeaf); // re-applying it after recovery still works
      assertEquals(30L, reopened.settledEnd());
    }
  }

  // ---- rebuildPeaksAt over a mixed-length prefix (round-2 item 1) --------------------------

  @Test
  void rebuildPeaksAtHandlesAMixOfThirtyTwoAndSixtyFourByteRoots(@TempDir Path dir)
      throws IOException {
    byte[] rawLeaf = new byte[TxRangeRootStore.RAW_SINGLE_LEAF_SIZE];
    java.util.Arrays.fill(rawLeaf, (byte) 0x63);
    List<TxRangeRootStore.RangeRoot> ranges =
        List.of(
            new TxRangeRootStore.RangeRoot(0, hash(1)),
            new TxRangeRootStore.RangeRoot(15, rawLeaf), // the single-leaf, 64-byte case
            new TxRangeRootStore.RangeRoot(30, hash(2)));
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      for (TxRangeRootStore.RangeRoot r : ranges) {
        store.append(r.start(), r.root());
      }
      List<TxRangeRootStore.Peak> rebuilt = store.rebuildPeaksAt(30); // ranges 0 and 15 only
      byte[] root = TxRangeRootStoreFile.bag(rebuilt);
      assertArrayEquals(expectedRoot(ranges.subList(0, 2)), root);
      // The full store's own root (all 3 ranges) must differ from the rebuilt 2-range prefix.
      assertArrayEquals(expectedRoot(ranges), store.rootWithTail(List.of()));
    }
  }

  // ---- rebuild() — the explicit recovery operation (round-2 architect decision item 4) ------

  @Test
  void rebuildRecoversFromAMissingCheckpoint(@TempDir Path dir) throws IOException {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      store.append(0, hash(1));
      store.append(15, hash(2));
    }
    Files.delete(dir.resolve("ctx-ranges.ckpt"));
    assertThrows(IOException.class, () -> TxRangeRootStoreFile.open(dir, NETWORK_MAGIC));

    try (TxRangeRootStoreFile rebuilt = TxRangeRootStoreFile.rebuild(dir, NETWORK_MAGIC)) {
      assertEquals(30L, rebuilt.settledEnd());
      assertEquals(1, rebuilt.peaks().size());
    }
    // And a normal open now succeeds again, against the freshly written checkpoint.
    try (TxRangeRootStoreFile reopened = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      assertEquals(30L, reopened.settledEnd());
    }
  }

  @Test
  void rebuildDiscardsOnlyATrulyTornFinalRecordAndKeepsEverythingBeforeIt(@TempDir Path dir)
      throws IOException {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      store.append(0, hash(1));
      store.append(15, hash(2));
    }
    Path dataFile = dir.resolve("ctx-ranges.bin");
    try (FileChannel ch = FileChannel.open(dataFile, StandardOpenOption.WRITE)) {
      // Garbage well beyond what open() would tolerate (refused by open(), recoverable by rebuild).
      byte[] garbage = new byte[200];
      java.util.Arrays.fill(garbage, (byte) 0xFF);
      ch.write(java.nio.ByteBuffer.wrap(garbage), ch.size());
    }
    assertThrows(IOException.class, () -> TxRangeRootStoreFile.open(dir, NETWORK_MAGIC));

    try (TxRangeRootStoreFile rebuilt = TxRangeRootStoreFile.rebuild(dir, NETWORK_MAGIC)) {
      assertEquals(30L, rebuilt.settledEnd()); // the 2 genuine records survive
      assertEquals(1, rebuilt.peaks().size());
      rebuilt.append(30, hash(3)); // writable again, right after the recovered position
      assertEquals(45L, rebuilt.settledEnd());
    }
  }

  // ---- a failed checkpoint write must not advance in-memory state (supervisor review) -------

  @Test
  void aFailedCheckpointWriteDoesNotAdvanceSettledEndAndARetrySucceeds(@TempDir Path dir)
      throws IOException {
    // Supervisor review: the field comment above recordCount/settledEnd says this state is
    // "advanced only after a successful checkpoint commit" -- but append()/appendEmpty() used to
    // update it BEFORE calling atomicWriteCheckpoint. Simulate a checkpoint-write failure by
    // putting a DIRECTORY at the exact path atomicWriteCheckpoint writes its temp file to
    // (ctx-ranges.ckpt.tmp): FileChannel.open(CREATE, WRITE, TRUNCATE_EXISTING) on an existing
    // directory throws IOException.
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      Path tmpCheckpoint = dir.resolve("ctx-ranges.ckpt.tmp");
      Files.createDirectory(tmpCheckpoint);
      try {
        assertThrows(IOException.class, () -> store.append(0, hash(1)));
      } finally {
        Files.delete(tmpCheckpoint);
      }
      // The checkpoint write failed -- settledEnd()/peaks()/recordCount must read exactly as they
      // did before the call, not as if the append had already landed.
      assertEquals(0L, store.settledEnd());
      assertTrue(store.peaks().isEmpty());

      // Once the fault is removed, a retry of the EXACT same append succeeds (it must not be
      // rejected as "start != settledEnd()", and must not leave a second record past the
      // committed prefix).
      store.append(0, hash(1));
      assertEquals(15L, store.settledEnd());
      assertEquals(1, store.peaks().size());
    }
    // And the store survives a reopen with exactly that one record (no duplicate/torn record left
    // behind by the failed-then-retried append).
    try (TxRangeRootStoreFile reopened = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      assertEquals(15L, reopened.settledEnd());
      assertEquals(1, reopened.peaks().size());
    }
  }

  @Test
  void aFailedCheckpointWriteOnAppendEmptyDoesNotAdvanceSettledEnd(@TempDir Path dir)
      throws IOException {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      Path tmpCheckpoint = dir.resolve("ctx-ranges.ckpt.tmp");
      Files.createDirectory(tmpCheckpoint);
      try {
        assertThrows(IOException.class, () -> store.appendEmpty(0));
      } finally {
        Files.delete(tmpCheckpoint);
      }
      assertEquals(0L, store.settledEnd());
      store.appendEmpty(0); // retry succeeds once the fault is removed
      assertEquals(15L, store.settledEnd());
    }
  }

  // ---- real single-tx range [3300,3315) through the CANONICAL store (supervisor review) -----

  @SuppressWarnings("unchecked")
  private static Map<String, Object> ctxSingleLeafVector() {
    try (var in =
        TxRangeRootStoreFileTest.class.getResourceAsStream(
            "/mithril/vectors/ctx-range-single-leaf-3300-3315.json")) {
      if (in == null) {
        throw new java.io.IOException("missing test vector resource");
      }
      return (Map<String, Object>)
          com.zw3rk.bean.diagnostics.json.DiagnosticsJson.parse(
              new String(in.readAllBytes(), StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> obj(Object o) {
    return (Map<String, Object>) o;
  }

  @Test
  void realMainnetSingleTxRangeThroughTheCanonicalStoreProducesThePublishedMasterLeaf(
      @TempDir Path dir) throws IOException {
    // Supervisor review (plan §8 item 1's real-data gate): drive THIS class -- the canonical
    // TxRangeRootStore -- through the real mainnet single-tx range, both root sizes end to end
    // (appendEmpty for the 220 real empty windows below block 3300, then append for the real
    // 64-byte raw leaf), rather than a synthetic 0x61 fill (the test above) or a re-derivation of
    // the formula that never calls this class at all (S0b's
    // TxRangeRootStoreV2SingleLeafRealDataTest).
    Map<String, Object> vector = ctxSingleLeafVector();
    Map<String, Object> range = obj(vector.get("range"));
    long start = (Long) range.get("start");
    long end = (Long) range.get("end");
    assertEquals(3300L, start);
    assertEquals(3315L, end);
    byte[] subRoot = HexFormat.of().parseHex((String) vector.get("expected_sub_root_hex"));
    assertEquals(TxRangeRootStore.RAW_SINGLE_LEAF_SIZE, subRoot.length);
    byte[] expectedMasterLeaf =
        HexFormat.of().parseHex((String) vector.get("expected_master_leaf_hex"));

    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      // Mainnet blocks 0-3,299 are 220 real consecutive empty windows (the vector's own
      // provenance; independently confirmed by MW4's chunk-0 backfill) -- replayed here via
      // appendEmpty exactly as the real in-node importer would, before the one real non-empty
      // range.
      for (long s = 0; s < start; s += TxRangeRootStore.BLOCK_RANGE_LENGTH) {
        store.appendEmpty(s);
      }
      assertEquals(start, store.settledEnd());

      store.append(start, subRoot);

      assertEquals(end, store.settledEnd());
      List<TxRangeRootStore.Peak> peaks = store.peaks();
      assertEquals(1, peaks.size());
      assertArrayEquals(expectedMasterLeaf, peaks.get(0).root());
      assertArrayEquals(expectedMasterLeaf, store.rootWithTail(List.of()));
    }

    // Survives a close and reopen: the variable-length 73-byte record round-trips through the
    // checkpoint/data-file machinery, not just the open in-memory path above.
    try (TxRangeRootStoreFile reopened = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      assertEquals(end, reopened.settledEnd());
      List<TxRangeRootStore.Peak> peaks = reopened.peaks();
      assertEquals(1, peaks.size());
      assertArrayEquals(expectedMasterLeaf, peaks.get(0).root());
    }
  }
}
