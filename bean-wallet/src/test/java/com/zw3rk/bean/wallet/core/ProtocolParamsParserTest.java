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
package com.zw3rk.bean.wallet.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import org.junit.jupiter.api.Test;

/**
 * Regression tests for parsing a {@code GetCurrentPParams} result into {@link ProtocolParams}. The
 * envelope is {@code [pparamsArray]} — same {@code [result]} shape {@link UtxoParserTest} covers
 * for UTxO queries — where {@code pparamsArray} is the deployed-Conway 31-field positional array
 * (field 0 {@code minFeeA}, field 1 {@code minFeeB}, both bare uints; everything after must be
 * skippable regardless of shape — ratios, maps, nested arrays).
 */
final class ProtocolParamsParserTest {

  /** A tag-30 rational {@code [num, den]} — the shape non-scalar pparams fields use. */
  private static void ratio(CborWriter w, long num, long den) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den);
  }

  @Test
  void parsesMinFeeAAndBFromTheEnvelope() {
    byte[] result =
        new CborWriter()
            .writeArrayHeader(1) // QueryIfCurrent envelope [result]
            .writeArrayHeader(2) // minimal 2-field positional array
            .writeUInt(44)
            .writeUInt(155_381)
            .toByteArray();

    ProtocolParams params = ProtocolParamsParser.parse(result);

    assertEquals(44, params.minFeeA());
    assertEquals(155_381, params.minFeeB());
  }

  @Test
  void skipsTrailingFieldsOfAnyShape() {
    // A 6-field array mirroring the deployed-Conway layout's mix of shapes (uint, array, map,
    // tag-30 ratio) after minFeeA/minFeeB — they must parse regardless of what follows.
    byte[] result =
        new CborWriter()
            .writeArrayHeader(1) // QueryIfCurrent envelope [result]
            .writeArrayHeader(6)
            .writeUInt(7) // 0: minFeeA
            .writeUInt(1234) // 1: minFeeB
            .writeArrayHeader(2)
            .writeUInt(10)
            .writeUInt(0) // 2: protocolVersion [major, minor]
            .writeMapHeader(0) // 3: costModels (empty map)
            .writeArrayHeader(0) // 4: an empty nested array
            .writeEncoded(ratioBytes(51, 100)) // 5: a tag-30 ratio (e.g. a voting threshold)
            .toByteArray();

    ProtocolParams params = ProtocolParamsParser.parse(result);

    assertEquals(7, params.minFeeA());
    assertEquals(1234, params.minFeeB());
  }

  @Test
  void tooFewFieldsIsRejected() {
    byte[] result =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(1) // only minFeeA, no minFeeB — malformed
            .writeUInt(44)
            .toByteArray();

    assertThrows(IllegalStateException.class, () -> ProtocolParamsParser.parse(result));
  }

  private static byte[] ratioBytes(long num, long den) {
    CborWriter w = new CborWriter();
    ratio(w, num, den);
    return w.toByteArray();
  }
}
