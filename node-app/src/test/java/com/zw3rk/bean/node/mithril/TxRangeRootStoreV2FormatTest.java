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
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

/**
 * {@link TxRangeRootStore} v2 format additions (round-2 architect decisions, {@code
 * lode/plan/2026-10-04-mithril-full-signer-implementation.md} §8 items 1, 2, 4): the header version
 * moves to 2 and a stored v1 is refused loudly (item 1); {@link TxRangeRootStore.RangeRoot} now
 * carries a 32- or 64-byte root with an explicit length tag (item 1); {@link
 * TxRangeRootStore#appendEmpty} advances {@link TxRangeRootStore#settledEnd()} without a record
 * (item 2); the fail-closed corruption contract (item 4) is exercised at the {@link
 * TxRangeRootStore.Checkpoint} level already (pre-existing {@code
 * checkpointDecodeRejectsAFlippedByte}/{@code AKA PeakCountThatDoesNotMatchLength} in {@code
 * TxRangeRootStoreFormatTest}); here we pin the v1→v2 header-refusal and the new record format,
 * which that file (created before this freeze) does not cover. This is a format/contract test only
 * — {@link TxRangeRootStore#unavailable()} is still the only implementation in this freeze.
 */
final class TxRangeRootStoreV2FormatTest {

  private static byte[] hash32(int fill) {
    byte[] h = new byte[TxRangeRootStore.HASH_SIZE];
    java.util.Arrays.fill(h, (byte) fill);
    return h;
  }

  private static byte[] rawLeaf64(int fill) {
    byte[] h = new byte[TxRangeRootStore.RAW_SINGLE_LEAF_SIZE];
    java.util.Arrays.fill(h, (byte) fill);
    return h;
  }

  @Test
  void headerVersionIsNowTwo() {
    assertEquals(2, TxRangeRootStore.VERSION);
  }

  @Test
  void headerRoundTripsAtVersionTwo() {
    TxRangeRootStore.Header h =
        new TxRangeRootStore.Header(764824073, TxRangeRootStore.BLOCK_RANGE_LENGTH, 1);
    byte[] encoded = h.encode();
    assertEquals(TxRangeRootStore.HEADER_SIZE, encoded.length);
    assertEquals(h, TxRangeRootStore.Header.decode(encoded));
    // The version int is right after the 8-byte magic.
    int version =
        ByteBuffer.wrap(encoded, TxRangeRootStore.MAGIC.length, 4)
            .order(ByteOrder.BIG_ENDIAN)
            .getInt();
    assertEquals(2, version);
  }

