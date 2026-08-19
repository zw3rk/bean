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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.plutus.uplc.Builtins;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * AR2-07 — the BLS12-381 builtins must unlift <b>tagged</b> G1/G2/MlResult constants, and {@code
 * scalarMul}'s 512-byte scalar bound is semantics-variant-keyed.
 *
 * <p><b>Half 1 — tagged constants only.</b> {@code BuiltinBls}'s accessors accepted a plain {@code
 * bytestring} wherever a group element was required. Upstream unlifts through the tagged {@code
 * DefaultUni} type and a mismatch fails the evaluation
 * ({@code IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4},
 * {@code plutus-core/plutus-core/src/PlutusCore/Builtin/KnownType.hs:310-323}):
 *
 * <pre>
 *   case uniExp `geqL` uniAct of
 *     EvaluationSuccess Refl -&gt; pure x
 *     EvaluationFailure -&gt;
 *       throwError . BuiltinUnliftingEvaluationError $ typeMismatchError uniExp uniAct
 * </pre>
 *
 * Upstream additionally refuses to flat-decode a group element at all ({@code
 * PlutusCore/Crypto/BLS12_381/G1.hs:75-79}), so on-chain the only source of one is {@code
 * bls12_381_G*_uncompress}, which validates encoding, curve and subgroup membership. The leniency
 * let a crafted script feed raw bytes past that gate. Its stated motive was bean's own literal
 * parsing — {@code (con (list bls12_381_G2_element) [0x…])} yielded bytestrings — which is fixed in
 * {@code UplcParser} instead, so the upstream conformance corpus is unaffected.
 *
 * <p><b>Half 2 — the scalar bound.</b> Upstream picks the bounded denotation only for the
 * "ensurable" semantics variants ({@code Builtins.hs:1893-1909} + {@code ensurable} at {@code
 * :2725-2730} = variants D/E = PV≥11); before van Rossem {@code scalarMul} is unbounded and blst
 * reduces the scalar modulo the group order. bean had no bound at all, so an out-of-range scalar
 * succeeded where van Rossem fails it — while adding it unconditionally would false-reject
 * everything the deployed chain evaluates.
 */
final class Regression_ar2_07_bls_tagged_constants_and_scalar_bound {

  /** A valid compressed G1 point (from the upstream conformance corpus, {@code mul-one}). */
  private static final byte[] G1_BYTES =
      HexFormat.of()
          .parseHex(
              "abd61864f519748032551e42e0ac417fd828f079454e3e3c9891c5c29ed7f10b"
                  + "decc046854e3931cb7002779bd76d71f");

  /** A valid compressed G2 point (from the upstream conformance corpus, {@code mul-44}). */
  private static final String G2_HEX =
      "8310bc97fc7ad9b1616e51226c6a521b9d7fdf03f7299833e6a208ae0399fec7"
          + "6045a43ceef846e0958d0cdf05cf2b1f00460ee6edd2778b413eb7c272bc5b94"
          + "d12b910f8ac4eb1b55e50a93644714787417bc462349c5e0f6f357b9ac32262a";

  /** Parse a single {@code (con …)} program and hand back its constant. */
  private static UplcAst.Const constOf(String conText) {
    UplcAst.Program p = UplcParser.parse("(program 1.0.0 " + conText + ")");
    return ((UplcAst.Term.Constant) p.term()).value();
  }

  private static UplcAst.Const g1() {
    return constOf("(con bls12_381_G1_element 0x" + HexFormat.of().formatHex(G1_BYTES) + ")");
  }

  private static UplcAst.Const g2() {
    return constOf("(con bls12_381_G2_element 0x" + G2_HEX + ")");
  }

  private static UplcAst.Const eval(UplcAst.BuiltinFunction fn, List<UplcAst.Const> args) {
    return Builtins.evaluateBuiltin(fn, args);
  }

  // ── half 1: a bytestring is not a group element ──────────────────────────────────────────────

