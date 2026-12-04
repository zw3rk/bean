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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.plutus.uplc.PlutusRules;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * plutus 1.73 {@code ScopeCheckMode}: {@code mkTermToEvaluate} ({@code
 * PlutusLedgerApi/Common/Eval.hs:127-134} at 1.73.0.0) runs {@code UPLC.checkScope} in {@code
 * NoCaseConstr} mode below {@code dijkstraPV} (12) and {@code Full} from 12 on. {@code Full} also
 * traverses {@code Constr} fields and {@code Case} scrutinee and branches ({@code
 * UntypedPlutusCore/Check/Scope.hs}), so a free variable hidden in a never-forced subtree fails
 * phase 2 there — while at 11, or under the 1.68/1.71 rules that predate the mode, it passes.
 */
final class Regression_w49_1_scope_full_at_dijkstra_pv {

  private static final int DIJKSTRA_PV = 12;

  private static UplcAst.Term var(int index) {
    return new UplcAst.Term.Variable(UplcAst.Name.deBruijn(index));
  }

  private static UplcAst.Term unit() {
    return new UplcAst.Term.Constant(new UplcAst.Const.UnitValue());
  }

  /** {@code (constr 0 [var(1)])} under one lambda: the field dangles (level 1, index 2). */
  private static UplcAst.Term constrWithFreeField() {
    return new UplcAst.Term.Lambda(
        UplcAst.Name.deBruijn(0), new UplcAst.Term.Constr(BigInteger.ZERO, List.of(var(2))));
  }

  /** {@code (case (constr 0 []) [0 -> var(1)])} under one lambda: the branch dangles. */
  private static UplcAst.Term caseWithFreeBranch() {
    UplcAst.Term scrutinee = new UplcAst.Term.Constr(BigInteger.ZERO, List.of());
    UplcAst.Term.Branch branch = new UplcAst.Term.Branch(0L, List.of(), var(2));
    return new UplcAst.Term.Lambda(
        UplcAst.Name.deBruijn(0), new UplcAst.Term.Case(scrutinee, List.of(branch)));
  }

  /** Well-scoped constr and case: bound variables only. */
  private static UplcAst.Term wellScopedConstrCase() {
    UplcAst.Term constr = new UplcAst.Term.Constr(BigInteger.ZERO, List.of(var(1)));
    UplcAst.Term.Branch branch = new UplcAst.Term.Branch(0L, List.of(), var(1));
    UplcAst.Term cse = new UplcAst.Term.Case(constr, List.of(branch));
    return new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), cse);
  }

  /** (-) Free variable in a constr field fails under 1.73 at protocol 12. */
  @Test
  void freeVariableInConstrFieldFailsFull() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            Phase2Validator.checkScope(
                constrWithFreeField(), PlutusRules.DIJKSTRA_1_73, DIJKSTRA_PV));
  }

  /** (-) Free variable in a case branch fails under 1.73 at protocol 12. */
  @Test
  void freeVariableInCaseBranchFailsFull() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            Phase2Validator.checkScope(
                caseWithFreeBranch(), PlutusRules.DIJKSTRA_1_73, DIJKSTRA_PV));
  }

  /** (+) The same terms pass under 1.73 below protocol 12 (NoCaseConstr). */
  @Test
  void hiddenVariablesPassBelowDijkstraPv() {
    assertDoesNotThrow(
        () ->
            Phase2Validator.checkScope(
                constrWithFreeField(), PlutusRules.DIJKSTRA_1_73, DIJKSTRA_PV - 1));
    assertDoesNotThrow(
        () ->
            Phase2Validator.checkScope(
                caseWithFreeBranch(), PlutusRules.DIJKSTRA_1_73, DIJKSTRA_PV - 1));
  }

  /** (+) The 1.71 rules have no Full mode: hidden variables pass even at protocol 12. */
  @Test
  void hiddenVariablesPassUnder171RulesAtPv12() {
    assertDoesNotThrow(
        () ->
            Phase2Validator.checkScope(
                constrWithFreeField(), PlutusRules.DIJKSTRA_1_71, DIJKSTRA_PV));
    assertDoesNotThrow(
        () ->
            Phase2Validator.checkScope(
                caseWithFreeBranch(), PlutusRules.DIJKSTRA_1_71, DIJKSTRA_PV));
  }

  /** (+) The legacy rules have no Full mode either. */
  @Test
  void hiddenVariablesPassUnderLegacyRules() {
    assertDoesNotThrow(
        () ->
            Phase2Validator.checkScope(
                constrWithFreeField(), PlutusRules.LEGACY_1_68, DIJKSTRA_PV - 1));
  }

  /** (+) Well-scoped constr/case passes in every mode. */
  @Test
  void wellScopedConstrCasePassesEverywhere() {
    for (PlutusRules rules : PlutusRules.values()) {
      for (int pv : new int[] {DIJKSTRA_PV - 1, DIJKSTRA_PV}) {
        assertDoesNotThrow(
            () -> Phase2Validator.checkScope(wellScopedConstrCase(), rules, pv),
            rules + " at PV" + pv);
      }
    }
  }

  /** (-) A classically free variable still fails in every mode. */
  @Test
  void plainFreeVariableFailsEverywhere() {
    UplcAst.Term free = new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), var(2));
    for (PlutusRules rules : PlutusRules.values()) {
      for (int pv : new int[] {DIJKSTRA_PV - 1, DIJKSTRA_PV}) {
        assertThrows(
            IllegalArgumentException.class,
            () -> Phase2Validator.checkScope(free, rules, pv),
            rules + " at PV" + pv);
      }
    }
  }
}
