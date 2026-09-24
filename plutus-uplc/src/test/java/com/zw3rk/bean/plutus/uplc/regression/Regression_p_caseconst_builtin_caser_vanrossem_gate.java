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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.CostModel;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * P-CASECONST — {@code case} on a <em>builtin constant</em> is gated at vanRossem (PV11), not by
 * the UPLC version.
 *
 * <p><b>Reference.</b> Upstream's CEK dispatches a non-{@code constr} scrutinee through an implicit
 * <em>caser</em> ({@code UntypedPlutusCore/Evaluation/Machine/Cek/Internal.hs} @ {@code 252301c}):
 *
 * <pre>
 *   VCon val -&gt; case unCaserBuiltin ?cekCaserBuiltin val cs of
 *     HeadError err -&gt; throwErrorDischarged (OperationalError $ CekCaseBuiltinError err) e
 *     ...
 * </pre>
 *
 * and every ledger language supplies that caser <b>by protocol version</b>, identically
 * ({@code PlutusLedgerApi.V{1,2,3}.EvaluationContext.mkEvaluationContext}):
 *
 * <pre>
 *   \pv -&gt; if pv &lt; vanRossemPV
 *            then unavailableCaserBuiltin $ getMajorProtocolVersion pv
 *            else CaserBuiltin caseBuiltin
 * </pre>
 *
 * with ({@code PlutusCore/Builtin/Case.hs})
 *
 * <pre>
 *   unavailableCaserBuiltin ver = CaserBuiltin $ \_ _ -&gt;
 *     HeadError $ "'case' on values of built-in types is not supported in protocol version " ...
 * </pre>
 *
 * <p>So below PV11 casing <em>any</em> builtin constant is an evaluation failure upstream, whatever
 * the UPLC version says. bean gated it on UPLC ≥ 1.1.0 alone, and PlutusV3 may declare 1.1.0 from
 * Chang (PV9) — so {@code (case (con bool True) …)} in a V3 script returned a branch on bean at
 * PV9/PV10 where cardano-node fails the script. Forging: a block the network rejects. Following: a
 * disagreement on {@code is_valid}.
 *
 * <p><b>How the gate is keyed.</b> bean has no protocol-major in the machine, but it does thread
 * the builtin-<em>semantics</em> variant, and upstream's own PV thresholds make the two equivalent:
 * V1/V2 take variant D at {@code pv >= vanRossemPV} (A below Chang, B between), and V3 takes
 * variant E at {@code pv >= vanRossemPV} (C below). So "the caser is available" ⟺ "the variant is
 * D or E" — exactly, with no new plumbing. The variant-less default stays E (the PV11 V3 shape),
 * which is what the conformance corpus's 26 {@code term/constant-case} cases run under, so they are
 * untouched.
 */
final class Regression_p_caseconst_builtin_caser_vanrossem_gate {

  /** {@code (case (con bool True) (con integer 0) (con integer 1))} — upstream's bool-02. */
  private static final String CASE_ON_BOOL =
      "(program 1.1.0 (case (con bool True) (con integer 0) (con integer 1)))";

  /** {@code (case (con unit ()) (con integer 42))} — upstream's unit-01. */
  private static final String CASE_ON_UNIT =
      "(program 1.1.0 (case (con unit ()) (con integer 42)))";

  /** The same shape but on a real {@code constr}: never gated, at any protocol version. */
  private static final String CASE_ON_CONSTR =
      "(program 1.1.0 (case (constr 1 ) (con integer 0) (con integer 1)))";

  /** The pre-vanRossem variants: V1/V2 below PV11 (A, B) and V3 below PV11 (C). */
  private static final List<CostModelTemplate> PRE_VAN_ROSSEM =
      List.of(CostModelTemplate.VARIANT_A, CostModelTemplate.VARIANT_B, CostModelTemplate.VARIANT_C);

