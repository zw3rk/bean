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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatDecoder;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import java.math.BigInteger;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression: the live Preprod monitor (darwin-1) reported "phase-2 INVALID … flat: unknown term tag
 * 12 / 10" on real V3 scripts. Root cause: the flat codec mis-encoded UPLC 1.1.0 {@code case}. The
 * upstream {@code Flat} instance encodes {@code Case arg cs} as {@code tag9 ‖ arg ‖ encode cs} where
 * {@code cs :: [Term]} is the ordinary cons-bit list ({@code 1 ‖ term} per branch, {@code 0} to end) —
 * the SAME encoding as a {@code Constr}'s fields. bean instead wrote a {@code Natural} branch count and
 * read back a count plus a spurious per-branch tag, so a real {@code case} desynced the bitstream and
 * later read garbage 4-bit values (10/12) as the next term tag.
 *
 * <p>This was invisible to both test corpora: the conformance corpus is <em>textual</em> UPLC (never
 * exercises the flat decoder) and the on-chain differential corpus is V1/V2 (no Constr/Case — those
 * are V3 / UPLC 1.1.0).
 *
 * <p>Golden bytes are from the canonical {@code uplc} (1.65.0.0):
 * {@code uplc convert --if textual --of flat} on
 * {@code (program 1.1.0 (case (constr 1) (con integer 100) (con integer 200)))} — the scrutinee
 * {@code (constr 1)} selects branch index 1, so the program evaluates to {@code (con integer 200)}.
 */
final class Regression_flat_case_branch_list {

  private static final HexFormat HEX = HexFormat.of();
  // canonical uplc 1.65.0.0: (program 1.1.0 (case (constr 1) (con integer 100) (con integer 200)))
  private static final byte[] GOLDEN = HEX.parseHex("0101009801520c801a41200601");

  @Test
  void decodesAndEvaluatesRealFlatCase() {
    UplcAst.Program p = UplcFlatDecoder.decode(GOLDEN);
    assertEquals(new UplcAst.Version(1, 1, 0), p.version());
    assertInstanceOf(UplcAst.Term.Case.class, p.term());

    UplcAst.Term.Case c = (UplcAst.Term.Case) p.term();
    assertInstanceOf(UplcAst.Term.Constr.class, c.scrutinee());
    assertEquals(2, c.branches().size(), "two positional branches: [con 100, con 200]");
    // Branch constrTag must be the positional index (0, 1) — the CEK selects by constrTag.
    assertEquals(0, c.branches().get(0).constrTag());
    assertEquals(1, c.branches().get(1).constrTag());

    // (constr 1) selects branch 1 → (con integer 200).
    CekMachine.CekValue v = CekMachine.evaluate(p.term());
    assertInstanceOf(CekMachine.CekValue.Con.class, v);
    UplcAst.Const result = ((CekMachine.CekValue.Con) v).value();
    assertInstanceOf(UplcAst.Const.IntegerValue.class, result);
    assertEquals(BigInteger.valueOf(200), ((UplcAst.Const.IntegerValue) result).value());
  }

  @Test
  void reEncodesCaseToCanonicalFlatBytes() {
    UplcAst.Program p = UplcFlatDecoder.decode(GOLDEN);
    assertArrayEquals(
        GOLDEN, UplcFlatEncoder.encode(p), "re-encoded case must be byte-identical to canonical uplc");
  }

  // The real V3 sums-of-products pattern: a constr WITH fields, branches that are lambdas binding
  // those fields. canonical uplc 1.65.0.0:
  //   (program 1.1.0 (case (constr 0 (con integer 5) (con integer 7)) (lam a (lam b a)) (lam a a)))
  // constr tag 0 selects branch 0 = (lam a (lam b a)); the fields 5,7 are applied to it → 5.
  private static final byte[] GOLDEN_FIELDS = HEX.parseHex("0101009800a4015480392200290009");

  @Test
  void decodesEvaluatesAndReEncodesConstrWithFields() {
    UplcAst.Program p = UplcFlatDecoder.decode(GOLDEN_FIELDS);
    assertInstanceOf(UplcAst.Term.Case.class, p.term());

    CekMachine.CekValue v = CekMachine.evaluate(p.term());
    assertInstanceOf(CekMachine.CekValue.Con.class, v);
    UplcAst.Const result = ((CekMachine.CekValue.Con) v).value();
    assertInstanceOf(UplcAst.Const.IntegerValue.class, result);
    assertEquals(
        BigInteger.valueOf(5),
        ((UplcAst.Const.IntegerValue) result).value(),
        "branch 0 (lam a (lam b a)) applied to fields 5,7 → 5");

    assertArrayEquals(GOLDEN_FIELDS, UplcFlatEncoder.encode(p), "byte-identical round-trip");
  }
}
