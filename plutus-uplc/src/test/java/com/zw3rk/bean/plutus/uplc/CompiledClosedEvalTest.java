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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Closed-program parity of {@link CompiledCek#evaluateWithinBudget} against {@link
 * CekMachine#evaluateWithinBudget}: same value, same {@link ExBudget}, same failure (exception
 * class, message and spent budget) in counting and restricting mode. Closure results differ only
 * in representation — {@code Delayed} (term tier) vs {@code NodeClosure} (compiled tier).
 */
@DisplayName("CompiledCek closed evaluation parity with CekMachine")
class CompiledClosedEvalTest {

  private static UplcAst.Term parse(String body) {
    return UplcParser.toDeBruijn(UplcParser.parse("(program 1.1.0 " + body + ")")).term();
  }

  private static CompiledProgram compile(UplcAst.Term term) {
    return DeepStack.run("test-compile", () -> CompiledProgram.compile(term));
  }

  private static UplcAst.Term intTerm(long v) {
    return new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.valueOf(v)));
  }

  /** {@code force(force(ifThenElse) true (delay 1) (delay 2))} as a closed body. */
  private static UplcAst.Term ifElseBody() {
    UplcAst.Term cond =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Force(
                new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.IF_THEN_ELSE.index())),
            new UplcAst.Term.Constant(new UplcAst.Const.BoolValue(true)));
    UplcAst.Term applied =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Apply(cond, new UplcAst.Term.Delay(intTerm(1))),
            new UplcAst.Term.Delay(intTerm(2)));
    return new UplcAst.Term.Force(applied);
  }

  /** {@code case (constr 1 [42]) [1 -> (lam x x)]} as a closed body. */
  private static UplcAst.Term caseBody() {
    UplcAst.Term scrutinee = new UplcAst.Term.Constr(BigInteger.ONE, List.of(intTerm(42)));
    UplcAst.Term.Branch branch =
        new UplcAst.Term.Branch(
            1L,
            List.of(),
            new UplcAst.Term.Lambda(
                UplcAst.Name.deBruijn(0), new UplcAst.Term.Variable(UplcAst.Name.deBruijn(1))));
    return new UplcAst.Term.Case(scrutinee, List.of(branch));
  }

  /** Six nested applications returning the outermost bound value (deep de Bruijn index 6). */
  private static UplcAst.Term deepVarBody() {
    UplcAst.Term body = new UplcAst.Term.Variable(UplcAst.Name.deBruijn(6));
    for (int i = 0; i < 6; i++) {
      body = new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), body);
    }
    UplcAst.Term applied = body;
    for (int i = 1; i <= 6; i++) {
      applied = new UplcAst.Term.Apply(applied, intTerm(i));
    }
    return applied;
  }

  private static List<UplcAst.Term> closedTerms() {
    return List.of(
        parse("(con integer 42)"),
        parse("[[(builtin addInteger) (con integer 40)] (con integer 2)]"),
        parse("(force (delay (con integer 7)))"),
        ifElseBody(),
        caseBody(),
        deepVarBody());
  }

  @Test
  @DisplayName("counting mode: byte-identical budget and value on closed terms")
  void countingParity() {
    for (UplcAst.Term term : closedTerms()) {
      var plain = CekMachine.evaluateWithinBudget(term, new CostModel());
      var compiled = CompiledCek.evaluateWithinBudget(compile(term), new CostModel());
      assertEquals(plain.budget(), compiled.budget(), "budget for " + term);
      assertEquals(plain.value(), compiled.value(), "value for " + term);
    }
  }

  @Test
  @DisplayName("closure result: NodeClosure on the compiled tier, Delayed on the plain tier")
  void closureResult() {
    UplcAst.Term term = parse("(lam x x)");
    var plain = CekMachine.evaluateWithinBudget(term, new CostModel());
    var compiled = CompiledCek.evaluateWithinBudget(compile(term), new CostModel());
    assertEquals(plain.budget(), compiled.budget());
    assertInstanceOf(CekMachine.CekValue.Delayed.class, plain.value());
    assertInstanceOf(CekMachine.CekValue.NodeClosure.class, compiled.value());
  }

  @Test
  @DisplayName("error term: same failure and spent budget on both tiers")
  void errorParity() {
    UplcAst.Term term = parse("(error)");
    CostModel plainModel = new CostModel();
    CostModel compiledModel = new CostModel();
    var plainError =
        assertThrows(
            CekMachine.CekException.class,
            () -> CekMachine.evaluateWithinBudget(term, plainModel));
    var compiledError =
        assertThrows(
            CekMachine.CekException.class,
            () -> CompiledCek.evaluateWithinBudget(compile(term), compiledModel));
    assertEquals(plainError.getMessage(), compiledError.getMessage());
    assertEquals(plainModel.total(), compiledModel.total());
  }

  @Test
  @DisplayName("restricting mode: identical exhaustion point and spent budget")
  void restrictingParity() {
    CostModel probe = new CostModel();
    probe.chargeStartup();
    ExBudget startup = probe.total();
    ExBudget ceiling =
        new ExBudget(startup.cpu() + 10, startup.memory() + 10);
    for (UplcAst.Term term : closedTerms()) {
      CostModel plainModel = new CostModel(ceiling);
      CostModel compiledModel = new CostModel(ceiling);
      assertThrows(
          CostModel.BudgetExhausted.class,
          () -> CekMachine.evaluateWithinBudget(term, plainModel),
          "plain tier must exhaust for " + term);
      assertThrows(
          CostModel.BudgetExhausted.class,
          () -> CompiledCek.evaluateWithinBudget(compile(term), compiledModel),
          "compiled tier must exhaust for " + term);
      assertEquals(plainModel.total(), compiledModel.total(), "spent for " + term);
      assertTrue(
          plainModel.total().cpu() > ceiling.cpu() || plainModel.total().memory() > ceiling.memory(),
          "spent must exceed the ceiling for " + term);
    }
  }
}
