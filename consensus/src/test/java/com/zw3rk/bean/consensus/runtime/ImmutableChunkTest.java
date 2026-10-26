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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.era.Era;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Iterate a real cardano-node ImmutableDB chunk (M8.1). The fixture is the first 3 blocks of the
 * Preview chain's chunk {@code 00000}, vendored verbatim from a local synced node — real Alonzo
 * blocks (Preview hard-forks Shelley→Alonzo at epoch 0, so its chain begins at Alonzo with TPraos
 * headers). Grounding: re-concatenating the iterated blocks must reproduce the chunk byte-for-byte.
 */
final class ImmutableChunkTest {

  private static byte[] previewAlonzoHead() throws IOException {
    try (InputStream in =
        ImmutableChunkTest.class.getResourceAsStream("/immutable/preview-alonzo-head.cbor")) {
      if (in == null) {
        throw new IllegalStateException("fixture /immutable/preview-alonzo-head.cbor not found");
      }
      return in.readAllBytes();
    }
  }

  @Test
  void iteratesRealPreviewAlonzoBlocks() throws IOException {
    var blocks = ImmutableChunk.blocks(previewAlonzoHead());
    assertEquals(3, blocks.size(), "the vendored slice is exactly 3 whole blocks");
    for (ImmutableChunk.Block b : blocks) {
      assertEquals(5, b.eraTag(), "Preview chunk 0 blocks are Alonzo (cardanoBlock arm 5)");
      assertEquals(Optional.of(Era.ALONZO), b.era());
      assertTrue(b.raw().length > 0);
    }
  }

  @Test
  void concatenatedBlocksReproduceTheChunkExactly() throws IOException {
    byte[] chunk = previewAlonzoHead();
    var blocks = ImmutableChunk.blocks(chunk);
    ByteArrayOutputStream cat = new ByteArrayOutputStream();
    for (ImmutableChunk.Block b : blocks) {
      cat.writeBytes(b.raw());
    }
    // The reader slices on real CBOR boundaries: a verbatim round-trip proves no byte drift.
    assertArrayEquals(chunk, cat.toByteArray());
  }

  @Test
  void rejectsNonBlockItems() {
    // A bare CBOR integer is not a [blockArm, block] pair.
    assertThrows(IllegalArgumentException.class, () -> ImmutableChunk.blocks(new byte[] {0x01}));
  }

  @Test
  void zeroCopySlicesMatchTheCopyingPathByteForByte() throws IOException {
    // blockSlices (the zero-copy throughput path, lever #20) must see exactly the same blocks as
    // blocks(): same era tag, same verbatim bytes — only the storage differs (a chunk slice vs an
    // owned byte[]). This is the invariant that lets applyChunkSlices stand in for applyBlocks.
    byte[] chunk = previewAlonzoHead();
    List<ImmutableChunk.Block> copied = ImmutableChunk.blocks(chunk);
    List<ImmutableChunk.BlockSlice> slices =
        ImmutableChunk.blockSlices(MemorySegment.ofArray(chunk));
    assertEquals(copied.size(), slices.size());
    for (int i = 0; i < copied.size(); i++) {
      assertEquals(copied.get(i).eraTag(), slices.get(i).eraTag());
      assertArrayEquals(copied.get(i).raw(), slices.get(i).raw().toArray(ValueLayout.JAVA_BYTE));
    }
  }

  @Test
  void zeroCopySlicesAlsoRejectNonBlockItems() {
    assertThrows(
        IllegalArgumentException.class,
        () -> ImmutableChunk.blockSlices(MemorySegment.ofArray(new byte[] {0x01})));
  }

  /**
   * S7-R5-C2 — a chunk block arm wider than 8 is refused instead of narrowing onto an era tag: an
   * arm of {@code 2^32 + 7} would otherwise publish {@code eraTag() == 7} (Conway) for a block no
   * era registry recognises under that arm.
   */
  @Test
  void aWideBlockArmIsRefusedInsteadOfAliasingAnEra() throws IOException {
    byte[] first = ImmutableChunk.blocks(previewAlonzoHead()).get(0).raw();
    // [blockArm, block]: the fixture arm is one byte (Alonzo 5); the rest is the verbatim block.
    CborReader r = new CborReader(MemorySegment.ofArray(first));
    assertEquals(2, r.readArrayHeader());
    assertEquals(5, r.readUInt());
    byte[] eraBlock = Arrays.copyOfRange(first, (int) r.position(), first.length);

    // 0x1B + 8-byte 0x0000000100000007 = 2^32 + 7, whose low 32 bits are Conway's 7.
    byte[] aliased = spliceArm(eraBlock, new byte[] {(byte) 0x1B, 0, 0, 0, 1, 0, 0, 0, 7});
    IllegalArgumentException blocksRejected =
        assertThrows(
            IllegalArgumentException.class,
            () -> ImmutableChunk.blocks(aliased),
            "a 2^32+7 arm must not decode as era tag 7");
    assertTrue(
        blocksRejected.getMessage().contains("out of range"),
        "the refusal names the arm bound, was: " + blocksRejected.getMessage());
    IllegalArgumentException slicesRejected =
        assertThrows(
            IllegalArgumentException.class,
            () -> ImmutableChunk.blockSlices(MemorySegment.ofArray(aliased)),
            "the zero-copy path enforces the same bound");
    assertTrue(
        slicesRejected.getMessage().contains("out of range"),
        "the refusal names the arm bound, was: " + slicesRejected.getMessage());

    // The top of the domain still decodes: the door admits arms 0..8.
    byte[] dijkstra = spliceArm(eraBlock, new byte[] {0x08});
    assertEquals(8, ImmutableChunk.blocks(dijkstra).get(0).eraTag());
    assertEquals(8, ImmutableChunk.blockSlices(MemorySegment.ofArray(dijkstra)).get(0).eraTag());
  }

  private static byte[] spliceArm(byte[] eraBlock, byte[] armHeader) {
    byte[] out = new byte[1 + armHeader.length + eraBlock.length];
    out[0] = (byte) 0x82;
    System.arraycopy(armHeader, 0, out, 1, armHeader.length);
    System.arraycopy(eraBlock, 0, out, 1 + armHeader.length, eraBlock.length);
    return out;
  }
}
