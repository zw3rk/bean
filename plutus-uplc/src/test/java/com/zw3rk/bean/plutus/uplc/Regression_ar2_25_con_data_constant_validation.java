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
 * <p><b>Status: enforced.</b> {@code UplcFlatDecoder.decodeConstValue}'s {@code DATA} case calls
 * {@code PlutusDataValidator.validateFlatConstant}; the enforcement-site tests at the bottom pin
 * both that the decoder calls it and that nothing upstream accepts is refused.
 *
 * <p>Oracle: {@code IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4}. {@code Data}'s
 * {@code Flat} instance is derived {@code via FlatViaSerialise}
 * ({@code plutus-core/plutus-core/src/PlutusCore/FlatInstances.hs:126}) whose decoder is {@code
 * deserialiseOrFail} ({@code Codec/Extras/FlatViaSerialise.hs:35-39}), i.e. the full validating
 * {@code PlutusCore.Data.decodeData} ({@code PlutusCore/Data.hs:208-307}). The 64-byte leaf cap is
 * {@code decodeBoundedBytes} ({@code Data.hs:261-266}); the {@code Word64} constructor index is
 * {@code CBOR.decodeWord64} inside {@code decodeConstrExtended} ({@code Data.hs:298-307}).
 * {@code deserialiseOrFail} does <em>not</em> check for leftover input — see
 * {@link #theFlatDecoderStillAcceptsTrailingBytesAfterTheDataValue}.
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

  // ── the enforcement site ─────────────────────────────────────────────────────────────────────

  private static byte[] flatWithData(byte[] dataCbor) {
    return UplcFlatEncoder.encode(
        new UplcAst.Program(
            new UplcAst.Version(1, 0, 0),
            new UplcAst.Term.Constant(new UplcAst.Const.DataValue(dataCbor))));
  }

  /**
   * The validator is wired into {@code UplcFlatDecoder.decodeConstValue}'s DATA case, so a
   * malformed {@code con data} constant is refused where upstream refuses it — at decode, before
   * any builtin looks at it. Both halves are asserted so neither can go vacuous: the validator
   * refuses the payload, and the decoder actually calls it.
   */
  @Test
  void theFlatDecoderRefusesAMalformedConDataConstant() {
    byte[] oversized = hex("5841" + repeat("aa", 65));
    assertThrows(
        IllegalArgumentException.class,
        () -> PlutusDataValidator.validate(oversized),
        "the validator refuses a 65-byte definite bytestring…");
    assertThrows(
        IllegalArgumentException.class,
        () -> UplcFlatDecoder.decode(flatWithData(oversized)),
        "…and the flat decoder calls it");
  }

  /**
   * The C1 / DOS-01 vector — a bytestring header whose 8-byte length has the sign bit set. Its
   * failure moves from evaluation (the {@code decodeCborByteString} length guard) to decode. The
   * ledger-conway regression {@code Regression_C1_phase2_fail_closed_on_adversarial_cbor} pins the
   * same vector end-to-end at the {@code Phase2Validator} surface.
   */
  @Test
  void theFlatDecoderRefusesTheC1AdversarialLengthHeader() {
    byte[] c1 = hex("5b800000007fffffff");
    assertThrows(
        IllegalArgumentException.class, () -> UplcFlatDecoder.decode(flatWithData(c1)));
  }

  /**
   * The {@code decodeCborByteString} length guard that the C1 vector used to reach. Its only
   * coverage was the ledger-conway C1 regression, whose vector is now refused earlier; pin it
   * directly so nothing is lost. A ≥2^63 declared length must be rejected before the allocation,
   * not turned into a ~2&nbsp;GB {@code new byte[]}.
   */
  @Test
  void theCborByteStringLengthGuardStillRejectsAnOversizedDeclaredLength() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> BuiltinCbor.decodeCborByteString(hex("5b800000007fffffff")));
    org.junit.jupiter.api.Assertions.assertTrue(
        e.getMessage().contains("length out of bounds"), "got: " + e.getMessage());
  }

  /**
   * Upstream parity control, and the one place this change could have opened a false-reject.
   * {@code FlatViaSerialise.decode} runs {@code Codec.Serialise.deserialiseOrFail}, whose
   * {@code supplyAllInput} clause is
   *
   * <pre>
   *   supplyAllInput _bs (CBOR.Read.Done _ _ x) = return (Right x)
   * </pre>
   *
   * (serialise-0.2.6.1, {@code Codec/Serialise.hs}) — the undecoded remainder is <em>discarded</em>,
   * not reported. So a {@code con data} payload with bytes after the Data value is ACCEPTED
   * upstream, and enforcing {@code PlutusDataValidator.validate}'s stricter whole-input contract on
   * the decode path would reject a script the network runs. The production entry point is
   * {@code validateFlatConstant}, which validates the prefix only.
   */
  @Test
  void theFlatDecoderStillAcceptsTrailingBytesAfterTheDataValue() {
    byte[] withTrailer = hex("01 02");
    assertDoesNotThrow(() -> PlutusDataValidator.validateFlatConstant(withTrailer));
    UplcAst.Program p =
        assertDoesNotThrow(() -> UplcFlatDecoder.decode(flatWithData(withTrailer)));
    UplcAst.Const c = ((UplcAst.Term.Constant) p.term()).value();
    assertArrayEquals(withTrailer, ((UplcAst.Const.DataValue) c).cbor());
  }

  /** Over-rejection control: every shape upstream accepts must still decode. */
  @Test
  void theFlatDecoderStillAcceptsEveryOrdinaryDataShape() {
    for (String ok :
        new String[] {
          "00", "20", "1bffffffffffffffff", "40", "43aabbcc", "80", "83010203", "9f0102ff", "a0",
          "a201020304", "bf0102ff", "d87980", "d87f83010203", "d90500 80", "d90578 80",
          "9b0000000000000003 010203", "d8668218ff83010203"
        }) {
      byte[] data = hex(ok);
      UplcAst.Program p =
          assertDoesNotThrow(() -> UplcFlatDecoder.decode(flatWithData(data)), "must decode: " + ok);
      UplcAst.Const c = ((UplcAst.Term.Constant) p.term()).value();
      assertArrayEquals(data, ((UplcAst.Const.DataValue) c).cbor(), "round-trip: " + ok);
    }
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