  @Test
  void g1BuiltinsRejectABytestringInPlaceOfAG1Element() {
    UplcAst.Const raw = new UplcAst.Const.ByteStringValue(G1_BYTES);
    // Every one of these succeeded before the fix, because the bytes ARE a valid compressed point.
    assertThrows(
        RuntimeException.class,
        () -> eval(UplcAst.BuiltinFunction.BLS12_381_G1_ADD, List.of(raw, raw)),
        "bls12_381_G1_add must not unlift a bytestring as a G1 element");
    assertThrows(
        RuntimeException.class,
        () -> eval(UplcAst.BuiltinFunction.BLS12_381_G1_NEG, List.of(raw)),
        "bls12_381_G1_neg must not unlift a bytestring as a G1 element");
    assertThrows(
        RuntimeException.class,
        () -> eval(UplcAst.BuiltinFunction.BLS12_381_G1_EQUAL, List.of(raw, raw)),
        "bls12_381_G1_equal must not unlift a bytestring as a G1 element");
    assertThrows(
        RuntimeException.class,
        () -> eval(UplcAst.BuiltinFunction.BLS12_381_G1_COMPRESS, List.of(raw)),
        "bls12_381_G1_compress must not unlift a bytestring as a G1 element");
  }

  @Test
  void g2AndPairingBuiltinsRejectBytestringsToo() {
    UplcAst.Const rawG1 = new UplcAst.Const.ByteStringValue(G1_BYTES);
    UplcAst.Const rawG2 =
        new UplcAst.Const.ByteStringValue(HexFormat.of().parseHex(G2_HEX));
    assertThrows(
        RuntimeException.class,
        () -> eval(UplcAst.BuiltinFunction.BLS12_381_G2_ADD, List.of(rawG2, rawG2)),
        "bls12_381_G2_add must not unlift a bytestring as a G2 element");
    assertThrows(
        RuntimeException.class,
        () -> eval(UplcAst.BuiltinFunction.BLS12_381_MILLER_LOOP, List.of(rawG1, rawG2)),
        "bls12_381_millerLoop must not unlift bytestrings as group elements");

    // mulMlResult / finalVerify took bytestrings for the MlResult too.
    UplcAst.Const ml =
        eval(UplcAst.BuiltinFunction.BLS12_381_MILLER_LOOP, List.of(g1(), g2()));
    UplcAst.Const rawMl =
        new UplcAst.Const.ByteStringValue(((UplcAst.Const.Bls12_381_MlResult) ml).bytes());
    assertThrows(
        RuntimeException.class,
        () -> eval(UplcAst.BuiltinFunction.BLS12_381_MUL_ML_RESULT, List.of(rawMl, rawMl)),
        "bls12_381_mulMlResult must not unlift a bytestring as an MlResult");
    assertThrows(
        RuntimeException.class,
        () -> eval(UplcAst.BuiltinFunction.BLS12_381_FINAL_VERIFY, List.of(rawMl, rawMl)),
        "bls12_381_finalVerify must not unlift a bytestring as an MlResult");
  }

  @Test
  void multiScalarMulRejectsBytestringPoints() {
    UplcAst.Const rawList =
        new UplcAst.Const.ProtoList(List.of(new UplcAst.Const.ByteStringValue(G1_BYTES)));
    UplcAst.Const scalars =
        new UplcAst.Const.ProtoList(List.of(new UplcAst.Const.IntegerValue(BigInteger.ONE)));
    assertThrows(
        RuntimeException.class,
        () ->
            eval(
                UplcAst.BuiltinFunction.BLS12_381_G1_MULTI_SCALAR_MUL, List.of(scalars, rawList)),
        "bls12_381_G1_multiScalarMul must not unlift bytestring points");
  }

  // ── half 1, over-reject direction: tagged constants (and the literals that make them) work ───

  @Test
  void taggedElementsStillEvaluate() {
    assertDoesNotThrow(
        () -> eval(UplcAst.BuiltinFunction.BLS12_381_G1_ADD, List.of(g1(), g1())));
    assertDoesNotThrow(
        () -> eval(UplcAst.BuiltinFunction.BLS12_381_G2_ADD, List.of(g2(), g2())));
    assertDoesNotThrow(
        () -> eval(UplcAst.BuiltinFunction.BLS12_381_MILLER_LOOP, List.of(g1(), g2())));
  }

