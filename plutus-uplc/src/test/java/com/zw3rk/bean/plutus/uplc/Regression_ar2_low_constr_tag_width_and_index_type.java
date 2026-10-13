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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Two Plutus Lows from the 2026-08-18 second-pass review, both <b>false-reject</b> divergences —
 * bean refusing what the network evaluates.
 *
 * <p><b>Low 1 — Constr tag widths.</b> {@code classifyData} read the CBOR tag at 1- and 2-byte
 * widths only, and {@code decodeCborConstr} up to 4 bytes. Upstream reads it with {@code
 * CBOR.decodeTag64} ({@code IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4}, {@code
 * plutus-core/plutus-core/src/PlutusCore/Data.hs:286-296}):
 *
 * <pre>
 *   decodeConstr =
 *     CBOR.decodeTag64 &gt;&gt;= \case
 *       102 -&gt; decodeConstrExtended
 *       t | 121 &lt;= t &amp;&amp; t &lt; 128 -&gt; Constr (fromIntegral t - 121) &lt;$&gt; decodeListOf decodeData
 *       t | 1280 &lt;= t &amp;&amp; t &lt; 1401 -&gt; Constr ((fromIntegral t - 1280) + 7) &lt;$&gt; decodeListOf decodeData
 *       t -&gt; fail ("Unrecognized tag " ++ show t)
 * </pre>
 *
 * cborg's plain decoder accepts every definite width, so {@code da 00000079 80} is {@code Constr 0
 * []} upstream. This is the same non-canonical-header direction the -42 remediation settled for
 * array lengths.
 *
 * <p><b>Low 2 — the {@code constrData} index type.</b> Upstream keys it on the semantics variant
 * ({@code Builtins.hs:1737-1751}): {@code Integer} before van Rossem (so a NEGATIVE index is legal
 * and yields {@code Constr (-1) args}), {@code Word64} from van Rossem on (so a negative index —
 * and one at or above {@code 2^64} — fails unlifting). bean rejected every negative index at every
 * protocol version and accepted every large one.
 */
