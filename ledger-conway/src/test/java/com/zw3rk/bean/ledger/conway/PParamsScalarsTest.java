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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Conway's positional pparams scalar projection belongs to the published ledger boundary. */
final class PParamsScalarsTest {

  @Test
  void decodesTheKnownPositionalVectorByteExactly() {
    byte[] vector =
        HexFormat.of()
            .parseHex(
                "981f000102030405060708090a0b820b000d0e0f101112131415161718181819181a181b181c181d181e");

    PParamsScalars fields = PParamsScalars.decode(vector);

    assertEquals(17, fields.scalars().size());
    assertEquals(0L, fields.scalars().get("txFeePerByte"));
    assertEquals(6L, fields.scalars().get("stakePoolDeposit"));
    assertEquals(13L, fields.scalars().get("minPoolCost"));
    assertEquals(27L, fields.scalars().get("govActionDeposit"));
    assertEquals(29L, fields.scalars().get("dRepActivity"));
    assertEquals(11L, fields.protocolMajor());
    assertEquals(0L, fields.protocolMinor());
  }

  @Test
  void skipsNonScalarKnownPositionsAndUnknownTrailingFields() {
    CborWriter writer = new CborWriter().writeArrayHeader(33);
    for (int i = 0; i < 33; i++) {
      if (i == 12) {
        writer.writeArrayHeader(2).writeUInt(12).writeUInt(1);
      } else if (i == 7 || i == 30 || i == 32) {
        writer.writeMapHeader(1).writeText("ignored").writeArrayHeader(1).writeUInt(i);
      } else {
        writer.writeUInt(i);
      }
    }

    PParamsScalars fields = PParamsScalars.decode(writer.toByteArray());

    assertEquals(17, fields.scalars().size());
    assertEquals(12L, fields.protocolMajor());
    assertEquals(1L, fields.protocolMinor());
  }

  @Test
  void truncatedAndMalformedInputsFailLikeTheCoreCborDecoder() {
    byte[] valid =
        HexFormat.of()
            .parseHex(
                "981f000102030405060708090a0b820b000d0e0f101112131415161718181819181a181b181c181d181e");
    assertThrows(
        CborException.class,
        () -> PParamsScalars.decode(java.util.Arrays.copyOf(valid, valid.length - 1)));
    assertThrows(
        CborException.class,
        () -> PParamsScalars.decode(new CborWriter().writeMapHeader(0).toByteArray()));
  }

  @Test
  void scalarMapIsAnImmutableDefensiveCopy() {
    Map<String, Long> source = new LinkedHashMap<>(Map.of("txFeePerByte", 44L));
    PParamsScalars fields = new PParamsScalars(source, 11, 0);
    source.put("govActionDeposit", 1L);

    assertEquals(Map.of("txFeePerByte", 44L), fields.scalars());
    assertThrows(UnsupportedOperationException.class, () -> fields.scalars().put("blocked", 1L));
  }
}
