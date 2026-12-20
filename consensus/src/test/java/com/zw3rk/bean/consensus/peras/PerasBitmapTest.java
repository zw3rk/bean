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
package com.zw3rk.bean.consensus.peras;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Wave P0 bitmap codec contracts, against upstream {@code Util/Bitmap.hs}: CBOR {@code
 * [maxIx::uint16, bytes((maxIx/8)+1)]}, LSB-first, ascending iteration — plus Bean's strict
 * canonical decode (non-zero trailing padding bits and wrong byte lengths are refused, where
 * upstream silently ignores the padding).
 */
final class PerasBitmapTest {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void goldenEncodingIsMaxIxThenPackedBytesLsbFirst() {
    PerasBitmap bitmap = PerasBitmap.fromIndices(5, List.of(0, 2, 5));
    // [5, bstr(0x25)]: bits 0, 2, 5 set LSB-first in the single payload byte.
    assertEquals("82054125", HEX.formatHex(bitmap.encode()));
    assertEquals(bitmap, PerasBitmap.decode(HEX.parseHex("82054125")));
  }

  @Test
  void indicesIterateStrictlyAscending() {
    PerasBitmap bitmap = PerasBitmap.fromIndices(9, List.of(9, 0, 4, 4, 2));
    assertEquals(List.of(0, 2, 4, 9), bitmap.toIndices());
    assertEquals(4, bitmap.cardinality());
    assertTrue(bitmap.contains(9));
    assertFalse(bitmap.contains(8));
    assertFalse(bitmap.contains(10), "above maxIx reads as unset");
  }

  @Test
  void roundTripsAcrossByteBoundaries() {
    for (int maxIx : new int[] {0, 1, 7, 8, 15, 16, 255, 65_535}) {
      PerasBitmap sparse = PerasBitmap.fromIndices(maxIx, List.of(0, maxIx));
      assertEquals(sparse, PerasBitmap.decode(sparse.encode()), "maxIx=" + maxIx);
      assertEquals(
          maxIx == 0 ? List.of(0) : List.of(0, maxIx),
          PerasBitmap.decode(sparse.encode()).toIndices());
    }
    PerasBitmap empty = PerasBitmap.fromIndices(0, List.of());
    assertEquals("82004100", HEX.formatHex(empty.encode()));
    assertEquals(List.of(), PerasBitmap.decode(empty.encode()).toIndices());
    assertEquals(empty, PerasBitmap.decode(empty.encode()));
  }

  @Test
  void nonZeroTrailingPaddingBitsAreRejected() {
    // maxIx=5 sets bits 0..5; 0x65 additionally sets bit 6 — canonical decode must refuse it.
    byte[] trailingBits = HEX.parseHex("82054165");
    assertThrows(RuntimeException.class, () -> PerasBitmap.decode(trailingBits));
    // The constructor form: a single byte with a padding bit set above maxIx.
    assertThrows(IllegalArgumentException.class, () -> new PerasBitmap(5, new byte[] {0x65}));
    assertThrows(IllegalArgumentException.class, () -> new PerasBitmap(0, new byte[] {0x02}));
  }

  @Test
  void wrongByteLengthIsRejected() {
    // maxIx=5 needs exactly 1 byte; two payload bytes is a size mismatch.
    assertThrows(RuntimeException.class, () -> PerasBitmap.decode(HEX.parseHex("8205422500")));
    // maxIx=8 needs exactly 2 bytes; one is too short.
    assertThrows(RuntimeException.class, () -> PerasBitmap.decode(HEX.parseHex("82084101")));
    assertThrows(IllegalArgumentException.class, () -> new PerasBitmap(5, new byte[2]));
  }

  @Test
  void maxIxOutsideWord16IsRejected() {
    byte[] tooLarge =
        new CborWriter().writeArrayHeader(2).writeUInt(65_536).writeBytes(new byte[1]).toByteArray();
    assertThrows(RuntimeException.class, () -> PerasBitmap.decode(tooLarge));
    byte[] negative =
        new CborWriter().writeArrayHeader(2).writeInt(-1).writeBytes(new byte[1]).toByteArray();
    assertThrows(RuntimeException.class, () -> PerasBitmap.decode(negative));
    assertThrows(IllegalArgumentException.class, () -> PerasBitmap.fromIndices(65_536, List.of()));
  }

  @Test
  void outOfRangeIndexIsRejectedAtConstruction() {
    assertThrows(IllegalArgumentException.class, () -> PerasBitmap.fromIndices(5, List.of(6)));
    assertThrows(IllegalArgumentException.class, () -> PerasBitmap.fromIndices(5, List.of(-1)));
  }
}