  @Test
  void aStoredV1HeaderIsRefusedLoudlyAndByName() {
    // Hand-build a v1-shaped header (same magic, version=1) the way the ORIGINAL S0 freeze would
    // have encoded one — round-2 architect decision item 1: "a v1 file is refused loudly".
    ByteBuffer buf = ByteBuffer.allocate(TxRangeRootStore.HEADER_SIZE).order(ByteOrder.BIG_ENDIAN);
    buf.put(TxRangeRootStore.MAGIC);
    buf.putInt(1); // the old VERSION
    buf.putInt(764824073);
    buf.putInt(TxRangeRootStore.BLOCK_RANGE_LENGTH);
    buf.putInt(TxRangeRootStore.LEAF_KIND_CARDANO_TRANSACTIONS);
    byte[] v1Header = buf.array();

    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class, () -> TxRangeRootStore.Header.decode(v1Header));
    assertTrue(thrown.getMessage().contains("v1"), thrown.getMessage());
    assertTrue(
        thrown.getMessage().toLowerCase(java.util.Locale.ROOT).contains("refus"),
        thrown.getMessage());
  }

  @Test
  void aTrulyUnknownFutureVersionGetsTheGenericMessageNotTheV1One() {
    ByteBuffer buf = ByteBuffer.allocate(TxRangeRootStore.HEADER_SIZE).order(ByteOrder.BIG_ENDIAN);
    buf.put(TxRangeRootStore.MAGIC);
    buf.putInt(77);
    buf.putInt(1);
    buf.putInt(TxRangeRootStore.BLOCK_RANGE_LENGTH);
    buf.putInt(TxRangeRootStore.LEAF_KIND_CARDANO_TRANSACTIONS);
    byte[] futureHeader = buf.array();

    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class, () -> TxRangeRootStore.Header.decode(futureHeader));
    assertEquals("ctx-ranges.bin: unsupported version 77", thrown.getMessage());
  }

  @Test
  void rangeRootRoundTripsForTheCommonThirtyTwoByteCase() {
    // Must stay compatible with TxRangeRootStoreFormatTest's pre-existing rangeRootRoundTrips: a
    // 32-byte root's encoded size is still exactly RECORD_SIZE, and decode(encode(r)) round-trips —
    // only the BYTES changed shape internally (a length tag now precedes the root).
    TxRangeRootStore.RangeRoot r = new TxRangeRootStore.RangeRoot(14022495, hash32(0x42));
    byte[] encoded = r.encode();
    assertEquals(TxRangeRootStore.RECORD_SIZE, encoded.length);
    assertEquals(TxRangeRootStore.RECORD_SIZE, r.encodedSize());
    TxRangeRootStore.RangeRoot decoded = TxRangeRootStore.RangeRoot.decode(encoded);
    assertEquals(r, decoded);
  }

  @Test
  void rangeRootAcceptsAndRoundTripsTheVTwoSixtyFourByteRawSingleLeafCase() {
    TxRangeRootStore.RangeRoot r = new TxRangeRootStore.RangeRoot(3300, rawLeaf64(0x7a));
    byte[] encoded = r.encode();
    assertEquals(8 + 1 + TxRangeRootStore.RAW_SINGLE_LEAF_SIZE, encoded.length);
    assertEquals(73, encoded.length);
    TxRangeRootStore.RangeRoot decoded = TxRangeRootStore.RangeRoot.decode(encoded);
    assertEquals(3300L, decoded.start());
    assertArrayEquals(rawLeaf64(0x7a), decoded.root());
    assertEquals(r, decoded);
  }

  @Test
  void rangeRootStillRejectsAnyLengthOtherThanThirtyTwoOrSixtyFour() {
    assertThrows(
        IllegalArgumentException.class, () -> new TxRangeRootStore.RangeRoot(0, new byte[16]));
    assertThrows(
        IllegalArgumentException.class, () -> new TxRangeRootStore.RangeRoot(0, new byte[40]));
    assertThrows(
        IllegalArgumentException.class, () -> new TxRangeRootStore.RangeRoot(0, new byte[65]));
  }

  @Test
  void decodeRejectsARootLengthByteThatIsNeitherThirtyTwoNorSixtyFour() {
    // A record whose own length-tag byte lies about the root length (here: declares 48, but the
    // decoder must check this BEFORE trusting it to slice the remaining bytes).
    ByteBuffer buf = ByteBuffer.allocate(9 + 48).order(ByteOrder.BIG_ENDIAN);
    buf.putLong(0);
    buf.put((byte) 48);
    buf.put(new byte[48]);
    byte[] bogus = buf.array();
    assertThrows(IllegalArgumentException.class, () -> TxRangeRootStore.RangeRoot.decode(bogus));
  }

  @Test
  void decodeRejectsATotalLengthThatDisagreesWithItsOwnDeclaredRootLength() {
    // rootLen says 32 but only 10 bytes of root follow — a torn record, not a 64-byte one.
    ByteBuffer buf = ByteBuffer.allocate(9 + 10).order(ByteOrder.BIG_ENDIAN);
    buf.putLong(0);
    buf.put((byte) 32);
    buf.put(new byte[10]);
    byte[] torn = buf.array();
    assertThrows(IllegalArgumentException.class, () -> TxRangeRootStore.RangeRoot.decode(torn));
  }

  @Test
  void unavailableStoreImplementsAppendEmptyAndRefusesIt() throws IOException {
    // Round-2 architect decision item 2: the empty-range primitive must exist and, on the S0/S0b
    // placeholder, fail the same way append() does — "nothing here yet", never silently succeed.
    TxRangeRootStore store = TxRangeRootStore.unavailable();
    assertThrows(IOException.class, () -> store.appendEmpty(0));
  }
}
