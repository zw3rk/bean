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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.NdcUplcRunner.Row;
import com.zw3rk.bean.plutus.uplc.NdcUplcVectors.Vector;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The comparison and classification logic of the NDC {@code uplc-conformance} runner, on hand-built
 * programs (nothing from the fetched vectors). (+) cases show what must be equal and what must map
 * to which class; (-) cases show what must not.
 */
final class NdcUplcCompareTest {

  private static UplcAst.Term term(String text) {
    return UplcParser.toDeBruijn(UplcParser.parse("(program 1.1.0 " + text + ")")).term();
  }

  // ── structural term equality ────────────────────────────────────────────

  /** (+) Terms that differ only in the names of their binders are equal. */
  @Test
  void alphaEquivalentTermsAreEqual() {
    assertTrue(NdcUplcCompare.equal(term("(lam x x)"), term("(lam y y)")));
    assertTrue(NdcUplcCompare.equal(term("(lam x (lam y x))"), term("(lam a (lam b a))")));
    assertTrue(
        NdcUplcCompare.equal(
            term("[(lam x (lam x x)) (con integer 1)]"),
            term("[(lam p (lam q q)) (con integer 1)]")));
  }

  /** (-) A different variable, binder structure or shape is a different term. */
  @Test
  void termsThatDifferInStructureAreNotEqual() {
    assertFalse(NdcUplcCompare.equal(term("(lam x (lam y x))"), term("(lam a (lam b b))")));
    assertFalse(NdcUplcCompare.equal(term("(lam x x)"), term("(delay (con unit ()))")));
    assertFalse(NdcUplcCompare.equal(term("(delay (error))"), term("(force (error))")));
    assertFalse(
        NdcUplcCompare.equal(term("(builtin addInteger)"), term("(builtin subtractInteger)")));
    assertFalse(
        NdcUplcCompare.equal(
            term("(constr 0 (con integer 1))"), term("(constr 1 (con integer 1))")));
  }

  /**
   * (-) Constants are compared by value: a different integer, bytestring or string is not equal.
   */
  @Test
  void differentConstantsAreNotEqual() {
    assertTrue(NdcUplcCompare.equal(term("(con integer 7)"), term("(con integer 7)")));
    assertFalse(NdcUplcCompare.equal(term("(con integer 7)"), term("(con integer 8)")));
    assertTrue(
        NdcUplcCompare.equal(term("(con bytestring #0a0b)"), term("(con bytestring #0a0b)")));
    assertFalse(
        NdcUplcCompare.equal(term("(con bytestring #0a0b)"), term("(con bytestring #0a0c)")));
    assertFalse(NdcUplcCompare.equal(term("(con string \"a\")"), term("(con string \"b\")")));
    assertFalse(NdcUplcCompare.equal(term("(con bool True)"), term("(con bool False)")));
  }

  /** (-) The element type of a list or array is part of the value; list and array differ. */
  @Test
  void listAndArrayElementTypesMatter() {
    assertTrue(
        NdcUplcCompare.equal(
            term("(con (list integer) [1,2])"), term("(con (list integer) [1,2])")));
    assertFalse(
        NdcUplcCompare.equal(term("(con (list integer) [])"), term("(con (list bool) [])")));
    assertFalse(
        NdcUplcCompare.equal(
            term("(con (list integer) [1,2])"), term("(con (list integer) [1,3])")));
    assertFalse(
        NdcUplcCompare.equal(term("(con (list integer) [])"), term("(con (array integer) [])")));
  }

  /** (+) Two encodings of one Data value are equal; (-) different Data values are not. */
  @Test
  void dataIsComparedByStructure() {
    byte[] definite = {(byte) 0x81, 0x01};
    byte[] indefinite = {(byte) 0x9f, 0x01, (byte) 0xff};
    byte[] other = {(byte) 0x81, 0x02};
    assertTrue(NdcUplcCompare.dataEqual(definite, indefinite));
    assertFalse(NdcUplcCompare.dataEqual(definite, other));
    assertFalse(NdcUplcCompare.dataEqual(definite, new byte[] {0x01}));
    // Malformed Data is equal only to itself.
    assertFalse(NdcUplcCompare.dataEqual(new byte[] {(byte) 0xff}, new byte[] {(byte) 0xfe}));
  }

