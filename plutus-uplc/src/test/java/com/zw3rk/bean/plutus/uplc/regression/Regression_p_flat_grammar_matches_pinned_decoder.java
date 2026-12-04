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
package com.zw3rk.bean.plutus.uplc.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.PlutusRules;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatDecoder;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * P-FLAT: bean's flat grammar must be the pinned decoder's (plutus {@code 252301cb}).
 *
 * <ul>
 *   <li><b>Filler.</b> {@code PlutusCore/Flat/Filler.hs} decodes a filler as {@code 0*1}: zero bits
 *       until a one bit. At the end of a program {@code Decoder/Run.hs strictDecoder} then requires
 *       the cursor to sit exactly at the end of the input; before a byte string {@code
 *       Decoder/Prim.hs getChunksInfo} requires it to sit on a byte boundary. bean skipped to the
 *       next byte without reading the bits, so it accepted a filler of ones and refused a legal
 *       filler that runs over a byte boundary.
 *   <li><b>UTF-8.</b> {@code Decoder/Strict.hs dUTF8} fails on invalid UTF-8 ({@code decodeUtf8'});
 *       bean substituted U+FFFD.
 *   <li><b>ledger decode bounds.</b> plutus 1.71.0.0 ({@code
 *       PlutusLedgerApi/Common/Versions.hs:397-401} {@code maxBoundsByPV}) applies the constr-field
 *       and constant-type bounds from protocol 11 ({@code SerialisedScript.hs scriptCBORDecoder});
 *       plutus 1.73.0.0 drops the gate (unconditional {@code maxHeaderSize = 32}, {@code
 *       maxConstrFields = 1024}), so the bounds hold at every protocol version — but only under the
 *       1.73 rules. Older rules keep the pre-vanRossem replay behaviour.
 *   <li><b>Integer literals.</b> Upstream's {@code dUnsigned} has no width bound for {@code
 *       Integer}; bean's former 4096-bit cap is gone (owner decision 2026-09-26), so a 4096-bit RSA
 *       modulus and a 20 000-bit literal both decode, bounded only by the script's own bytes.
 * </ul>
 */
final class Regression_p_flat_grammar_matches_pinned_decoder {

  private static final int VAN_ROSSEM = 11;

  // ---- filler ---------------------------------------------------------------------------------

  /** Version 1.0.0 and an ERROR term: 28 bits, so four filler bits end the last byte. */
  private static W errorProgram() {
    W w = new W();
    w.natural(1);
    w.natural(0);
    w.natural(0);
    w.bits(6, 4); // ERROR
    return w;
  }

  @Test
  void aCanonicalFillerDecodes() {
    W w = errorProgram();
    w.bits(0b0001, 4);
    assertDoesNotThrow(() -> UplcFlatDecoder.decode(w.done()));
  }

  @Test
  void aFillerOfOnesIsRejected() {
    // Upstream reads the first 1 as FillerEnd mid-byte; strictDecoder then fails (o' /= 0).
    W w = errorProgram();
    w.bits(0b1111, 4);
    assertThrows(IllegalArgumentException.class, () -> UplcFlatDecoder.decode(w.done()));
  }

  @Test
  void aFillerThatEndsBeforeTheByteBoundaryIsRejected() {
    W w = errorProgram();
    w.bits(0b0100, 4);
    assertThrows(IllegalArgumentException.class, () -> UplcFlatDecoder.decode(w.done()));
  }

  @Test
  void aProgramEndingMidByteOnZeroBitsHasNoFillerAndIsRejected() {
    // 0000 to the end of input: dFiller never reads its one bit, so the decode runs out of input.
    W w = errorProgram();
    w.bits(0, 4);
    assertThrows(IllegalArgumentException.class, () -> UplcFlatDecoder.decode(w.done()));
  }

  @Test
  void aByteAlignedProgramWithNoFillerIsRejected() {
    // Version 1.0.0, then 24 bits of APPLY-free padding would be wrong; use the 28-bit ERROR
    // program
    // plus a 4-bit DELAY-less pad is not possible, so build an aligned program: DELAY ERROR = 32
    // bits.
    W w = new W();
    w.natural(1);
    w.natural(0);
    w.natural(0);
    w.bits(1, 4); // DELAY
    w.bits(6, 4); // ERROR
    assertThrows(IllegalArgumentException.class, () -> UplcFlatDecoder.decode(w.done()));
  }

  @Test
  void aFillerThatRunsOverAByteBoundaryDecodes() {
    // 0000 then 00000001: zeros until a one that lands on the last bit of the input.
    W w = errorProgram();
    w.bits(0, 4);
    w.bits(0b00000001, 8);
    assertDoesNotThrow(() -> UplcFlatDecoder.decode(w.done()));
  }

  @Test
  void aByteStringPreAlignmentOfOnesIsRejected() {
    // Constant bytestring #aa. After the type list the cursor is mid-byte; the pre-alignment
    // filler must be 0*1 ending on the byte boundary.
    W w = new W();
    w.natural(1);
    w.natural(0);
    w.natural(0);
    w.bits(4, 4); // CONST
    w.bit(1);
    w.bits(1, 4); // type list [bytestring]
    w.bit(0);
    // 34 bits used: 6 bits of pre-alignment follow. Canonical is 000001; write 111111.
    w.bits(0b111111, 6);
    w.bytes(1, 0xaa, 0);
    w.filler();
    assertThrows(IllegalArgumentException.class, () -> UplcFlatDecoder.decode(w.done()));
  }

  // ---- UTF-8 ------------------------------------------------------------------------------------

  private static byte[] stringConstant(int... utf8) {
    W w = new W();
    w.natural(1);
    w.natural(0);
    w.natural(0);
    w.bits(4, 4); // CONST
    w.bit(1);
    w.bits(2, 4); // type list [string]
    w.bit(0);
    w.bits(0b000001, 6); // canonical pre-alignment (34 bits used)
    int[] block = new int[utf8.length + 2];
    block[0] = utf8.length;
    System.arraycopy(utf8, 0, block, 1, utf8.length);
    block[utf8.length + 1] = 0;
    w.bytes(block);
    w.filler();
    return w.done();
  }

  @Test
  void aValidUtf8StringConstantDecodes() {
    UplcAst.Program p = UplcFlatDecoder.decode(stringConstant(0xc3, 0xa9)); // "é"
    UplcAst.Const c = ((UplcAst.Term.Constant) p.term()).value();
    assertEquals("é", ((UplcAst.Const.StringValue) c).value());
  }

  @Test
  void anInvalidUtf8StringConstantIsRejected() {
    assertThrows(
        IllegalArgumentException.class, () -> UplcFlatDecoder.decode(stringConstant(0xff)));
  }

  // ---- ledger decode bounds (gated: vanRossem floor, or every PV under the 1.73 rules) ---------

  private static byte[] constrWithFields(int n) {
    List<UplcAst.Term> fields =
        new ArrayList<>(
            Collections.nCopies(n, new UplcAst.Term.Constant(new UplcAst.Const.UnitValue())));
    return UplcFlatEncoder.encode(
        new UplcAst.Program(
            new UplcAst.Version(1, 1, 0), new UplcAst.Term.Constr(BigInteger.ZERO, fields)));
  }

  @Test
  void aConstrWith1024FieldsDecodesAtVanRossem() {
    assertDoesNotThrow(
        () -> UplcFlatDecoder.decode(constrWithFields(1024), PlutusLanguage.PLUTUS_V3, VAN_ROSSEM));
  }

  @Test
  void aConstrWith1025FieldsIsRejectedAtVanRossem() {
    assertThrows(
        IllegalArgumentException.class,
        () -> UplcFlatDecoder.decode(constrWithFields(1025), PlutusLanguage.PLUTUS_V3, VAN_ROSSEM));
  }

  @Test
  void aConstrWith1025FieldsIsAcceptedBeforeVanRossemUnderOlderRules() {
    // plutus 1.71 maxBoundsByPV: no limit below protocol 11. The 3-arg decode uses the legacy
    // rules, so the pre-vanRossem replay behaviour is preserved. (At protocol 5 the version gate
    // still refuses: Constr needs PLC 1.1.0, unavailable below Chang — pinned below.)
    assertDoesNotThrow(
        () -> UplcFlatDecoder.decode(constrWithFields(1025), PlutusLanguage.PLUTUS_V3, 10));
    assertThrows(
        UplcFlatDecoder.PlcVersionUnavailableException.class,
        () -> UplcFlatDecoder.decode(constrWithFields(1025), PlutusLanguage.PLUTUS_V3, 5));
  }

  @Test
  void aConstrWith1025FieldsIsRejectedBeforeVanRossemUnder173Rules() {
    // plutus 1.73.0.0 dropped the maxBoundsByPV gate: the 1024-field limit holds at every
    // protocol version on the ledger (gated) path.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            UplcFlatDecoder.decode(
                constrWithFields(1025), PlutusLanguage.PLUTUS_V3, 10, PlutusRules.DIJKSTRA_1_73));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            UplcFlatDecoder.decode(
                constrWithFields(1025), PlutusLanguage.PLUTUS_V3, 5, PlutusRules.DIJKSTRA_1_73));
  }

  @Test
  void aConstrWith1025FieldsDecodesOnTheUngatedPath() {
    assertDoesNotThrow(() -> UplcFlatDecoder.decode(constrWithFields(1025)));
  }

  /** An empty constant of type {@code list^depth integer}: {@code 2*depth + 1} type tags. */
  private static byte[] nestedEmptyList(int depth) {
    W w = new W();
    w.natural(1);
    w.natural(0);
    w.natural(0);
    w.bits(4, 4); // CONST
    for (int i = 0; i < depth; i++) {
      w.bit(1);
      w.bits(7, 4); // type application
      w.bit(1);
      w.bits(5, 4); // list
    }
    w.bit(1);
    w.bits(0, 4); // integer
    w.bit(0); // end of type list
    w.bit(0); // the empty list
    w.filler();
    return w.done();
  }

  @Test
  void aConstantTypeOf31TagsDecodesAtVanRossem() {
    assertDoesNotThrow(
        () -> UplcFlatDecoder.decode(nestedEmptyList(15), PlutusLanguage.PLUTUS_V3, VAN_ROSSEM));
  }

  @Test
  void aConstantTypeOf33TagsIsRejectedAtVanRossem() {
    assertThrows(
        IllegalArgumentException.class,
        () -> UplcFlatDecoder.decode(nestedEmptyList(16), PlutusLanguage.PLUTUS_V3, VAN_ROSSEM));
  }

  @Test
  void aConstantTypeOf33TagsIsAcceptedBeforeVanRossemUnderOlderRules() {
    // plutus 1.71 maxBoundsByPV: no limit below protocol 11.
    assertDoesNotThrow(
        () -> UplcFlatDecoder.decode(nestedEmptyList(16), PlutusLanguage.PLUTUS_V3, 10));
  }

  @Test
  void aConstantTypeOf33TagsIsRejectedBeforeVanRossemUnder173Rules() {
    // plutus 1.73.0.0 dropped the maxBoundsByPV gate: the 32-tag limit holds at every protocol
    // version on the ledger (gated) path.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            UplcFlatDecoder.decode(
                nestedEmptyList(16), PlutusLanguage.PLUTUS_V3, 10, PlutusRules.DIJKSTRA_1_73));
  }

  @Test
  void aConstantTypeOf33TagsDecodesOnTheUngatedPath() {
    assertDoesNotThrow(() -> UplcFlatDecoder.decode(nestedEmptyList(16)));
  }

  // ---- integer literal --------------------------------------------------------------------------

  @Test
  void anIntegerLiteralWiderThanAnyFormerCapDecodes() {
    // Upstream decodes Integer with dUnsigned, which has no width bound (bitSizeMaybe Integer is
    // Nothing). A 20 000-bit literal is legal; the only bound is the script's own size.
    BigInteger n = BigInteger.ONE.shiftLeft(20_000).subtract(BigInteger.valueOf(12345));
    for (BigInteger v : List.of(n, n.negate())) {
      byte[] flat =
          UplcFlatEncoder.encode(
              new UplcAst.Program(
                  new UplcAst.Version(1, 0, 0),
                  new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(v))));
      UplcAst.Program p = UplcFlatDecoder.decode(flat, PlutusLanguage.PLUTUS_V3, VAN_ROSSEM);
      assertEquals(
          v, ((UplcAst.Const.IntegerValue) ((UplcAst.Term.Constant) p.term()).value()).value());
    }
  }

  @Test
  void a4096BitRsaModulusLiteralDecodes() {
    // The largest 4096-bit value; its zigzag form 2n has 4097 bits, i.e. 586 flat chunks.
    BigInteger modulus = BigInteger.ONE.shiftLeft(4096).subtract(BigInteger.ONE);
    for (BigInteger n : List.of(modulus, modulus.negate())) {
      byte[] flat =
          UplcFlatEncoder.encode(
              new UplcAst.Program(
                  new UplcAst.Version(1, 0, 0),
                  new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(n))));
      UplcAst.Program p = UplcFlatDecoder.decode(flat, PlutusLanguage.PLUTUS_V3, VAN_ROSSEM);
      assertEquals(
          n, ((UplcAst.Const.IntegerValue) ((UplcAst.Term.Constant) p.term()).value()).value());
    }
  }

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

    /** Whole bytes; the cursor must be byte-aligned. */
    void bytes(int... bs) {
      for (int b : bs) {
        bits(b, 8);
      }
    }

    void natural(long v) {
      do {
        long chunk = v & 0x7f;
        v >>>= 7;
        bit(v != 0 ? 1 : 0);
        bits((int) chunk, 7);
      } while (v != 0);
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
}
