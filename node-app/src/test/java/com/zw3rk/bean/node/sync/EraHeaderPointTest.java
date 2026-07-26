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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The generic segwit header→point decoder (the from-genesis-sync linchpin) is verified by
 * <b>chain-linkage</b>: over three real consecutive Alonzo blocks, each block's decoded {@code
 * prev_hash} must equal the previous block's decoded {@code headerHash}, and {@code block_number}
 * must increase by one. That can only hold if both the field decode and the {@code Blake2b-256}
 * header hash are correct — an independent oracle needing no hard-coded hashes.
 */
final class EraHeaderPointTest {

  private static byte[] previewAlonzoHead() throws IOException {
    try (InputStream in =
        EraHeaderPointTest.class.getResourceAsStream("/immutable/preview-alonzo-head.cbor")) {
      if (in == null) {
        throw new IllegalStateException("fixture /immutable/preview-alonzo-head.cbor not found");
      }
      return in.readAllBytes();
    }
  }

  /** Extract each block's bare era header — element 0 of the {@code [arm, [header, …]]} item. */
  private static List<EraHeaderPoint> decodePoints(byte[] chunk) {
    List<EraHeaderPoint> pts = new ArrayList<>();
    for (ImmutableChunk.BlockSlice b : ImmutableChunk.blockSlices(MemorySegment.ofArray(chunk))) {
      CborReader r = new CborReader(b.raw());
      r.readArrayHeader(); // [arm, eraBlock]
      int arm = (int) r.readUInt();
      r.readArrayHeader(); // eraBlock = [header, bodies, witnessSets, aux, invalid?]
      byte[] header = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
      pts.add(EraHeaderPoint.fromSegwitHeader(arm, header));
    }
    return pts;
  }

  @Test
  void segwitHeaderPointsChainLinkOverRealAlonzoBlocks() throws IOException {
    List<EraHeaderPoint> pts = decodePoints(previewAlonzoHead());
    assertEquals(3, pts.size(), "the fixture is exactly 3 blocks");
    for (EraHeaderPoint p : pts) {
      assertEquals(5, p.eraArm(), "Preview chunk-0 blocks are Alonzo (cardanoBlock arm 5)");
      assertEquals(32, p.headerHash().length, "Blake2b-256 header hash is 32 bytes");
    }
    for (int i = 1; i < pts.size(); i++) {
      assertArrayEquals(
          pts.get(i - 1).headerHash(),
          pts.get(i).prevHash(),
          "block " + i + " prev_hash must equal block " + (i - 1) + " headerHash (chain linkage)");
      assertEquals(
          pts.get(i - 1).blockNo() + 1, pts.get(i).blockNo(), "block numbers increase by one");
      assertTrue(pts.get(i).slot() > pts.get(i - 1).slot(), "slots strictly increase");
    }
  }

  @Test
  void rejectsByronArm() {
    assertThrows(
        IllegalArgumentException.class,
        () -> EraHeaderPoint.fromSegwitHeader(1, new byte[] {0x00}));
  }
}