  // ── outcome classes ─────────────────────────────────────────────────────

  /** (+) Each exception class maps to its own outcome. */
  @Test
  void eachExceptionClassMapsToItsOutcome() {
    assertEquals(
        Optional.of("parse error"),
        NdcUplcCompare.classifyParse(new IllegalArgumentException("bad")));
    assertEquals(
        Optional.of("evaluation failure"),
        NdcUplcCompare.classifyEvaluation(new CekMachine.CekException("boom")));
    assertEquals(
        Optional.of("evaluation failure"),
        NdcUplcCompare.classifyEvaluation(new NdcUplcCompare.GateFailure("pv")));
    assertEquals(
        Optional.of("out of budget"),
        NdcUplcCompare.classifyEvaluation(
            new CostModel.BudgetExhausted(new ExBudget(2, 2), new ExBudget(1, 1))));
  }

  /**
   * (-) Any other exception is no class, and an IllegalArgumentException in evaluation is not a
   * parse error.
   */
  @Test
  void anUnexpectedExceptionIsNoClass() {
    assertEquals(Optional.empty(), NdcUplcCompare.classifyParse(new NullPointerException()));
    assertEquals(Optional.empty(), NdcUplcCompare.classifyParse(new CekMachine.CekException("x")));
    assertEquals(
        Optional.empty(), NdcUplcCompare.classifyEvaluation(new IllegalArgumentException("x")));
    assertEquals(Optional.empty(), NdcUplcCompare.classifyEvaluation(new ArithmeticException()));
    assertEquals(Optional.empty(), NdcUplcCompare.classifyEvaluation(new StackOverflowError()));
    assertEquals(Optional.empty(), NdcUplcCompare.classifyEvaluation(new IllegalStateException()));
  }

  // ── rows, end to end, on hand-built vectors ─────────────────────────────

  private static final String BUDGET_OF_A_CONSTANT = "({cpu: 16100\n| mem: 200})";

  private static Vector vector(
      Path dir,
      String name,
      String program,
      String expected,
      String budget,
      PlutusLanguage language,
      int pv,
      boolean override)
      throws IOException {
    Path p = dir.resolve(name + ".uplc");
    Files.writeString(p, program);
    Files.writeString(dir.resolve(name + ".uplc.expected"), expected);
    Files.writeString(dir.resolve(name + ".uplc.budget.expected"), budget);
    return new Vector(name, name, "test", p, language, pv, override);
  }

  private static Row run(Vector v) {
    return new NdcUplcRunner().run(v);
  }

  /** (+) A success: the value equals the golden modulo names, and the budget matches. */
  @Test
  void aSuccessPassesBothDimensions(@TempDir Path dir) throws IOException {
    Row r =
        run(
            vector(
                dir,
                "ok",
                "(program 1.1.0 (con integer 1))",
                "(program 1.1.0 (con integer 1))",
                BUDGET_OF_A_CONSTANT,
                PlutusLanguage.PLUTUS_V3,
                11,
                false));
    assertTrue(r.passed(), String.valueOf(r.error()));
    assertEquals("success", r.evaluation().actual());
    assertEquals(Map.of("cpu", 16100L, "mem", 200L), r.budget().actual());
    assertEquals(Boolean.TRUE, r.budget().passed());
  }

