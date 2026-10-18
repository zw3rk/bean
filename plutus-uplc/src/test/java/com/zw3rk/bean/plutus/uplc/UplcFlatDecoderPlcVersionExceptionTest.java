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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * NDC-2: script well-formedness (phase 1, upstream {@code deserialiseScript}) must tell a program
 * that decodes whole but declares an unavailable Plutus Core version (a PHASE-2 failure upstream,
 * {@code Eval.hs:113-122}, Note {@code :311-316}) from one that does not decode at all. {@link
 * UplcFlatDecoder.PlcVersionUnavailableException} marks exactly the first case; every other failure
 * stays a plain {@link IllegalArgumentException}.
 */
final class UplcFlatDecoderPlcVersionExceptionTest {

  private static final int PV10 = 10;

  private static byte[] script(int major, int minor, int patch) {
    return UplcFlatEncoder.encode(
        new UplcAst.Program(
            new UplcAst.Version(major, minor, patch),
            new UplcAst.Term.Constant(new UplcAst.Const.UnitValue())));
  }

  // ---- + : the unavailable-version case is the subtype --------------------------------------

  @Test
  void aWholeProgramWithAnUnavailableVersionThrowsTheSubtype() {
    byte[] bytes = script(2, 0, 0);
    UplcFlatDecoder.PlcVersionUnavailableException e =
        assertThrows(
            UplcFlatDecoder.PlcVersionUnavailableException.class,
            () -> UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V3, PV10));
    assertTrue(e.getMessage().contains("Plutus Core language version 2.0.0"));
  }

  @Test
  void theSubtypeIsAnIllegalArgumentExceptionSoEveryExistingCallerIsUnchanged() {
    byte[] bytes = script(1, 2, 0); // 1.2.0 is plutus 1.71's, never LEGACY_1_68's
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V3, PV10));
    assertTrue(e instanceof UplcFlatDecoder.PlcVersionUnavailableException);
  }

  // ---- - : every other failure is not the subtype ---------------------------------------------

  @Test
  void aTruncatedProgramWithAnUnavailableVersionIsNotTheSubtype() {
    // The version header (three naturals) and nothing else: the term cannot decode. Upstream's
    // deserialiseScript fails this in phase 1 whatever the version says.
    byte[] header = Arrays.copyOf(script(2, 0, 0), 3);
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> UplcFlatDecoder.decode(header, PlutusLanguage.PLUTUS_V3, PV10));
    assertFalse(e instanceof UplcFlatDecoder.PlcVersionUnavailableException);
    // Phase 2's contract is unchanged: the version message is what an existing caller reads.
    assertTrue(e.getMessage().contains("Plutus Core language version 2.0.0"));
    assertEquals(1, e.getSuppressed().length, "the term failure rides along as suppressed");
  }

  @Test
  void aProgramWithTrailingBytesAndAnUnavailableVersionIsNotTheSubtype() {
    byte[] whole = script(2, 0, 0);
    byte[] withRemainder = Arrays.copyOf(whole, whole.length + 2);
    withRemainder[whole.length] = (byte) 0xFF;
    withRemainder[whole.length + 1] = (byte) 0xFF;
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> UplcFlatDecoder.decode(withRemainder, PlutusLanguage.PLUTUS_V3, PV10));
    assertFalse(e instanceof UplcFlatDecoder.PlcVersionUnavailableException);
  }

  @Test
  void aTruncatedProgramWithAnAvailableVersionIsNotTheSubtype() {
    byte[] header = Arrays.copyOf(script(1, 0, 0), 3);
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> UplcFlatDecoder.decode(header, PlutusLanguage.PLUTUS_V3, PV10));
    assertFalse(e instanceof UplcFlatDecoder.PlcVersionUnavailableException);
  }

  @Test
  void anAvailableVersionStillDecodes() {
    assertDoesNotThrow(
        () -> UplcFlatDecoder.decode(script(1, 0, 0), PlutusLanguage.PLUTUS_V3, PV10));
  }

  @Test
  void theUngatedToolingPathNeverReportsTheVersion() {
    assertDoesNotThrow(() -> UplcFlatDecoder.decode(script(2, 0, 0)));
  }

  // ---- NDC-2 review: bean-only decode bounds must not decide a phase-1 refusal
  // --------------------
  //
  // Upstream decodes the version as three unbounded Naturals (PlutusCore/FlatInstances.hs:176-178)
  // and a de Bruijn index as a Word64 (DeBruijn/Internal.hs:102), and judges both only in
  // mkTermToEvaluate (Eval.hs:118-125): PHASE 2. A script using either is therefore well-formed.

  /** Minimal MSB-first flat bit writer (matches FlatReader.readBit). */
  private static final class W {
    final List<Byte> out = new ArrayList<>();
    int cur;
    int n;

    void bit(int b) {
      cur = (cur << 1) | (b & 1);
      if (++n == 8) {
        out.add((byte) cur);
        cur = 0;
        n = 0;
      }
    }

    void bits(int v, int k) {
      for (int i = k - 1; i >= 0; i--) {
        bit((v >> i) & 1);
      }
    }

    /** A flat natural: 7-bit chunks, least significant first, each preceded by a "more" bit. */
    void natural(BigInteger v) {
      do {
        int chunk = v.and(BigInteger.valueOf(0x7f)).intValue();
        v = v.shiftRight(7);
        bit(v.signum() != 0 ? 1 : 0);
        bits(chunk, 7);
      } while (v.signum() != 0);
    }

    void natural(long v) {
      natural(BigInteger.valueOf(v));
    }

    /**
     * A flat natural written in exactly {@code chunks} 7-bit chunks, the high ones zero: the
     * encoding upstream's {@code dUnsigned} accepts without bound and {@code dWord64} accepts only
     * up to ten chunks (the tenth carrying at most bit 63).
     */
    void paddedNatural(BigInteger v, int chunks) {
      for (int i = 0; i < chunks; i++) {
        int chunk = v.and(BigInteger.valueOf(0x7f)).intValue();
        v = v.shiftRight(7);
        bit(i + 1 < chunks ? 1 : 0);
        bits(chunk, 7);
      }
      if (v.signum() != 0) {
        throw new IllegalArgumentException("value does not fit " + chunks + " chunks");
      }
    }

    void filler() {
      while (n != 7) {
        bit(0);
      }
      bit(1);
    }

    byte[] done() {
      if (n > 0) {
        cur <<= (8 - n);
        out.add((byte) cur);
      }
      byte[] a = new byte[out.size()];
      for (int i = 0; i < a.length; i++) {
        a[i] = out.get(i);
      }
      return a;
    }
  }

  private static final BigInteger TWO_32_PLUS_1 = BigInteger.ONE.shiftLeft(32).add(BigInteger.ONE);

  /** {@code (program major.minor.patch (con unit ()))}, the components written unbounded. */
  private static byte[] unitProgram(BigInteger major, BigInteger minor, BigInteger patch) {
    W w = new W();
    w.natural(major);
    w.natural(minor);
    w.natural(patch);
    w.bits(4, 4); // CONST
    w.bit(1);
    w.bits(3, 4); // type list [unit]
    w.bit(0);
    w.filler();
    return w.done();
  }

  /** {@code (program 1.0.0 (var <index>))}. */
  private static byte[] varProgram(BigInteger index) {
    W w = new W();
    w.natural(1);
    w.natural(0);
    w.natural(0);
    w.bits(0, 4); // VAR
    w.natural(index);
    w.filler();
    return w.done();
  }

  /** {@code (program 1.0.0 (var <index>))} with the term list cut off after the variable. */
  private static byte[] varThenTruncated(BigInteger index) {
    W w = new W();
    w.natural(1);
    w.natural(0);
    w.natural(0);
    w.bits(3, 4); // APPLY
    w.bits(0, 4); // VAR
    w.natural(index);
    // the argument term is missing: end of input
    return w.done();
  }

  // + : a version component above Integer.MAX_VALUE is an unavailable version, not an undecodable
  // one

  @Test
  void aVersionComponentAboveIntMaxIsTheUnavailableCaseNotAnUndecodableOne() {
    for (BigInteger huge : List.of(TWO_32_PLUS_1, BigInteger.ONE.shiftLeft(70))) {
      byte[] major = unitProgram(huge, BigInteger.ZERO, BigInteger.ZERO);
      byte[] minor = unitProgram(BigInteger.ONE, huge, BigInteger.ZERO);
      byte[] patch = unitProgram(BigInteger.ONE, BigInteger.ZERO, huge);
      for (byte[] bytes : List.of(major, minor, patch)) {
        for (int pv : new int[] {PV10, 11}) {
          UplcFlatDecoder.PlcVersionUnavailableException e =
              assertThrows(
                  UplcFlatDecoder.PlcVersionUnavailableException.class,
                  () -> UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V3, pv),
                  "huge " + huge + " pv " + pv);
          // NDC-A15: a component wider than 64 bits is named by its width, never printed in full.
          assertTrue(
              e.getMessage().contains(UplcFlatDecoder.renderComponent(huge)), e.getMessage());
        }
      }
    }
  }

  @Test
  void aWrappedVersionNeverBecomesAnAvailableOne() {
    // 2^32 + 1 narrows to 1 under (int): 4294967297.1.0 must stay unavailable, never 1.1.0.
    byte[] bytes = unitProgram(TWO_32_PLUS_1, BigInteger.ONE, BigInteger.ZERO);
    assertThrows(
        UplcFlatDecoder.PlcVersionUnavailableException.class,
        () -> UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V3, 11));
  }

  @Test
  void theConstrCaseGateIsComputedOnTheUnboundedComponents() {
    // 1.4294967297.0 >= 1.1.0 upstream (minor above 1), so a Constr is allowed by the decoder and
    // the program is only version-unavailable; 1.0.4294967297 < 1.1.0, so the Constr is refused
    // by the decoder itself (phase 1).
    W constr = new W();
    constr.natural(BigInteger.ONE);
    constr.natural(TWO_32_PLUS_1);
    constr.natural(BigInteger.ZERO);
    constr.bits(8, 4); // CONSTR
    constr.natural(0); // tag
    constr.bit(0); // no fields
    constr.filler();
    byte[] allowed = constr.done();
    assertThrows(
        UplcFlatDecoder.PlcVersionUnavailableException.class,
        () -> UplcFlatDecoder.decode(allowed, PlutusLanguage.PLUTUS_V3, 11));

    W refused = new W();
    refused.natural(BigInteger.ONE);
    refused.natural(BigInteger.ZERO);
    refused.natural(TWO_32_PLUS_1);
    refused.bits(8, 4);
    refused.natural(0);
    refused.bit(0);
    refused.filler();
    byte[] notAllowed = refused.done();
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> UplcFlatDecoder.decode(notAllowed, PlutusLanguage.PLUTUS_V3, 11));
    assertFalse(e instanceof UplcFlatDecoder.Phase2DecodeFailure, e.toString());
    // The version message is what phase 2 reads; the decoder's own refusal rides along.
    assertEquals(1, e.getSuppressed().length);
    assertTrue(
        e.getSuppressed()[0].getMessage().contains("requires UPLC version >= 1.1.0"),
        e.getSuppressed()[0].getMessage());
  }

  // - : a version component above Integer.MAX_VALUE does not excuse an undecodable program

  @Test
  void aHugeVersionWithATruncatedTermIsStillUndecodable() {
    W w = new W();
    w.natural(TWO_32_PLUS_1);
    w.natural(0);
    w.natural(0);
    byte[] header = w.done();
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> UplcFlatDecoder.decode(header, PlutusLanguage.PLUTUS_V3, PV10));
    assertFalse(e instanceof UplcFlatDecoder.Phase2DecodeFailure, e.toString());
  }

  @Test
  void theUngatedToolingPathStillRefusesAHugeVersion() {
    byte[] bytes = unitProgram(TWO_32_PLUS_1, BigInteger.ZERO, BigInteger.ZERO);
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> UplcFlatDecoder.decode(bytes));
    assertFalse(e instanceof UplcFlatDecoder.Phase2DecodeFailure, e.toString());
  }

  // + : a de Bruijn index in [2^31, 2^64) decodes upstream and is a phase-2 scope failure

  @Test
  void aDeBruijnIndexAboveIntMaxIsAPhaseTwoFreeVariableNotAnUndecodableTerm() {
    BigInteger word64Max = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
    for (BigInteger index : List.of(BigInteger.ONE.shiftLeft(31), TWO_32_PLUS_1, word64Max)) {
      byte[] bytes = varProgram(index);
      UplcFlatDecoder.FreeVariableException e =
          assertThrows(
              UplcFlatDecoder.FreeVariableException.class,
              () -> UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V3, PV10),
              "index " + index);
      assertTrue(e.getMessage().contains(index.toString()), e.getMessage());
      // The phase-2 contract is unchanged: it is still an IllegalArgumentException.
      assertThrows(IllegalArgumentException.class, () -> UplcFlatDecoder.decode(bytes));
    }
  }

  @Test
  void theLargestIndexTheAstCarriesStillDecodes() {
    byte[] bytes = varProgram(BigInteger.valueOf(Integer.MAX_VALUE));
    UplcAst.Program program =
        assertDoesNotThrow(() -> UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V3, PV10));
    assertEquals(
        new UplcAst.Term.Variable(UplcAst.Name.deBruijn(Integer.MAX_VALUE)), program.term());
  }

  // - : an index that does not fit a Word64, or an undecodable remainder, is still phase 1

  @Test
  void anIndexWiderThanWord64IsUndecodable() {
    byte[] bytes = varProgram(BigInteger.ONE.shiftLeft(64));
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V3, PV10));
    assertFalse(e instanceof UplcFlatDecoder.Phase2DecodeFailure, e.toString());
  }

  @Test
  void aHugeIndexFollowedByATruncatedTermIsUndecodable() {
    byte[] bytes = varThenTruncated(TWO_32_PLUS_1);
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V3, PV10));
    assertFalse(e instanceof UplcFlatDecoder.Phase2DecodeFailure, e.toString());
  }

  @Test
  void aHugeIndexWithTrailingBytesIsUndecodable() {
    byte[] whole = varProgram(TWO_32_PLUS_1);
    byte[] withRemainder = Arrays.copyOf(whole, whole.length + 1);
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> UplcFlatDecoder.decode(withRemainder, PlutusLanguage.PLUTUS_V3, PV10));
    assertFalse(e instanceof UplcFlatDecoder.Phase2DecodeFailure, e.toString());
  }

  // ---- NDC-2 review round 2: a Word64 field is read as upstream's dWord64, not "fits 64 bits"
  //
  // plutus 48e9bf08f4 plutus-core/flat/src/PlutusCore/Flat/Decoder/Strict.hs:165-183 (dWord64 =
  // nine wordSteps then lastStep 63) and :228-239 (lastStep: a continuation bit on the tenth chunk
  // is "Unexpected extra byte", a tenth payload with countLeadingZeros < 63, i.e. above 1, fails).
  // A de Bruijn index (Index = Word64) and a Constr tag are both read so.

  /** {@code (program 1.0.0 (var <index>))}, the index written in exactly {@code chunks} chunks. */
  private static byte[] varProgramPadded(BigInteger index, int chunks) {
    W w = new W();
    w.natural(1);
    w.natural(0);
    w.natural(0);
    w.bits(0, 4); // VAR
    w.paddedNatural(index, chunks);
    w.filler();
    return w.done();
  }

  /** {@code (program 1.1.0 (constr <tag>))}, the tag written in exactly {@code chunks} chunks. */
  private static byte[] constrProgramPadded(BigInteger tag, int chunks) {
    W w = new W();
    w.natural(1);
    w.natural(1);
    w.natural(0);
    w.bits(8, 4); // CONSTR
    w.paddedNatural(tag, chunks);
    w.bit(0); // no fields
    w.filler();
    return w.done();
  }

  private static final BigInteger TWO_63 = BigInteger.ONE.shiftLeft(63);

  private static void assertPhaseOne(byte[] bytes, String what) {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V3, PV10),
            what);
    assertFalse(e instanceof UplcFlatDecoder.Phase2DecodeFailure, what + ": " + e);
  }

  // + : what dWord64 decodes, bean decodes

  @Test
  void aTenChunkIndexWhoseTenthPayloadIsOneIsTwoToTheSixtyThreeAndAFreeVariable() {
    byte[] bytes = varProgramPadded(TWO_63, 10);
    UplcFlatDecoder.FreeVariableException e =
        assertThrows(
            UplcFlatDecoder.FreeVariableException.class,
            () -> UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V3, PV10));
    assertTrue(e.getMessage().contains(TWO_63.toString()), e.getMessage());
  }

  @Test
  void aZeroPaddedTenChunkIndexDecodesToItsValue() {
    // lastStep 63 with a zero tenth payload: countLeadingZeros 0 = 64, not < 63, so it decodes.
    for (int chunks = 2; chunks <= 10; chunks++) {
      byte[] bytes = varProgramPadded(BigInteger.ONE, chunks);
      UplcAst.Program program =
          assertDoesNotThrow(
              () -> UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V3, PV10),
              chunks + " chunks");
      assertEquals(new UplcAst.Term.Variable(UplcAst.Name.deBruijn(1)), program.term());
    }
  }

  @Test
  void aTenChunkConstrTagWhoseTenthPayloadIsOneDecodes() {
    byte[] bytes = constrProgramPadded(TWO_63, 10);
    UplcAst.Program program =
        assertDoesNotThrow(() -> UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V3, PV10));
    assertEquals(new UplcAst.Term.Constr(TWO_63, List.of()), program.term());
    byte[] padded = constrProgramPadded(BigInteger.TWO, 10);
    assertEquals(
        new UplcAst.Term.Constr(BigInteger.TWO, List.of()),
        assertDoesNotThrow(() -> UplcFlatDecoder.decode(padded, PlutusLanguage.PLUTUS_V3, PV10))
            .term());
  }

  // - : what dWord64 refuses is undecodable (phase 1), however small the value

  @Test
  void anElevenChunkZeroPaddedIndexIsUndecodable() {
    assertPhaseOne(varProgramPadded(BigInteger.ONE, 11), "11 chunks");
    assertPhaseOne(varProgramPadded(BigInteger.ONE, 12), "12 chunks");
    assertPhaseOne(varProgramPadded(BigInteger.ZERO, 11), "11 zero chunks");
  }

  @Test
  void aTenthChunkPayloadAboveOneIsUndecodable() {
    assertPhaseOne(varProgramPadded(BigInteger.ONE.shiftLeft(64), 10), "payload 2 (2^64)");
    assertPhaseOne(varProgramPadded(TWO_63.multiply(BigInteger.valueOf(3)), 10), "payload 3");
    assertPhaseOne(varProgramPadded(BigInteger.ONE.shiftLeft(69), 10), "payload 64");
  }

  @Test
  void aConstrTagDwordSixtyFourRefusesIsUndecodable() {
    assertPhaseOne(constrProgramPadded(BigInteger.ONE, 11), "constr tag, 11 chunks");
    assertPhaseOne(constrProgramPadded(BigInteger.ONE.shiftLeft(64), 10), "constr tag 2^64");
  }

  @Test
  void aPaddedIndexDoesNotBecomePhaseTwoUnderAnUnavailableVersion() {
    W w = new W();
    w.natural(2);
    w.natural(0);
    w.natural(0);
    w.bits(0, 4);
    w.paddedNatural(BigInteger.ONE, 11);
    w.filler();
    assertPhaseOne(w.done(), "unavailable version + 11-chunk index");
  }

  @Test
  void anUnavailableVersionAndAFreeVariableTogetherStayPhaseTwo() {
    W w = new W();
    w.natural(2);
    w.natural(0);
    w.natural(0);
    w.bits(0, 4);
    w.natural(TWO_32_PLUS_1);
    w.filler();
    byte[] bytes = w.done();
    UplcFlatDecoder.PlcVersionUnavailableException e =
        assertThrows(
            UplcFlatDecoder.PlcVersionUnavailableException.class,
            () -> UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V3, PV10));
    assertTrue(e.getMessage().contains("de Bruijn variable index out of range"), e.getMessage());
  }
}