  @Test
  void aListLiteralOfGroupElementsParsesAsTaggedElements() {
    // The conformance corpus writes multiScalarMul's points exactly this way. Before the fix the
    // elements stayed ByteStringValue and only the builtins' bytestring fallback made it work.
    UplcAst.Const list = constOf("(con (list bls12_381_G2_element) [0x" + G2_HEX + "])");
    UplcAst.Const.ProtoList elems = assertInstanceOf(UplcAst.Const.ProtoList.class, list);
    assertEquals(1, elems.elements().size());
    assertInstanceOf(
        UplcAst.Const.Bls12_381_G2_Element.class,
        elems.elements().get(0),
        "a (list bls12_381_G2_element) literal must yield TAGGED elements");

    UplcAst.Const g1List =
        constOf(
            "(con (list bls12_381_G1_element) [0x"
                + HexFormat.of().formatHex(G1_BYTES)
                + "])");
    assertInstanceOf(
        UplcAst.Const.Bls12_381_G1_Element.class,
        ((UplcAst.Const.ProtoList) g1List).elements().get(0),
        "a (list bls12_381_G1_element) literal must yield TAGGED elements");
  }

  @Test
  void anInvalidGroupElementInAListLiteralIsAParseError() {
    // The conversion carries the same CIP-0381 validation the scalar literal does.
    assertThrows(
        RuntimeException.class,
        () -> constOf("(con (list bls12_381_G1_element) [0xdeadbeef])"),
        "a 4-byte 'G1 element' in a list literal must be refused, not silently kept as bytes");
  }

  // ── half 2: the variant-keyed 512-byte scalar bound ──────────────────────────────────────────

  /** {@code msmScalarUb + 1} = 2^4095 — the first value upstream's bound refuses. */
  private static final BigInteger OUT_OF_BOUND = BigInteger.ONE.shiftLeft(4095);

  @Test
  void scalarMulEnforcesTheScalarBoundOnlyFromVanRossem() {
    for (CostModelTemplate v :
        List.of(CostModelTemplate.VARIANT_A, CostModelTemplate.VARIANT_B, CostModelTemplate.VARIANT_C)) {
      assertDoesNotThrow(
          () ->
              Builtins.evaluateBuiltin(
                  UplcAst.BuiltinFunction.BLS12_381_G1_SCALAR_MUL,
                  List.of(new UplcAst.Const.IntegerValue(OUT_OF_BOUND), g1()),
                  v),
          () -> v + ": pre-vanRossem scalarMul is UNBOUNDED upstream (ensurable = False)");
    }
    for (CostModelTemplate v : List.of(CostModelTemplate.VARIANT_D, CostModelTemplate.VARIANT_E)) {
      assertThrows(
          RuntimeException.class,
          () ->
              Builtins.evaluateBuiltin(
                  UplcAst.BuiltinFunction.BLS12_381_G1_SCALAR_MUL,
                  List.of(new UplcAst.Const.IntegerValue(OUT_OF_BOUND), g1()),
                  v),
          () -> v + ": scalarMulE refuses a scalar past the 512-byte bound");
      assertThrows(
          RuntimeException.class,
          () ->
              Builtins.evaluateBuiltin(
                  UplcAst.BuiltinFunction.BLS12_381_G2_SCALAR_MUL,
                  List.of(new UplcAst.Const.IntegerValue(OUT_OF_BOUND.negate().subtract(BigInteger.ONE)), g2()),
                  v),
          () -> v + ": the bound is symmetric — msmScalarLb = -(2^4095)");
    }
  }

  @Test
  void inRangeScalarsAreUnaffectedByTheBound() {
    BigInteger justInside = OUT_OF_BOUND.subtract(BigInteger.ONE); // msmScalarUb
    for (CostModelTemplate v : CostModelTemplate.values()) {
      assertDoesNotThrow(
          () ->
              Builtins.evaluateBuiltin(
                  UplcAst.BuiltinFunction.BLS12_381_G1_SCALAR_MUL,
                  List.of(new UplcAst.Const.IntegerValue(justInside), g1()),
                  v),
          () -> v + ": msmScalarUb itself is IN range");
      assertDoesNotThrow(
          () ->
              Builtins.evaluateBuiltin(
                  UplcAst.BuiltinFunction.BLS12_381_G1_SCALAR_MUL,
                  List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(-44)), g1()),
                  v),
          () -> v + ": an ordinary small scalar must be unaffected");
    }
  }
}