final class Regression_ar2_low_constr_tag_width_and_index_type {

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h.replace(" ", ""));
  }

  private static final BigInteger TWO_64 = BigInteger.ONE.shiftLeft(64);
  private static final BigInteger WORD64_MAX = TWO_64.subtract(BigInteger.ONE);

  // ── Low 1: every definite tag width classifies and decodes ───────────────────────────────────

  @Test
  void aFourByteTagHeaderStillClassifiesAsConstr() {
    // da 00000079 = tag(121) written in four bytes. Legal CBOR; upstream reads it as Constr 0.
    assertEquals(
        1,
        BuiltinCbor.classifyData(hex("da 00000079 80")),
        "a 4-byte Constr tag header must classify as Constr, not throw");
  }

  @Test
  void anEightByteTagHeaderStillClassifiesAsConstr() {
    assertEquals(
        1,
        BuiltinCbor.classifyData(hex("db 0000000000000079 80")),
        "an 8-byte Constr tag header must classify as Constr, not throw");
    // A bignum is only the exact header 0xC2/0xC3 (cborg TypeInteger); a wide tag 2 reaches
    // decodeConstr and fails "Unrecognized tag 2" upstream (Data.hs:244-256) — see C22.
    assertThrows(
        CekMachine.CekException.class,
        () -> BuiltinCbor.classifyData(hex("db 0000000000000002 41aa")),
        "an 8-byte bignum tag header is not an Integer upstream");
  }

  @Test
  void aWideTagHeaderStillDecodesAsAConstr() {
    UplcAst.Const.ProtoPair four = BuiltinCbor.decodeCborConstr(hex("da 00000079 83 010203"));
    assertEquals(BigInteger.ZERO, ((UplcAst.Const.IntegerValue) four.fst()).value());
    assertEquals(3, ((UplcAst.Const.ProtoList) four.snd()).elements().size());

    UplcAst.Const.ProtoPair eight =
        BuiltinCbor.decodeCborConstr(hex("db 0000000000000079 83 010203"));
    assertEquals(BigInteger.ZERO, ((UplcAst.Const.IntegerValue) eight.fst()).value());
    assertEquals(3, ((UplcAst.Const.ProtoList) eight.snd()).elements().size());
  }

  @Test
  void anUnrecognisedWideTagIsStillRejected() {
    // The widening must not start accepting tags that are not Data tags at all.
    assertThrows(
        CekMachine.CekException.class,
        () -> BuiltinCbor.classifyData(hex("da 000003e7 80")),
        "tag 999 is not a Data tag at any width");
    assertThrows(
        IllegalArgumentException.class,
        () -> BuiltinCbor.decodeCborConstr(hex("db 8000000000000000 80")),
        "a tag in [2^63, 2^64) is not a Data tag either");
    // …and the canonical widths behave exactly as before.
    assertEquals(1, BuiltinCbor.classifyData(hex("d879 80")));
    assertEquals(2, BuiltinCbor.classifyData(hex("a0")));
    assertEquals(3, BuiltinCbor.classifyData(hex("80")));
  }

  // ── Low 2: the constrData index type is semantics-variant keyed ──────────────────────────────

  private static UplcAst.Const constrData(BigInteger index, CostModelTemplate variant) {
    return Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.CONSTR_DATA,
        List.of(new UplcAst.Const.IntegerValue(index), new UplcAst.Const.ProtoList(List.of())),
        variant);
  }

  @Test
  void aNegativeConstructorIndexIsLegalBeforeVanRossem() {
    for (CostModelTemplate v :
        List.of(
            CostModelTemplate.VARIANT_A,
            CostModelTemplate.VARIANT_B,
            CostModelTemplate.VARIANT_C)) {
      UplcAst.Const d =
          assertDoesNotThrow(
              () -> constrData(BigInteger.valueOf(-1), v),
              () -> v + ": the pre-vanRossem denotation takes an unbounded Integer index");
      // Upstream encodeData writes a non-Word64 index in the general (tag-102) form with
      // CBOR.encodeInteger (Data.hs:151-160): d866 82 20 80 for Constr (-1) [].
      assertEquals(
          "d8668220 80".replace(" ", ""),
          HexFormat.of().formatHex(((UplcAst.Const.DataValue) d).cbor()),
          () -> v + ": Constr (-1) [] serialises as tag 102 with a CBOR negative index");
    }
  }

  @Test
  void aNegativeConstructorIndexFailsFromVanRossem() {
    for (CostModelTemplate v : List.of(CostModelTemplate.VARIANT_D, CostModelTemplate.VARIANT_E)) {
      assertThrows(
          RuntimeException.class,
          () -> constrData(BigInteger.valueOf(-1), v),
          () -> v + ": the Word64 index unlifting refuses a negative index");
    }
  }

  @Test
  void anIndexAtOrAboveTwoToThe64FailsFromVanRossem() {
    for (CostModelTemplate v : List.of(CostModelTemplate.VARIANT_D, CostModelTemplate.VARIANT_E)) {
      assertThrows(
          RuntimeException.class,
          () -> constrData(TWO_64, v),
          () -> v + ": 2^64 does not fit a Word64");
    }
  }

  @Test
  void wordSizedIndicesAreUnaffectedInEveryVariant() {
    for (CostModelTemplate v : CostModelTemplate.values()) {
      assertDoesNotThrow(() -> constrData(BigInteger.ZERO, v), () -> v + ": index 0");
      assertDoesNotThrow(() -> constrData(BigInteger.valueOf(6), v), () -> v + ": index 6");
      assertDoesNotThrow(() -> constrData(BigInteger.valueOf(127), v), () -> v + ": index 127");
      // Word64 max is the boundary Regression_unconstrdata_word64_tag pins; it must stay legal.
      assertDoesNotThrow(() -> constrData(WORD64_MAX, v), () -> v + ": index 2^64-1");
    }
  }
}
