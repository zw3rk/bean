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
package com.zw3rk.bean.cbor.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * Regression: bean must <b>decode</b> non-canonical (non-minimal) integer encodings, which the
 * Cardano network produces and the stock node accepts.
 *
 * <p>The van Rossem cross-fork soak wedged bean at PreProd slot 125238393: it rejected the block
 * at slot 125238426 (hash {@code 7c88a31a…7617}) as "corrupt — non-canonical integer: 32-bit
 * argument fits in 16 bits", looped forever re-fetching it. The stock cardano-node oracle on the
 * same chain was far past that block, so it accepted it — bean's strict decode was the bug.
 * {@code CborReader} now decodes integer arguments leniently (encoding stays canonical). See {@code
 * lode/research/cbor/non-canonical-integer-leniency.md}.
 */
final class Regression_preprod_noncanonical_integer {

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private static long readUInt(String hex) {
    return new CborReader(MemorySegment.ofArray(hex(hex))).readUInt();
  }

  @Test
  void decodesNonMinimalUnsignedIntegers() {
    // The slot-125238426 pattern: a 16-bit-range value carried in a 4-byte (ai=26) argument.
    assertEquals(1234, readUInt("1a000004d2")); // canonical would be 19 04 d2
    // The other widened forms the network also emits.
    assertEquals(10, readUInt("180a")); //   canonical 0a
    assertEquals(24, readUInt("190018")); // canonical 18 18
    assertEquals(1234, readUInt("1b00000000000004d2")); // 8-byte arg, 16-bit value
    assertEquals(0, readUInt("1a00000000")); // zero in a 4-byte arg
  }
}