  /** (+) A closure reads back with its environment, and binder names do not matter. */
  @Test
  void aClosureIsReadBackWithItsEnvironment(@TempDir Path dir) throws IOException {
    Row r =
        run(
            vector(
                dir,
                "closure",
                "(program 1.1.0 [(lam x (lam y x)) (con integer 7)])",
                "(program 1.1.0 (lam q (con integer 7)))",
                "({cpu: 1\n| mem: 1})",
                PlutusLanguage.PLUTUS_V3,
                11,
                false));
    assertEquals(Boolean.TRUE, r.evaluation().passed(), String.valueOf(r.error()));
    // The budget golden is wrong on purpose: the dimensions are scored separately.
    assertEquals(Boolean.FALSE, r.budget().passed());
    assertFalse(r.passed());
  }

  /** (-) A different value fails evaluation but its budget is still compared on its own. */
  @Test
  void aWrongValueFailsEvaluationOnly(@TempDir Path dir) throws IOException {
    Row r =
        run(
            vector(
                dir,
                "wrong",
                "(program 1.1.0 (con integer 1))",
                "(program 1.1.0 (con integer 2))",
                BUDGET_OF_A_CONSTANT,
                PlutusLanguage.PLUTUS_V3,
                11,
                false));
    assertEquals(Boolean.FALSE, r.evaluation().passed());
    assertEquals(Boolean.TRUE, r.budget().passed());
    assertFalse(r.passed());
    assertTrue(r.error().startsWith("mismatch"), r.error());
  }

  /** (+) The three failure classes, each from the right exception. */
  @Test
  void parseEvaluationAndBudgetFailuresAreKeptApart(@TempDir Path dir) throws IOException {
    Row parse =
        run(
            vector(
                dir,
                "p",
                "(program 1.1.0 (con integer",
                "parse error",
                "parse error",
                PlutusLanguage.PLUTUS_V3,
                11,
                false));
    assertTrue(parse.passed(), String.valueOf(parse.error()));
    assertEquals("parse error", parse.evaluation().actual());
    assertNull(parse.budget().passed());

    Row eval =
        run(
            vector(
                dir,
                "e",
                "(program 1.1.0 (error))",
                "evaluation failure",
                "evaluation failure",
                PlutusLanguage.PLUTUS_V3,
                11,
                false));
    assertTrue(eval.passed(), String.valueOf(eval.error()));
    assertEquals("evaluation failure", eval.evaluation().actual());

    // A loop spends its whole restricting budget: out of budget, not an evaluation failure.
    String loop = "(program 1.1.0 [(lam x [x x]) (lam x [x x])])";
    Row budget =
        run(
            vector(
                dir,
                "b",
                loop,
                "ignored",
                "({cpu: 9223372036854775807\n| mem: 704})",
                PlutusLanguage.PLUTUS_V3,
                11,
                true));
    assertTrue(budget.passed(), String.valueOf(budget.error()));
    assertEquals("out of budget", budget.evaluation().actual());
    assertNull(budget.budget().passed(), "an out-of-budget row has no scored budget");

    // The same loop where an evaluation failure is expected must NOT pass.
    Row confused =
        run(
            vector(
                dir,
                "c",
                loop,
                "evaluation failure",
                "evaluation failure",
                PlutusLanguage.PLUTUS_V3,
                11,
                false));
    assertFalse(confused.passed());
    assertEquals("out of budget", confused.evaluation().actual());
  }

  /** (+) A version the language does not have at the protocol version is an evaluation failure. */
  @Test
  void anUnavailableVersionIsAnEvaluationFailure(@TempDir Path dir) throws IOException {
    String program = "(program 1.1.0 (con integer 1))";
    Row before =
        run(
            vector(
                dir,
                "v",
                program,
                "evaluation failure",
                "evaluation failure",
                PlutusLanguage.PLUTUS_V1,
                10,
                false));
    assertTrue(before.passed(), String.valueOf(before.error()));
    Row from =
        run(
            vector(
                dir,
                "w",
                program,
                program,
                BUDGET_OF_A_CONSTANT,
                PlutusLanguage.PLUTUS_V1,
                11,
                false));
    assertTrue(from.passed(), String.valueOf(from.error()));
  }

