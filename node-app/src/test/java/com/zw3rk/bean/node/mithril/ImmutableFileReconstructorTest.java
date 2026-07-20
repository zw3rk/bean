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

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

/**
 * Known-answer + edge tests for {@link ImmutableFileReconstructor}. The real-trio byte-exact gate
 * ({@link MithrilImmutableTrioByteExactTest}) proves the Conway/Praos path against a cardano-node's
 * own files; here we pin, by <b>hand-laid-out</b> expected bytes, the two things that trio cannot
 * cover: (1) the <b>Byron/EBB</b> relative-slot-0 layout and {@code blockOrEBB = epoch} encoding,
 * and (2) the <b>sealed</b> primary's {@code backfillChunk} padding to the chunk size (the vendored
 * trio is the open tip chunk, unsealed).
 *
 * <p><b>S2 residual (marked):</b> the EBB fixtures here use synthetic Shelley-shaped block bytes, so
 * they exercise the index <em>framing</em> (relative-slot-0, epoch-valued {@code blockOrEBB}, primary
 * backfill), <b>not</b> real Byron block header nesting. Full byte-exact confidence on a real Byron
 * chunk still needs a vendored real Byron+EBB trio — a mainnet or preprod {@code 00000.chunk/
 * .primary/.secondary} (mainnet chunk 0 = Byron epoch 0, whose relative slot 0 is a real EBB). Drop
 * that trio into {@code src/test/resources/mithril/immutable/} and add it to the byte-exact gate.
 */
final class ImmutableFileReconstructorTest {

  // A tiny chunk geometry to keep the known-answer hand-computable: 10 regular slots + an EBB slot,
  // so maxRelativeIndex = 10 and a sealed primary has 12 offsets.
  private static final ImmutableChunkInfo TINY = new ImmutableChunkInfo(10, true);
  private static final int ENTRY = ImmutableFileReconstructor.SECONDARY_ENTRY_SIZE; // 56

  // A synthetic EBB body: [0, [h(3)]] — array(2){eraIdx=0, array(1){bytes(3)}}. Header item = the
  // 3-byte string with its 1-byte tag ⇒ headerOffset 3, headerSize 4.
  private static final byte[] EBB_BODY = hex("82 00 81 43 aa bb cc");
  // A synthetic regular body: [6, [h(3), bytes(0)]] ⇒ same headerOffset 3, headerSize 4.
  private static final byte[] REG_BODY = hex("82 06 82 43 01 02 03 40");
  private static final byte[] EBB_HASH = fill(0x11);
  private static final byte[] REG_HASH = fill(0x22);

  private static List<ImmutableBlock> ebbThenRegular() {
    // EBB: relative slot 0, blockOrEBB = epoch (0); it shares the chunk's first slot (0).
    ImmutableBlock ebb = new ImmutableBlock(0, true, 0, EBB_HASH, EBB_BODY);
    // Regular: slot 2 ⇒ relative slot (2 mod 10) + 1 = 3, blockOrEBB = slot (2).
    ImmutableBlock reg = new ImmutableBlock(2, false, 0, REG_HASH, REG_BODY);
    return List.of(ebb, reg);
  }

  @Test
  void chunkIsConcatenationOfBodiesInOrder() {
    byte[] chunk = ImmutableFileReconstructor.chunkBytes(ebbThenRegular());
    byte[] expected = concat(EBB_BODY, REG_BODY);
    assertArrayEquals(expected, chunk);
  }

  @Test
  void secondaryEbbEntryLayout_knownAnswer() {
    byte[] secondary = ImmutableFileReconstructor.secondaryBytes(ebbThenRegular());

    ByteBuffer buf = ByteBuffer.allocate(2 * ENTRY).order(ByteOrder.BIG_ENDIAN);
    // Entry 0 — the EBB.
    buf.putLong(0); // blockOffset
    buf.putShort((short) 3); // headerOffset
    buf.putShort((short) 4); // headerSize
    buf.putInt(crc(EBB_BODY)); // checksum
    buf.put(EBB_HASH); // headerHash
    buf.putLong(0); // blockOrEBB = EPOCH (0), not a slot
    // Entry 1 — the regular block, blockOffset = len(EBB_BODY) = 7.
    buf.putLong(EBB_BODY.length);
    buf.putShort((short) 3);
    buf.putShort((short) 4);
    buf.putInt(crc(REG_BODY));
    buf.put(REG_HASH);
    buf.putLong(2); // blockOrEBB = SLOT (2)

    assertArrayEquals(buf.array(), secondary);
  }

  @Test
  void sealedPrimaryBackfillsToChunkSize_knownAnswer() {
    byte[] primary = ImmutableFileReconstructor.primaryBytes(ebbThenRegular(), TINY, true);

    // offsets: [0] then EBB(relSlot0)→56, then regular(relSlot3): backfill 56,56 then 112, then
    // backfillChunk pads to maxRelativeIndex(10): 7 more copies of 112 ⇒ 12 offsets total.
    long[] offsets = {0, 56, 56, 56, 112, 112, 112, 112, 112, 112, 112, 112};
    assertArrayEquals(primaryOf(offsets), primary);
    assertEquals(1 + 12 * 4, primary.length); // version byte + 12 u32 offsets
  }

  @Test
  void openPrimaryStopsAtLastFilledSlot() {
    byte[] primary = ImmutableFileReconstructor.primaryBytes(ebbThenRegular(), TINY, false);
    // Unsealed: no backfillChunk padding — offsets stop one past the last filled slot (3).
    long[] offsets = {0, 56, 56, 56, 112};
    assertArrayEquals(primaryOf(offsets), primary);
  }

  @Test
  void emptyChunkIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> ImmutableFileReconstructor.reconstruct(List.of(), TINY, true));
  }

  @Test
  void duplicateRelativeSlotIsRejected() {
    // Two regular blocks at the same relative slot (slots 2 and 12 both ⇒ (mod 10)+1 = 3).
    ImmutableBlock a = new ImmutableBlock(2, false, 0, REG_HASH, REG_BODY);
    ImmutableBlock b = new ImmutableBlock(12, false, 0, REG_HASH, REG_BODY);
    assertThrows(
        IllegalArgumentException.class,
        () -> ImmutableFileReconstructor.primaryBytes(List.of(a, b), TINY, true));
  }

  @Test
  void noEbbGeometryHasNoRelativeSlotZeroReservation() {
    // A no-EBB chunk maps a regular block's relative slot straight to (slot mod numRegularBlocks),
    // with no +1 EBB reservation — the alternative ChunkSize arm (canContainEbb = false).
    ImmutableChunkInfo noEbb = new ImmutableChunkInfo(3, false); // maxRelativeIndex = 2
    assertEquals(2, noEbb.relativeSlotOfRegularBlock(5)); // 5 mod 3 = 2, no +1
    assertEquals(2, noEbb.maxRelativeIndex());
  }

  // ---- helpers ----------------------------------------------------------------------------------

  private static byte[] primaryOf(long[] offsets) {
    ByteBuffer buf = ByteBuffer.allocate(1 + offsets.length * 4).order(ByteOrder.BIG_ENDIAN);
    buf.put(ImmutableFileReconstructor.PRIMARY_VERSION);
    for (long o : offsets) {
      buf.putInt((int) o);
    }
    return buf.array();
  }

  private static int crc(byte[] data) {
    CRC32 c = new CRC32();
    c.update(data);
    return (int) c.getValue();
  }

  private static byte[] fill(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = new byte[a.length + b.length];
    System.arraycopy(a, 0, out, 0, a.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  private static byte[] hex(String spaced) {
    String s = spaced.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }
}
