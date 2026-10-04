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

import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link TxRangeRootStore} v1 format-constant round-trips (interface freeze S0): {@link
 * TxRangeRootStore.Header}, {@link TxRangeRootStore.RangeRoot} and {@link
 * TxRangeRootStore.Checkpoint} each encode/decode byte-for-byte, and {@link
 * TxRangeRootStore#unavailable()} is the S0 no-op placeholder. The real {@code ctx-ranges.bin}
 * reader/writer is MW3's job (plan §5 S1); nothing here opens a file.
 */
final class TxRangeRootStoreFormatTest {

  private static byte[] hash(int fill) {
    byte[] h = new byte[TxRangeRootStore.HASH_SIZE];
    java.util.Arrays.fill(h, (byte) fill);
    return h;
  }

  @Test
  void headerRoundTrips() {
    TxRangeRootStore.Header h =
        new TxRangeRootStore.Header(764824073, TxRangeRootStore.BLOCK_RANGE_LENGTH, 1);
    byte[] encoded = h.encode();
    assertEquals(TxRangeRootStore.HEADER_SIZE, encoded.length);
    assertEquals(h, TxRangeRootStore.Header.decode(encoded));
  }

  @Test
  void headerDecodeRejectsBadMagicAndWrongVersion() {
    TxRangeRootStore.Header h = new TxRangeRootStore.Header(1, 15, 1);
    byte[] encoded = h.encode();
    byte[] badMagic = encoded.clone();
    badMagic[0] ^= 0x7F;
    assertThrows(IllegalArgumentException.class, () -> TxRangeRootStore.Header.decode(badMagic));

    byte[] badVersion = encoded.clone();
    badVersion[TxRangeRootStore.MAGIC.length + 3] = 99; // low byte of the version int
    assertThrows(IllegalArgumentException.class, () -> TxRangeRootStore.Header.decode(badVersion));
  }

  @Test
  void rangeRootRoundTrips() {
    TxRangeRootStore.RangeRoot r = new TxRangeRootStore.RangeRoot(14022495, hash(0x42));
    byte[] encoded = r.encode();
    assertEquals(TxRangeRootStore.RECORD_SIZE, encoded.length);
    TxRangeRootStore.RangeRoot decoded = TxRangeRootStore.RangeRoot.decode(encoded);
    assertEquals(r.start(), decoded.start());
    assertArrayEquals(r.root(), decoded.root());
  }

  @Test
  void rangeRootRejectsWrongSizedRootOrNegativeStart() {
    assertThrows(
        IllegalArgumentException.class, () -> new TxRangeRootStore.RangeRoot(0, new byte[16]));
    assertThrows(IllegalArgumentException.class, () -> new TxRangeRootStore.RangeRoot(-1, hash(1)));
  }

  @Test
  void checkpointRoundTripsWithPeaks() {
    List<TxRangeRootStore.Peak> peaks =
        List.of(new TxRangeRootStore.Peak(3, hash(1)), new TxRangeRootStore.Peak(1, hash(2)));
    TxRangeRootStore.Checkpoint ckpt = new TxRangeRootStore.Checkpoint(927_755, 14_022_629, peaks);
    byte[] encoded = ckpt.encode();
    TxRangeRootStore.Checkpoint decoded = TxRangeRootStore.Checkpoint.decode(encoded);
    assertEquals(ckpt.recordCount(), decoded.recordCount());
    assertEquals(ckpt.settledEnd(), decoded.settledEnd());
    assertEquals(ckpt.peaks().size(), decoded.peaks().size());
    for (int i = 0; i < peaks.size(); i++) {
      assertEquals(peaks.get(i).height(), decoded.peaks().get(i).height());
      assertArrayEquals(peaks.get(i).root(), decoded.peaks().get(i).root());
    }
  }

  @Test
  void checkpointRoundTripsWithNoPeaks() {
    TxRangeRootStore.Checkpoint ckpt = new TxRangeRootStore.Checkpoint(0, 0, List.of());
    assertEquals(ckpt, TxRangeRootStore.Checkpoint.decode(ckpt.encode()));
  }

  @Test
  void checkpointDecodeRejectsAFlippedByte() {
    TxRangeRootStore.Checkpoint ckpt =
        new TxRangeRootStore.Checkpoint(5, 100, List.of(new TxRangeRootStore.Peak(0, hash(9))));
    byte[] encoded = ckpt.encode();
    encoded[10] ^= 0x01; // corrupt one body byte; the trailing CRC32 must catch it
    assertThrows(IllegalArgumentException.class, () -> TxRangeRootStore.Checkpoint.decode(encoded));
  }

  @Test
  void unavailableStoreReportsEmptyAndRefusesMutation() throws IOException {
    TxRangeRootStore store = TxRangeRootStore.unavailable();
    assertEquals(0L, store.settledEnd());
    assertTrue(store.peaks().isEmpty());
    assertTrue(store.rebuildPeaksAt(100).isEmpty());
    assertThrows(IOException.class, () -> store.append(0, hash(1)));
    assertThrows(RuntimeException.class, () -> store.rootWithTail(List.of()));
  }
}