  /**
   * (+) A free variable is an evaluation failure, as the pinned corpus' runner makes it (checked
   * before the run, plutus 252301cb {@code plutus-conformance/haskell/Spec.hs:18-23}); (-) it is
   * not a parse error.
   */
  @Test
  void aFreeVariableIsAnEvaluationFailureNotAParseError(@TempDir Path dir) throws IOException {
    Row free =
        run(
            vector(
                dir,
                "free",
                "(program 1.1.0 (delay x))",
                "evaluation failure",
                "evaluation failure",
                PlutusLanguage.PLUTUS_V3,
                11,
                false));
    assertTrue(free.passed(), String.valueOf(free.error()));
    assertEquals("evaluation failure", free.evaluation().actual());
    Row asParse =
        run(
            vector(
                dir,
                "free2",
                "(program 1.1.0 (delay x))",
                "parse error",
                "parse error",
                PlutusLanguage.PLUTUS_V3,
                11,
                false));
    assertFalse(asParse.passed());
  }

  /** (-) A golden the runner cannot read is a runner failure, never a pass. */
  @Test
  void anUnreadableGoldenIsARunnerFailure(@TempDir Path dir) throws IOException {
    Row r =
        run(
            vector(
                dir,
                "bad",
                "(program 1.1.0 (con integer 1))",
                "(program 1.1.0 (con integer",
                BUDGET_OF_A_CONSTANT,
                PlutusLanguage.PLUTUS_V3,
                11,
                false));
    assertFalse(r.passed());
    assertEquals("runner failure", r.evaluation().actual());
    assertTrue(r.error().startsWith("runner: "), r.error());
  }

  // ── reading a value back as a term (discharge) ──────────────────────────

  /** The result term of {@code text} evaluated as PlutusV3 at protocol version 11, read back. */
  private static UplcAst.Term evaluated(String text) {
    UplcAst.Program p = UplcParser.toDeBruijn(UplcParser.parse("(program 1.1.0 " + text + ")"));
    return DeepStack.run(
        "ndc-discharge-test",
        () ->
            NdcUplcCompare.discharge(
                new NdcUplcRunner().evaluate(p, PlutusLanguage.PLUTUS_V3, 11).value()));
  }

  /** (+) A delay thunk reads back as the delay, with the variables it captured substituted. */
  @Test
  void aDelayThunkIsReadBackAsADelay() {
    assertTrue(
        NdcUplcCompare.equal(
            term("(delay (con integer 1))"), evaluated("(delay (con integer 1))")));
    // The captured x is replaced by its value; the thunk is not run.
    assertTrue(
        NdcUplcCompare.equal(
            term("(delay [(builtin addInteger) (con integer 7)])"),
            evaluated("[(lam x (delay [(builtin addInteger) x])) (con integer 7)]")));
    // (-) A thunk is not its body, a delay is not a lambda, and the captured value matters.
    assertFalse(
        NdcUplcCompare.equal(term("(con integer 1)"), evaluated("(delay (con integer 1))")));
    assertFalse(
        NdcUplcCompare.equal(
            term("(lam x (con integer 1))"), evaluated("(delay (con integer 1))")));
    assertFalse(
        NdcUplcCompare.equal(
            term("(delay (con integer 8))"), evaluated("[(lam x (delay x)) (con integer 7)]")));
  }

