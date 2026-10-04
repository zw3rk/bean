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
  void headerDecodeRejectsAWrongBlockRangeLengthOrLeafKind() {
    // REVIEW: these fields are carried "so a future change to the constant cannot silently misread
    // an old store" (class javadoc) — that only holds if decode actually checks them.
    TxRangeRootStore.Header h =
        new TxRangeRootStore.Header(
            764824073,
            TxRangeRootStore.BLOCK_RANGE_LENGTH,
            TxRangeRootStore.LEAF_KIND_CARDANO_TRANSACTIONS);
    byte[] encoded = h.encode();

    // blockRangeLength sits right after magic(8) + version(4) + networkMagic(4) = offset 16.
    byte[] badBlockRangeLength = encoded.clone();
    java.nio.ByteBuffer.wrap(badBlockRangeLength)
        .order(java.nio.ByteOrder.BIG_ENDIAN)
        .putInt(16, TxRangeRootStore.BLOCK_RANGE_LENGTH + 1);
    assertThrows(
        IllegalArgumentException.class, () -> TxRangeRootStore.Header.decode(badBlockRangeLength));

    // leafKind sits right after that, offset 20.
    byte[] badLeafKind = encoded.clone();
    java.nio.ByteBuffer.wrap(badLeafKind)
        .order(java.nio.ByteOrder.BIG_ENDIAN)
        .putInt(20, TxRangeRootStore.LEAF_KIND_CARDANO_TRANSACTIONS + 1);
    assertThrows(IllegalArgumentException.class, () -> TxRangeRootStore.Header.decode(badLeafKind));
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
  void rangeRootAndPeakHaveValueEqualityNotReferenceEquality() {
    // REVIEW (byte[]-copy rule): two instances built from distinct-but-equal-content root arrays
    // must be .equals() — the record default would compare `root` by reference and always say
    // "not equal" here, since hash(0x42) allocates a fresh array each call.
    assertEquals(
        new TxRangeRootStore.RangeRoot(14022495, hash(0x42)),
        new TxRangeRootStore.RangeRoot(14022495, hash(0x42)));
    assertEquals(
        new TxRangeRootStore.RangeRoot(14022495, hash(0x42)).hashCode(),
        new TxRangeRootStore.RangeRoot(14022495, hash(0x42)).hashCode());
    assertEquals(new TxRangeRootStore.Peak(3, hash(1)), new TxRangeRootStore.Peak(3, hash(1)));
    assertEquals(
        new TxRangeRootStore.Peak(3, hash(1)).hashCode(),
        new TxRangeRootStore.Peak(3, hash(1)).hashCode());

    // Checkpoint's own (record-default) equals depends on Peak's: two checkpoints built from
    // separately-constructed-but-equal-content peak lists must compare equal too. settledEnd=105
    // (7*BLOCK_RANGE_LENGTH) — REVIEW round-5: settledEnd must be grid-aligned (see
    // checkpointRejectsAnUnalignedSettledEnd); this test is about Peak/Checkpoint equality, not
    // settledEnd semantics, so the fixture value only needs to satisfy that invariant.
    assertEquals(
        new TxRangeRootStore.Checkpoint(5, 105, List.of(new TxRangeRootStore.Peak(0, hash(9)))),
        new TxRangeRootStore.Checkpoint(5, 105, List.of(new TxRangeRootStore.Peak(0, hash(9)))));
  }

  @Test
  void rangeRootAndPeakDoNotAliasTheCallersArray() {
    // byte[]-copy rule: the compact constructor must clone, so mutating the caller's array after
    // construction must not be visible through the record.
    byte[] mutable = hash(5);
    TxRangeRootStore.RangeRoot r = new TxRangeRootStore.RangeRoot(1, mutable);
    mutable[0] = (byte) 0xFF;
    assertArrayEquals(hash(5), r.root());

    byte[] mutablePeak = hash(6);
    TxRangeRootStore.Peak p = new TxRangeRootStore.Peak(0, mutablePeak);
    mutablePeak[0] = (byte) 0xFF;
    assertArrayEquals(hash(6), p.root());
  }

  @Test
  void checkpointRoundTripsWithPeaks() {
    List<TxRangeRootStore.Peak> peaks =
        List.of(new TxRangeRootStore.Peak(3, hash(1)), new TxRangeRootStore.Peak(1, hash(2)));
    // REVIEW round-5: settledEnd must be a BLOCK_RANGE_LENGTH multiple (see
    // checkpointRejectsAnUnalignedSettledEnd); 14_022_630 = 934_842 * 15.
    TxRangeRootStore.Checkpoint ckpt = new TxRangeRootStore.Checkpoint(927_755, 14_022_630, peaks);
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
  void checkpointRejectsAnUnalignedSettledEnd() {
    // REVIEW round-5 (Medium #2): settledEnd is now the EXCLUSIVE, grid-aligned processing
    // frontier — "the first block number not yet covered by a processed window" — so it must
    // always be a multiple of BLOCK_RANGE_LENGTH. A bare settled-TIP block number (what the draft's
    // §5.1/§5.3 phrasing could be misread as, and what this freeze now explicitly rules out) must
    // be rejected at construction, not accepted and later misread as a window boundary by
    // rootWithTail/append. 14_022_590 is one block short of the 15-aligned 14_022_595.
    assertThrows(
        IllegalArgumentException.class,
        () -> new TxRangeRootStore.Checkpoint(0, 14_022_590, List.of()));
  }

  @Test
  void checkpointRoundTripsWithNoPeaks() {
    TxRangeRootStore.Checkpoint ckpt = new TxRangeRootStore.Checkpoint(0, 0, List.of());
    assertEquals(ckpt, TxRangeRootStore.Checkpoint.decode(ckpt.encode()));
  }

  @Test
  void checkpointDecodeRejectsAFlippedByte() {
    // settledEnd=105 (7*BLOCK_RANGE_LENGTH) — REVIEW round-5: grid-aligned per
    // checkpointRejectsAnUnalignedSettledEnd; this test is about the CRC32, not settledEnd.
    TxRangeRootStore.Checkpoint ckpt =
        new TxRangeRootStore.Checkpoint(5, 105, List.of(new TxRangeRootStore.Peak(0, hash(9))));
    byte[] encoded = ckpt.encode();
    encoded[10] ^= 0x01; // corrupt one body byte; the trailing CRC32 must catch it
    assertThrows(IllegalArgumentException.class, () -> TxRangeRootStore.Checkpoint.decode(encoded));
  }

  @Test
  void checkpointDecodeRejectsAPeakCountThatDoesNotMatchLength() {
    // A CRC32-valid checkpoint whose peakCount field was then corrupted to Integer.MAX_VALUE: the
    // CRC only proves the bytes were not altered after this corruption, not that recordCount is
    // sane, so decode must bounds-check it against the body's actual remaining length BEFORE
    // allocating `new ArrayList<>(peakCount)` — otherwise this throws NegativeArraySizeException /
    // OutOfMemoryError instead of the documented IllegalArgumentException.
    //
    // settledEnd=105 (7*BLOCK_RANGE_LENGTH) satisfies the alignment invariant added by
    // checkpointRejectsAnUnalignedSettledEnd; unrelated to what this test itself checks.
    TxRangeRootStore.Checkpoint ckpt = new TxRangeRootStore.Checkpoint(5, 105, List.of());
    byte[] encoded = ckpt.encode();
    byte[] body = java.util.Arrays.copyOfRange(encoded, 0, encoded.length - 4);
    // peakCount sits right after magic(8) + version(4) + recordCount(8) + settledEnd(8) = offset
    // 28.
    java.nio.ByteBuffer.wrap(body)
        .order(java.nio.ByteOrder.BIG_ENDIAN)
        .putInt(28, Integer.MAX_VALUE);
    java.util.zip.CRC32 crc = new java.util.zip.CRC32();
    crc.update(body);
    byte[] corrupted = java.util.Arrays.copyOf(body, body.length + 4);
    java.nio.ByteBuffer.wrap(corrupted)
        .order(java.nio.ByteOrder.BIG_ENDIAN)
        .putInt(body.length, (int) crc.getValue());
    assertThrows(
        IllegalArgumentException.class, () -> TxRangeRootStore.Checkpoint.decode(corrupted));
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

  @Test
  void rootWithTailRejectsEveryInputBecauseItIsWhollyUnimplemented() {
    // REVIEW round-5 (Medium #2): TxRangeRootStore#rootWithTail's frozen contract requires every
    // tail element to satisfy start >= settledEnd() (EXCLUSIVE frontier — not `>`; see
    // TxRangeRootStore#rootWithTail's Javadoc), 15-aligned and strictly ascending, with no element
    // already covered by an appended range — violations must throw IllegalArgumentException. On the
    // empty S0 placeholder settledEnd() is 0, so a tail starting at block 0 (and continuing at 15)
    // is genuinely well-formed under that contract: start=0 >= settledEnd()=0 holds. The
    // placeholder has nothing settled to validate against anyway, so it throws unconditionally even
    // for this well-formed tail; MW3 inherits the interface's stricter, input-dependent contract,
    // not this placeholder's blanket refusal.
    TxRangeRootStore store = TxRangeRootStore.unavailable();
    List<TxRangeRootStore.RangeRoot> wellFormedTail =
        List.of(
            new TxRangeRootStore.RangeRoot(0, hash(1)),
            new TxRangeRootStore.RangeRoot(TxRangeRootStore.BLOCK_RANGE_LENGTH, hash(2)));
    assertThrows(RuntimeException.class, () -> store.rootWithTail(wellFormedTail));
  }

  @Test
  void rebuildPeaksAtIsEmptyForEveryPrefixEndOnTheEmptyPlaceholder() {
    // REVIEW round-4: TxRangeRootStore#rebuildPeaksAt's frozen contract is "ranges with
    // start < prefixEnd" (strict, matching upstream's contains_or_below_block_number) — on the
    // empty S0 placeholder that holds for every prefixEnd, including one landing exactly on a
    // BLOCK_RANGE_LENGTH boundary.
    TxRangeRootStore store = TxRangeRootStore.unavailable();
    assertTrue(store.rebuildPeaksAt(0).isEmpty());
    assertTrue(store.rebuildPeaksAt(TxRangeRootStore.BLOCK_RANGE_LENGTH).isEmpty());
    assertTrue(store.rebuildPeaksAt(Long.MAX_VALUE).isEmpty());
  }
}