  /** The vanRossem+ variants: V1/V2 at PV11 (D) and V3 at PV11 (E). */
  private static final List<CostModelTemplate> VAN_ROSSEM =
      List.of(CostModelTemplate.VARIANT_D, CostModelTemplate.VARIANT_E);

  /**
   * The red case. Variant C is PlutusV3 on Conway PV9/PV10 — a real, deployed, reachable
   * combination, since V3 may declare UPLC 1.1.0 from Chang. Upstream's caser is
   * {@code unavailableCaserBuiltin} there, so the script fails.
   */
  @Test
  void caseOnABuiltinConstantFailsBeforeVanRossem() {
    for (CostModelTemplate v : PRE_VAN_ROSSEM) {
      for (String prog : List.of(CASE_ON_BOOL, CASE_ON_UNIT)) {
        CekMachine.CekException ex =
            assertThrows(
                CekMachine.CekException.class,
                () -> eval(prog, v),
                () -> v + ": 'case' on a builtin constant is not available before vanRossem");
        assertTrue(
            ex.getMessage().contains("not supported in protocol version"),
            () -> v + ": expected the upstream caser message, got: " + ex.getMessage());
      }
    }
  }

  /** At vanRossem the caser is installed and casing a constant behaves exactly as it does today. */
  @Test
  void caseOnABuiltinConstantStillWorksAtVanRossem() {
    for (CostModelTemplate v : VAN_ROSSEM) {
      assertEquals(
          BigInteger.ONE,
          integerResult(eval(CASE_ON_BOOL, v)),
          () -> v + ": (case (con bool True) 0 1) must still select branch 1");
      assertEquals(
          BigInteger.valueOf(42),
          integerResult(eval(CASE_ON_UNIT, v)),
          () -> v + ": (case (con unit ()) 42) must still select the only branch");
    }
  }

  /**
   * The gate is on the <em>builtin</em> caser only. {@code case} over a genuine {@code constr} is
   * plain sums-of-products and is available wherever UPLC 1.1.0 is — every variant, unchanged.
   */
  @Test
  void caseOnAConstrIsNeverGated() {
    for (CostModelTemplate v : CostModelTemplate.values()) {
      assertEquals(
          BigInteger.ONE,
          integerResult(eval(CASE_ON_CONSTR, v)),
          () -> v + ": casing a constr must not be affected by the builtin-caser gate");
    }
  }

  /**
   * The variant-less entry — the conformance oracle and every diagnostic path — defaults to variant
   * E (the PV11 PlutusV3 shape), so the corpus's {@code term/constant-case} family is untouched.
   */
  @Test
  void theDefaultPathKeepsCaseOnConstantsEnabled() {
    assertEquals(
        BigInteger.ONE,
        integerResult(
            CekMachine.evaluateWithBudget(
                UplcParser.toDeBruijn(UplcParser.parse(CASE_ON_BOOL)).term())),
        "the default (conformance) path is variant E: case-on-constants stays enabled");
  }

  private static CekMachine.EvalResult eval(String program, CostModelTemplate variant) {
    UplcAst.Program p = UplcParser.toDeBruijn(UplcParser.parse(program));
    return CekMachine.evaluateWithinBudget(p.term(), costFor(variant));
  }

  private static BigInteger integerResult(CekMachine.EvalResult r) {
    UplcAst.Const c = ((CekMachine.CekValue.Con) r.value()).value();
    return ((UplcAst.Const.IntegerValue) c).value();
  }

  private static CostModel costFor(CostModelTemplate template) {
    // The language only picks the flat parameter order; the caser gate keys on the variant.
    PlutusLanguage lang =
        switch (template) {
          case VARIANT_C, VARIANT_E -> PlutusLanguage.PLUTUS_V3;
          default -> PlutusLanguage.PLUTUS_V2;
        };
    long[] vec = CostModelFromFlat.flatten(lang, template);
    return new CostModel(
        CostModel.fromFlatList(lang, vec, template),
        new ExBudget(Long.MAX_VALUE, Long.MAX_VALUE),
        template);
  }
}
