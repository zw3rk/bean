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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.TPraosHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

final class AlonzoHistoricalPhaseOneTest {

  @Test
  void inclusiveStartExclusiveEndAndUnsignedBounds() throws IOException {
    byte[] header = previewHeader();
    long slot = TPraosHeader.decode(header).slot();
    assertDoesNotThrow(
        () -> MultiEraReplay.decodeOne(block(header, slot, Long.MIN_VALUE, true, false)));
    assertDoesNotThrow(
        () -> MultiEraReplay.decodeOne(block(header, slot, slot + 1, true, false)));
    assertOutsideInterval(block(header, slot + 1, slot + 2, true, false));
    assertOutsideInterval(block(header, slot, slot, true, false));
  }

  @Test
  void phaseTwoInvalidFlagDoesNotSkipPhaseOne() throws IOException {
    byte[] header = previewHeader();
    long slot = TPraosHeader.decode(header).slot();
    assertOutsideInterval(block(header, slot, slot, true, true));
    byte[] noInputs = block(header, slot, slot + 1, false, true);
    CborException failure =
        assertThrows(CborException.class, () -> MultiEraReplay.decodeOne(noInputs));
    assertTrue(failure.getMessage().contains("InputSetEmptyUTxO"));
  }

  private static void assertOutsideInterval(byte[] raw) {
    CborException failure =
        assertThrows(
            CborException.class, () -> MultiEraReplay.decodeOneSlice(MemorySegment.ofArray(raw)));
    assertTrue(failure.getMessage().contains("OutsideValidityIntervalUTxO"));
  }

  private static byte[] previewHeader() throws IOException {
    try (InputStream fixture =
        AlonzoHistoricalPhaseOneTest.class.getResourceAsStream("/block/preview-alonzo-block-txs.cbor")) {
      if (fixture == null) {
        throw new IOException("Missing Preview Alonzo transaction block fixture");
      }
      return SegwitBlock.decode(fixture.readAllBytes()).header();
    }
  }

  private static byte[] block(
      byte[] header, long start, long end, boolean hasInput, boolean phaseTwoInvalid) {
    CborWriter body = new CborWriter().writeMapHeader(5).writeUInt(0);
    body.writeArrayHeader(hasInput ? 1 : 0);
    if (hasInput) {
      body.writeArrayHeader(2).writeBytes(new byte[32]).writeUInt(0);
    }
    body.writeUInt(1).writeArrayHeader(0);
    body.writeUInt(2).writeUInt(1);
    body.writeUInt(3).writeUInt(end);
    body.writeUInt(8).writeUInt(start);
    CborWriter envelope =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(Era.ALONZO.blockArm())
            .writeArrayHeader(5)
            .writeEncoded(header)
            .writeArrayHeader(1)
            .writeEncoded(body.toByteArray())
            .writeArrayHeader(1)
            .writeMapHeader(0)
            .writeMapHeader(0)
            .writeArrayHeader(phaseTwoInvalid ? 1 : 0);
    if (phaseTwoInvalid) {
      envelope.writeUInt(0);
    }
    return envelope.toByteArray();
  }
}