  /** (+) A partially applied builtin reads back as the builtin applied to its arguments so far. */
  @Test
  void aPartiallyAppliedBuiltinIsReadBackWithItsArguments() {
    assertTrue(
        NdcUplcCompare.equal(
            term("[(builtin addInteger) (con integer 1)]"),
            evaluated("[(builtin addInteger) (con integer 1)]")));
    // Two arguments of a forced three-argument builtin.
    assertTrue(
        NdcUplcCompare.equal(
            term("[[(force (builtin ifThenElse)) (con bool True)] (con integer 5)]"),
            evaluated("[[(force (builtin ifThenElse)) (con bool True)] (con integer 5)]")));
    // An argument that is a closure is read back closed.
    assertTrue(
        NdcUplcCompare.equal(
            term("[(builtin addInteger) (lam y (con integer 3))]"),
            evaluated("[(builtin addInteger) [(lam x (lam y x)) (con integer 3)]]")));
    // (-) Another builtin, another argument, no argument and one argument too many all differ.
    UplcAst.Term partial = evaluated("[(builtin addInteger) (con integer 1)]");
    assertFalse(NdcUplcCompare.equal(term("[(builtin subtractInteger) (con integer 1)]"), partial));
    assertFalse(NdcUplcCompare.equal(term("[(builtin addInteger) (con integer 2)]"), partial));
    assertFalse(NdcUplcCompare.equal(term("(builtin addInteger)"), partial));
  }

  /** (+) A forced builtin reads back with as many forces as it was given; (-) not fewer or more. */
  @Test
  void aForcedBuiltinIsReadBackWithItsForces() {
    assertTrue(
        NdcUplcCompare.equal(
            term("(force (builtin ifThenElse))"), evaluated("(force (builtin ifThenElse))")));
    assertTrue(
        NdcUplcCompare.equal(
            term("(force (force (builtin fstPair)))"),
            evaluated("(force (force (builtin fstPair)))")));
    // Forced, then given an argument: the force sits under the application.
    assertTrue(
        NdcUplcCompare.equal(
            term("[(force (builtin ifThenElse)) (con bool True)]"),
            evaluated("[(force (builtin ifThenElse)) (con bool True)]")));
    UplcAst.Term forcedOnce = evaluated("(force (builtin ifThenElse))");
    assertFalse(NdcUplcCompare.equal(term("(builtin ifThenElse)"), forcedOnce));
    assertFalse(NdcUplcCompare.equal(term("(force (force (builtin ifThenElse)))"), forcedOnce));
    assertFalse(NdcUplcCompare.equal(term("(force (builtin chooseUnit))"), forcedOnce));
  }

  /**
   * (+) A constr value reads back as a constr with its fields' values; (-) tag and fields matter.
   */
  @Test
  void aConstrValueIsReadBackWithItsFields() {
    assertTrue(
        NdcUplcCompare.equal(
            term("(constr 1 (con integer 1) (con integer 3))"),
            evaluated("(constr 1 (con integer 1) [(lam x x) (con integer 3)])")));
    // A field that is a closure is read back with its environment.
    assertTrue(
        NdcUplcCompare.equal(
            term("(constr 0 (lam x (con integer 5)))"),
            evaluated("(constr 0 [(lam y (lam x y)) (con integer 5)])")));
    // A field that is a thunk stays a thunk.
    assertTrue(
        NdcUplcCompare.equal(
            term("(constr 2 (delay (con integer 9)))"),
            evaluated("(constr 2 (delay (con integer 9)))")));
    assertTrue(NdcUplcCompare.equal(term("(constr 4)"), evaluated("(constr 4)")));
    UplcAst.Term value = evaluated("(constr 1 (con integer 1) (con integer 3))");
    assertFalse(NdcUplcCompare.equal(term("(constr 2 (con integer 1) (con integer 3))"), value));
    assertFalse(NdcUplcCompare.equal(term("(constr 1 (con integer 3) (con integer 1))"), value));
    assertFalse(NdcUplcCompare.equal(term("(constr 1 (con integer 1))"), value));
  }

  /** The cost-model id follows the reference's naming. */
  @Test
  void costModelIdsFollowTheReference() {
    assertEquals("v3-pv11-default", Vector.costModelId(PlutusLanguage.PLUTUS_V3, 11));
    assertEquals("v3-pv10-conformance", Vector.costModelId(PlutusLanguage.PLUTUS_V3, 10));
    assertEquals("v1-pv10-default", Vector.costModelId(PlutusLanguage.PLUTUS_V1, 10));
    assertEquals("v2-pv11-default", Vector.costModelId(PlutusLanguage.PLUTUS_V2, 11));
  }
}
