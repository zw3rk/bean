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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * AR2-25 — a {@code con data} constant's CBOR is validated at <b>flat decode</b>, as upstream does.
 *
 * <p>bean stores {@code Data} as raw CBOR and only inspects it when a {@code un*Data} builtin
 * looks, so a crafted constant carrying a &gt;64-byte definite bytestring, an oversized bignum
 * limb, a tag-102 index beyond {@code Word64}, a text string, a float, or trailing garbage decodes
 * and evaluates here while the network rejects the script outright.
 *
 * <p><b>Status: the rule set below is implemented and pinned, but NOT yet enforced on the decode
 * path.</b> The one-call enforcement site and the existing ledger-conway regression that blocks it
 * are quoted in {@code PlutusDataValidator}'s javadoc; the last two tests here pin exactly where
 * the gap still is.
 *
 * <p>Oracle: {@code IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4}. {@code Data}'s
 * {@code Flat} instance is derived {@code via FlatViaSerialise}
 * ({@code plutus-core/plutus-core/src/PlutusCore/FlatInstances.hs:126}) whose decoder is {@code
 * deserialiseOrFail} ({@code Codec/Extras/FlatViaSerialise.hs:35-39}), i.e. the full validating
 * {@code PlutusCore.Data.decodeData} ({@code PlutusCore/Data.hs:208-307}) plus a leftover-input
 * check. The 64-byte leaf cap is {@code decodeBoundedBytes} ({@code Data.hs:261-266}); the
 * {@code Word64} constructor index is {@code CBOR.decodeWord64} inside {@code decodeConstrExtended}
 * ({@code Data.hs:298-307}).
 *
 * <p>Canonicity is deliberately NOT enforced — upstream uses cborg's plain decoders throughout, so
 * a non-minimal length header is accepted (the -42 finding's established direction).
 */
final class Regression_ar2_25_con_data_constant_validation {

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h.replace(" ", "").replace("\n", ""));
  }

  private static String repeat(String twoHexChars, int n) {
    return twoHexChars.repeat(n);
  }

  // ── the 64-byte leaf cap ─────────────────────────────────────────────────────────────────────

  @Test
  void aDefiniteByteStringOver64BytesIsRejected() {
    // 0x58 0x41 = bytes(65).
    assertThrows(
        IllegalArgumentException.class,
        () -> PlutusDataValidator.validate(hex("5841" + repeat("aa", 65))),
        "decodeBoundedBytes fails a definite bytestring over 64 bytes");
  }

  @Test
  void exactly64BytesIsAccepted() {
    assertDoesNotThrow(() -> PlutusDataValidator.validate(hex("5840" + repeat("aa", 64))));
  }

  @Test
  void anIndefiniteByteStringWithAnOversizedChunkIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> PlutusDataValidator.validate(hex("5f" + "5841" + repeat("aa", 65) + "ff")),
        "every chunk of an indefinite bytestring is itself size-checked");
  }

  @Test
  void anIndefiniteByteStringOfBoundedChunksIsAccepted() {
    // The upstream ENCODER's own way of carrying a >64-byte leaf: 64-byte chunks (Data.hs:184-198).
    assertDoesNotThrow(
        () ->
            PlutusDataValidator.validate(
                hex("5f" + "5840" + repeat("aa", 64) + "5820" + repeat("bb", 32) + "ff")));
  }

  @Test
  void aBignumWithAnOversizedLimbIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> PlutusDataValidator.validate(hex("c2" + "5841" + repeat("01", 65))),
        "decodeBoundedBigInteger reads its payload with decodeBoundedBytes");
    assertThrows(
        IllegalArgumentException.class,
        () -> PlutusDataValidator.validate(hex("c3" + "5841" + repeat("01", 65))),
        "…for the negative bignum tag too");
  }

  @Test
  void aBoundedBignumIsAccepted() {
    assertDoesNotThrow(
        () -> PlutusDataValidator.validate(hex("c2" + "49" + "010000000000000000")));
  }

  @Test
  void aBignumWhosePayloadIsNotAByteStringIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> PlutusDataValidator.validate(hex("c2" + "01")),
        "Bignum must contain a byte string");
  }

  // ── tag-102 general constructor ──────────────────────────────────────────────────────────────

  @Test
  void aGeneralConstructorIndexBeyondWord64IsRejected() {
    // d866 = tag(102); 82 = array(2); the index is a positive BIGNUM, which decodeWord64 refuses.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            PlutusDataValidator.validate(hex("d866 82 c249010000000000000000 80")),
        "decodeWord64 accepts only an unsigned 64-bit integer as the constructor index");
    // …and a negative index likewise.
    assertThrows(
        IllegalArgumentException.class,
        () -> PlutusDataValidator.validate(hex("d866 82 20 80")),
        "a negative constructor index is not a Word64");
  }

  @Test
  void aGeneralConstructorMustHaveExactlyTwoElements() {
    assertThrows(
        IllegalArgumentException.class,
        () -> PlutusDataValidator.validate(hex("d866 83 00 80 00")),
        "Expected exactly two elements");
  }

  @Test
  void aWellFormedGeneralConstructorIsAccepted() {
    assertDoesNotThrow(() -> PlutusDataValidator.validate(hex("d866 82 00 80")));
    // Word64 max as the index — legal upstream (Regression_unconstrdata_word64_tag's shape).
    assertDoesNotThrow(
        () -> PlutusDataValidator.validate(hex("d866 82 1bffffffffffffffff 80")));
  }

  // ── shapes that are not Data at all ──────────────────────────────────────────────────────────

  @Test
  void nonDataMajorTypesAreRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> PlutusDataValidator.validate(hex("6161")),
        "a CBOR text string is not a Data value");
    assertThrows(
        IllegalArgumentException.class,
        () -> PlutusDataValidator.validate(hex("f5")),
        "a CBOR bool is not a Data value");
    assertThrows(
        IllegalArgumentException.class,
        () -> PlutusDataValidator.validate(hex("fb3ff0000000000000")),
        "a CBOR double is not a Data value");
    assertThrows(
        IllegalArgumentException.class,
        () -> PlutusDataValidator.validate(hex("d8ff80")),
        "an unrecognised tag is not a Data constructor");
  }

  @Test
  void trailingBytesAfterTheDataValueAreRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> PlutusDataValidator.validate(hex("01 02")),
        "deserialiseOrFail reports leftover input as a failure");
  }

  // ── the shapes upstream DOES accept must still pass ──────────────────────────────────────────

  @Test
  void ordinaryDataShapesAreAccepted() {
    for (String ok :
        new String[] {
          "00", // I 0
          "20", // I -1
          "1bffffffffffffffff", // I (2^64-1)
          "40", // B ""
          "43aabbcc", // B #aabbcc
          "80", // List []
          "83010203", // List [I 1, I 2, I 3]
          "9f0102ff", // indefinite List
          "a0", // Map []
          "a201020304", // Map [(1,2),(3,4)]
          "bf0102ff", // indefinite Map
          "d87980", // Constr 0 []
          "d87f83010203", // Constr 6 [1,2,3]
          "d90500 80", // Constr 7 [] (tag 1280)
          "d90578 80", // Constr 127 [] (tag 1400)
          "9b0000000000000003 010203", // non-canonical 8-byte length: accepted upstream (-42)
        }) {
      assertDoesNotThrow(() -> PlutusDataValidator.validate(hex(ok)), "must accept: " + ok);
    }
  }

  // ── the enforcement site (NOT wired — see the class javadoc) ─────────────────────────────────

  private static byte[] flatWithData(byte[] dataCbor) {
    return UplcFlatEncoder.encode(
        new UplcAst.Program(
            new UplcAst.Version(1, 0, 0),
            new UplcAst.Term.Constant(new UplcAst.Const.DataValue(dataCbor))));
  }

  /**
   * Pins the CURRENT, still-diverging behaviour of the flat decoder so the gap is visible rather
   * than merely described: a malformed {@code con data} constant decodes without complaint. This
   * is what {@code PlutusDataValidator.validate} would close at {@code
   * UplcFlatDecoder.decodeConstValue}'s DATA case — the call is left unmade because an existing
   * ledger-conway regression pins the C1 vector's failure to <em>evaluation</em>; see
   * {@code PlutusDataValidator}'s "Why this is not wired in yet".
   */
  @Test
  void theFlatDecoderStillAcceptsAMalformedConDataConstantUntilTheValidatorIsWiredIn() {
    byte[] oversized = hex("5841" + repeat("aa", 65));
    assertThrows(
        IllegalArgumentException.class,
        () -> PlutusDataValidator.validate(oversized),
        "the validator itself refuses it…");
    assertDoesNotThrow(
        () -> UplcFlatDecoder.decode(flatWithData(oversized)),
        "…but the flat decoder does not call the validator yet (AR2-25 remains OPEN)");
  }

  @Test
  void theFlatDecoderRoundTripsAValidConDataConstant() {
    byte[] valid = hex("d87983010203");
    assertDoesNotThrow(() -> PlutusDataValidator.validate(valid));
    UplcAst.Program p = UplcFlatDecoder.decode(flatWithData(valid));
    UplcAst.Const c = ((UplcAst.Term.Constant) p.term()).value();
    assertArrayEquals(valid, ((UplcAst.Const.DataValue) c).cbor());
  }
}
