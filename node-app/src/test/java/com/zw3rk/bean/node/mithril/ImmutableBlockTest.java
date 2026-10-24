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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.storage.ImmutableDb;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

/** {@link ImmutableBlock} — the reconstruction input's per-block field derivations + validation. */
final class ImmutableBlockTest {

  // A Conway-shaped body [7, [header(4B), 0, 0, 0, 0]] ⇒ header at offset 3, size 4.
  private static final byte[] CONWAY_BODY =
      new byte[] {
        (byte) 0x82, 0x07, (byte) 0x85, 0x43, (byte) 0xaa, (byte) 0xbb, (byte) 0xcc, 0, 0, 0, 0
      };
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

  // MTH37-1: the inner era block shared by the envelope variants below (CONWAY_BODY minus the
  // canonical 2-byte [0x82, 0x07] outer prefix).
  private static final byte[] ERA_BLOCK =
      new byte[] {(byte) 0x85, 0x43, (byte) 0xaa, (byte) 0xbb, (byte) 0xcc, 0, 0, 0, 0};

  private static final byte[] NON_MINIMAL_DEFINITE =
      concat(new byte[] {(byte) 0x98, 0x02, 0x18, 0x07}, ERA_BLOCK);
  private static final byte[] INDEFINITE_OUTER =
      concat(new byte[] {(byte) 0x9f, 0x07}, ERA_BLOCK, new byte[] {(byte) 0xff});

  private static byte[] concat(byte[]... parts) {
    int total = 0;
    for (byte[] p : parts) {
      total += p.length;
    }
    byte[] out = new byte[total];
    int pos = 0;
    for (byte[] p : parts) {
      System.arraycopy(p, 0, out, pos, p.length);
      pos += p.length;
    }
    return out;
  }

  private static ImmutableBlock fromStored(byte[] body, boolean isEbb) {
    return ImmutableBlock.fromStored(
        new ImmutableDb.StoredBlock(1, 100L, H32, new byte[0], body), isEbb, 0);
  }

  /** MTH37-1 (+): an already-canonical envelope passes through byte-identical. */
  @Test
  void fromStoredKeepsACanonicalEnvelope() {
    assertArrayEquals(CONWAY_BODY, fromStored(CONWAY_BODY, false).body());
  }

  /**
   * MTH37-1 (−): a non-minimal definite outer envelope ({@code 0x98 0x02 0x18 0x07 ...}) is
   * canonicalized, so its reconstructed {@code .chunk} bytes match the canonical form's.
   */
  @Test
  void fromStoredCanonicalizesNonMinimalDefiniteEnvelope() {
    ImmutableBlock canonical = fromStored(CONWAY_BODY, false);
    ImmutableBlock fixed = fromStored(NON_MINIMAL_DEFINITE, false);
    assertArrayEquals(CONWAY_BODY, fixed.body());
    assertArrayEquals(
        ImmutableFileReconstructor.chunkBytes(List.of(canonical)),
        ImmutableFileReconstructor.chunkBytes(List.of(fixed)));
  }

  /**
   * MTH37-1 (−): an indefinite outer envelope ({@code 0x9f 0x07 ... 0xff}) is canonicalized to the
   * same bytes.
   */
  @Test
  void fromStoredCanonicalizesIndefiniteEnvelope() {
    ImmutableBlock canonical = fromStored(CONWAY_BODY, false);
    ImmutableBlock fixed = fromStored(INDEFINITE_OUTER, false);
    assertArrayEquals(CONWAY_BODY, fixed.body());
    assertArrayEquals(
        ImmutableFileReconstructor.chunkBytes(List.of(canonical)),
        ImmutableFileReconstructor.chunkBytes(List.of(fixed)));
  }

  /**
   * MTH37-1: envelopes outside the Shelley+ HFC range and non-HFC bodies are left untouched — as
   * are EBBs, which never carry an HFC wrapper.
   */
  @Test
  void fromStoredLeavesNonHfcAndEbbBodiesUntouched() {
    byte[] eraOne = concat(new byte[] {(byte) 0x82, 0x01}, ERA_BLOCK); // eraIdx 1 < 2
    byte[] indefiniteOne =
        concat(new byte[] {(byte) 0x9f, 0x01}, ERA_BLOCK, new byte[] {(byte) 0xff});
    byte[] notAnArray = new byte[] {0x43, (byte) 0xaa, (byte) 0xbb, (byte) 0xcc};
    assertArrayEquals(eraOne, fromStored(eraOne, false).body());
    assertArrayEquals(indefiniteOne, fromStored(indefiniteOne, false).body());
    assertArrayEquals(notAnArray, fromStored(notAnArray, false).body());
    assertArrayEquals(NON_MINIMAL_DEFINITE, fromStored(NON_MINIMAL_DEFINITE, true).body());
    assertArrayEquals(INDEFINITE_OUTER, fromStored(INDEFINITE_OUTER, true).body());
  }
}
