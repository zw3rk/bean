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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

/** {@link ImmutableBlock} — the reconstruction input's per-block field derivations + validation. */
final class ImmutableBlockTest {

  // A Conway-shaped body [7, [header(4B), 0, 0, 0, 0]] ⇒ header at offset 3, size 4.
  private static final byte[] CONWAY_BODY =
      new byte[] {(byte) 0x82, 0x07, (byte) 0x85, 0x43, (byte) 0xaa, (byte) 0xbb, (byte) 0xcc, 0, 0, 0, 0};
  private static final byte[] H32 = fill(0x11);

  @Test
  void headerOffsetAndSizeAreDerivedStructurally() {
    ImmutableBlock b = new ImmutableBlock(100, false, 0, H32, CONWAY_BODY);
    assertEquals(3, b.headerOffset()); // 82 07 85 → header item starts at byte 3
    assertEquals(4, b.headerSize()); // 43 aa bb cc
  }

  @Test
  void blockOrEbbValueIsSlotForRegularAndEpochForEbb() {
    assertEquals(100, new ImmutableBlock(100, false, 0, H32, CONWAY_BODY).blockOrEbbValue());
    assertEquals(7, new ImmutableBlock(100, true, 7, H32, CONWAY_BODY).blockOrEbbValue());
  }

  @Test
  void relativeSlotIsZeroForEbbElseTheGeometryFormula() {
    ImmutableChunkInfo info = new ImmutableChunkInfo(10, true);
    assertEquals(0, new ImmutableBlock(0, true, 0, H32, CONWAY_BODY).relativeSlotIndex(info));
    // slot 2 ⇒ (2 mod 10) + 1 = 3
    assertEquals(3, new ImmutableBlock(2, false, 0, H32, CONWAY_BODY).relativeSlotIndex(info));
  }

  @Test
  void chunkNoIsEpochForEbbElseTheContainingChunk() {
    ImmutableChunkInfo info = new ImmutableChunkInfo(10, true);
    assertEquals(4, new ImmutableBlock(0, true, 4, H32, CONWAY_BODY).chunkNo(info));
    assertEquals(1, new ImmutableBlock(12, false, 0, H32, CONWAY_BODY).chunkNo(info));
  }

  @Test
  void crc32IsIeeeOverTheWholeBody() {
    CRC32 c = new CRC32();
    c.update(CONWAY_BODY);
    assertEquals((int) c.getValue(), new ImmutableBlock(1, false, 0, H32, CONWAY_BODY).crc32());
  }

  @Test
  void accessorsReturnDefensiveCopies() {
    ImmutableBlock b = new ImmutableBlock(1, false, 0, H32, CONWAY_BODY);
    b.body()[0] = 0x00;
    b.headerHash()[0] = 0x00;
    // Mutating the returned arrays must not corrupt the record's derived values.
    assertEquals(3, b.headerOffset());
    assertFalse(b.headerHash()[0] == 0x00 && H32[0] == 0x00);
  }

  @Test
  void rejectsWrongHashLengthEmptyBodyAndNulls() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new ImmutableBlock(1, false, 0, new byte[31], CONWAY_BODY));
    assertThrows(
        IllegalArgumentException.class, () -> new ImmutableBlock(1, false, 0, H32, new byte[0]));
    assertThrows(
        IllegalArgumentException.class, () -> new ImmutableBlock(1, false, 0, null, CONWAY_BODY));
    assertThrows(IllegalArgumentException.class, () -> new ImmutableBlock(1, false, 0, H32, null));
  }

  private static byte[] fill(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
