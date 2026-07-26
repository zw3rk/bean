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
import java.util.Arrays;
import java.util.HashMap;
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
  void rejectsAWellFormedArrayThatEndsBeforeTheLastRequiredScalar() {
    CborWriter shortArray = positionalPParams(29, 2);

    CborException failure =
        assertThrows(CborException.class, () -> PParamsScalars.decode(shortArray.toByteArray()));

    assertEquals("expected at least 30 Conway pparams fields, got 29", failure.getMessage());
  }

  @Test
  void protocolVersionMustBeExactlyAMajorMinorPair() {
    for (int arity : new int[] {1, 3}) {
      CborException failure =
          assertThrows(
              CborException.class,
              () -> PParamsScalars.decode(positionalPParams(30, arity).toByteArray()));
      assertEquals(
          "expected protocol-version array of length 2, got " + arity, failure.getMessage());
    }
  }

  @Test
  void scalarMapIsAnImmutableDefensiveCopy() {
    Map<String, Long> source = validScalars();
    source.put("txFeePerByte", 44L);
    PParamsScalars fields = new PParamsScalars(source, 11, 0);
    source.put("govActionDeposit", 1L);

    assertEquals(44L, fields.scalars().get("txFeePerByte"));
    assertEquals(27L, fields.scalars().get("govActionDeposit"));
    assertThrows(UnsupportedOperationException.class, () -> fields.scalars().put("blocked", 1L));
  }

  @Test
  void constructorRequiresTheExactNonnegativeScalarProjectionAndProtocolVersion() {
    Map<String, Long> missing = validScalars();
    missing.remove("txFeePerByte");
    assertThrows(IllegalArgumentException.class, () -> new PParamsScalars(missing, 11, 0));

    Map<String, Long> extra = validScalars();
    extra.put("unknown", 1L);
    assertThrows(IllegalArgumentException.class, () -> new PParamsScalars(extra, 11, 0));

    Map<String, Long> negative = validScalars();
    negative.put("maxTxSize", -1L);
    assertThrows(IllegalArgumentException.class, () -> new PParamsScalars(negative, 11, 0));

    Map<String, Long> nullValue = new HashMap<>(validScalars());
    nullValue.put("maxTxSize", null);
    assertThrows(NullPointerException.class, () -> new PParamsScalars(nullValue, 11, 0));
    assertThrows(NullPointerException.class, () -> new PParamsScalars(null, 11, 0));
    assertThrows(IllegalArgumentException.class, () -> new PParamsScalars(validScalars(), -1, 0));
    assertThrows(IllegalArgumentException.class, () -> new PParamsScalars(validScalars(), 11, -1));
  }

  @Test
  void decoderRejectsUnsignedValuesOutsideSignedLongRange() {
    byte[] overflowingUInt = new byte[] {0x1b, (byte) 0x80, 0, 0, 0, 0, 0, 0, 0};
    for (int field : new int[] {0, 12, 13}) {
      CborWriter writer = new CborWriter().writeArrayHeader(30);
      for (int index = 0; index < 30; index++) {
        if (index == 12) {
          writer.writeArrayHeader(2);
          if (field == 12) {
            writer.writeEncoded(overflowingUInt).writeUInt(0);
          } else {
            writer.writeUInt(11).writeUInt(0);
          }
        } else if (index == field) {
          writer.writeEncoded(overflowingUInt);
        } else {
          writer.writeUInt(index);
        }
      }
      assertThrows(CborException.class, () -> PParamsScalars.decode(writer.toByteArray()));
    }
  }

  @Test
  void decoderRejectsNullInputAndTrailingCborItems() {
    assertThrows(NullPointerException.class, () -> PParamsScalars.decode(null));
    byte[] valid = positionalPParams(30, 2).toByteArray();
    byte[] trailing = Arrays.copyOf(valid, valid.length + 1);
    assertThrows(CborException.class, () -> PParamsScalars.decode(trailing));
  }

  private static CborWriter positionalPParams(int fieldCount, int protocolVersionArity) {
    CborWriter writer = new CborWriter().writeArrayHeader(fieldCount);
    for (int index = 0; index < fieldCount; index++) {
      if (index == 12) {
        writer.writeArrayHeader(protocolVersionArity);
        for (int item = 0; item < protocolVersionArity; item++) {
          writer.writeUInt(item == 0 ? 11 : item - 1L);
        }
      } else {
        writer.writeUInt(index);
      }
    }
    return writer;
  }

  private static Map<String, Long> validScalars() {
    Map<String, Long> scalars = new LinkedHashMap<>();
    scalars.put("txFeePerByte", 0L);
    scalars.put("txFeeFixed", 1L);
    scalars.put("maxBlockBodySize", 2L);
    scalars.put("maxTxSize", 3L);
    scalars.put("maxBlockHeaderSize", 4L);
    scalars.put("stakeAddressDeposit", 5L);
    scalars.put("stakePoolDeposit", 6L);
    scalars.put("minPoolCost", 13L);
    scalars.put("maxValueSize", 19L);
    scalars.put("collateralPercentage", 20L);
    scalars.put("maxCollateralInputs", 21L);
    scalars.put("committeeMinSize", 24L);
    scalars.put("committeeMaxTermLength", 25L);
    scalars.put("govActionLifetime", 26L);
    scalars.put("govActionDeposit", 27L);
    scalars.put("dRepDeposit", 28L);
    scalars.put("dRepActivity", 29L);
    return scalars;
  }
}
