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

import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelParts;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.NdcUplcVectors.Vector;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs one NDC {@code uplc-conformance} vector against bean and scores it.
 *
 * <p>The way amaru's harness runs it ({@code tests/conformance.rs}, {@code
 * tests/conformance_extra.rs}), with bean's own parts:
 *
 * <ol>
 *   <li><b>Parse</b> with {@link UplcParser#parse(String)} (the textual reading the vendored {@code
 *       252301cb} corpus pins; {@code -Dndc.uplc.strictParse=true} switches to the strict reading
 *       of bean's pinned plutus, see {@link #STRICT_PARSE_PROPERTY}). {@link
 *       IllegalArgumentException} is a parse error. The conversion to de Bruijn then fails on a
 *       free variable, which is an evaluation failure, as the pinned corpus' own runner makes it
 *       (plutus 252301cb {@code plutus-conformance/haskell/Spec.hs:18-23}); plutus 1.71 calls it a
 *       decode error.
 *   <li><b>Gate</b>: the declared Plutus Core version must be available to the vector's Plutus
 *       language at its protocol version ({@link PlcVersionAvailability}) and every builtin it
 *       names too ({@link BuiltinAvailability}): the two predicates the flat route calls, over a
 *       test-code walk of the term that {@code NdcUplcGateTest} proves equivalent to the flat
 *       route. A refusal is an evaluation failure ({@link NdcUplcCompare.GateFailure}).
 *   <li><b>Evaluate in restricting mode</b>, cpu 10 000 000 000 and mem 14 000 000, under the cost
 *       model bean builds for the language and protocol version from its own templates ({@link
 *       #costParts}), with the semantics variant {@link CostModelTemplate#forLanguageAndProtocol}
 *       selects. {@link CostModel.BudgetExhausted} is out of budget, {@link
 *       CekMachine.CekException} an evaluation failure.
 *   <li><b>Score</b> evaluation and budget separately. Evaluation: the class matches, and for a
 *       success the result term equals the golden term structurally. Budget: only when the golden
 *       is a success; the consumed cpu and memory equal the golden's.
 * </ol>
 *
 * Any other exception is a runner failure of that row ({@link Row#error} starts with {@code
 * "runner: "}); it never stands for an expected class.
 */
final class NdcUplcRunner {

  /** Restricting mode as amaru's {@code eval_default} runs: cpu 10B, mem 14M. */
  static final ExBudget LIMIT = new ExBudget(10_000_000_000L, 14_000_000L);

  /** The golden budget format, {@code ({cpu: N\n| mem: M})}, with any whitespace. */
  private static final Pattern BUDGET =
      Pattern.compile("\\(\\{\\s*cpu:\\s*(-?\\d+)\\s*\\|\\s*mem:\\s*(-?\\d+)\\s*\\}\\)");

  /** One side of a dimension: expected or actual outcome and whether they agree. */
  record Dimension(Object expected, Object actual, Boolean passed) {}

  /**
   * The scored vector. {@code error} is {@code null} unless the row did not pass for a reason worth
   * saying.
   */
  record Row(Vector vector, Dimension evaluation, Dimension budget, boolean passed, String error) {}

  /** The cost models, built once per (language, protocol version) from bean's templates. */
  private final Map<String, CostModelParts> parts = new HashMap<>();

  /** The cost-model parts bean uses for {@code language} at {@code protocolMajor}. */
  CostModelParts costParts(PlutusLanguage language, int protocolMajor) {
    return parts.computeIfAbsent(
        language + "@" + protocolMajor,
        k -> {
          CostModelTemplate template =
              CostModelTemplate.forLanguageAndProtocol(language, protocolMajor);
          return CostModelFromFlat.fromFlatList(
              language, CostModelFromFlat.flatten(language, template), template);
        });
  }

  /** What a vector expects: an outcome class, the golden term for a success, the golden budget. */
  record Expected(String outcome, UplcAst.Term term, ExBudget budget, ExBudget budgetShown) {}

  Row run(Vector v) {
    return DeepStack.run("ndc-uplc-vector", () -> runOnBigStack(v));
  }

  private Row runOnBigStack(Vector v) {
    Expected expected;
    try {
      expected = expected(v);
    } catch (RuntimeException e) {
      return runnerFailure(v, null, "the golden does not read: " + e);
    }
    Object budgetExpected = budgetObject(expected.budgetShown());

    // 1. parse
    UplcAst.Program named;
    try {
      named = parseText(NdcUplcVectors.read(v.program()));
    } catch (Throwable t) {
      Optional<String> cls = NdcUplcCompare.classifyParse(t);
      if (cls.isEmpty()) {
        return runnerFailure(v, expected, "parser threw " + t);
      }
      return scored(
          v, expected, budgetExpected, cls.get(), null, null, "parser: " + t.getMessage());
    }
    // The pinned corpus' runner (plutus 252301cb plutus-conformance/haskell/Spec.hs:18-23,
    // Common.hs:200-206) checks a program for free variables before it runs and reports it as an
    // evaluation failure, not a parse error (plutus 1.71 changed it to a decode error). The only
    // IllegalArgumentException bean's conversion to de Bruijn throws is an unbound variable.
    UplcAst.Program program;
    try {
      program = UplcParser.toDeBruijn(named);
    } catch (IllegalArgumentException e) {
      return scored(
          v,
          expected,
          budgetExpected,
          NdcUplcCompare.EVALUATION_FAILURE,
          null,
          null,
          "free variable: " + e.getMessage());
    } catch (Throwable t) {
      return runnerFailure(v, expected, "de Bruijn conversion threw " + t);
    }

    // 2. gate, 3. evaluate (restricting)
    CekMachine.EvalResult result;
    try {
      result = evaluate(program, v.language(), v.protocolMajor());
    } catch (Throwable t) {
      Optional<String> cls = NdcUplcCompare.classifyEvaluation(t);
      if (cls.isEmpty()) {
        return runnerFailure(v, expected, "evaluation threw " + t);
      }
      return scored(
          v, expected, budgetExpected, cls.get(), null, null, "machine: " + t.getMessage());
    }

    // 4. the value, read back as a term
    UplcAst.Term actualTerm;
    try {
      actualTerm = NdcUplcCompare.discharge(result.value());
    } catch (Throwable t) {
      return runnerFailure(v, expected, "reading the result back threw " + t);
    }
    return scored(
        v, expected, budgetExpected, NdcUplcCompare.SUCCESS, actualTerm, result.budget(), null);
  }

  /**
   * Gate, then evaluate in restricting mode, as {@code language} at {@code protocolMajor}: the
   * steps 2 and 3 of the class comment. Throws {@link NdcUplcCompare.GateFailure} for a refusal,
   * {@link CostModel.BudgetExhausted} for out of budget and {@link CekMachine.CekException} for an
   * evaluation failure.
   */
  CekMachine.EvalResult evaluate(
      UplcAst.Program program, PlutusLanguage language, int protocolMajor) {
    gate(program, language, protocolMajor);
    CostModel cost =
        new CostModel(
            costParts(language, protocolMajor),
            LIMIT,
            CostModelTemplate.forLanguageAndProtocol(language, protocolMajor));
    return CekMachine.evaluateWithinBudget(
        program.term(),
        cost,
        new CekMachine.MachineParameters(
            PlutusRules.LEGACY_1_68, protocolMajor, program.version()));
  }

  /**
   * Refuse a program whose version or builtins the language does not have at the protocol version.
   *
   * <p>The decisions are production's own: the version is asked of {@link
   * PlcVersionAvailability#isAvailable(UplcAst.Version, PlutusLanguage, int, PlutusRules)} and
   * every builtin of {@link BuiltinAvailability#isAvailable}, the two predicates the flat route
   * calls ({@code UplcFlatDecoder.decodeProgram}, the version check after {@code decodeVersion} and
   * {@code decodeBuiltinIndex}), with the same arguments. Only the walk over the term is test code,
   * because the flat route interleaves the check with decoding bytes and cannot be run on a term.
   * {@code NdcUplcGateTest} proves the walk equivalent to the flat route: every builtin and Plutus
   * Core version, in every language at every protocol version from 1 to 14, is accepted by this
   * gate exactly when {@link UplcFlatDecoder#decode(byte[], PlutusLanguage, int, PlutusRules)}
   * accepts the program encoded by {@link UplcFlatEncoder}.
   */
  static void gate(UplcAst.Program program, PlutusLanguage language, int protocolMajor) {
    if (!PlcVersionAvailability.isAvailable(
        program.version(), language, protocolMajor, PlutusRules.LEGACY_1_68)) {
      UplcAst.Version p = program.version();
      throw new NdcUplcCompare.GateFailure(
          "Plutus Core "
              + p.major()
              + "."
              + p.minor()
              + "."
              + p.patch()
              + " is not available in "
              + language
              + " at protocol version "
              + protocolMajor);
    }
    gateBuiltins(program.term(), language, protocolMajor);
  }

  private static void gateBuiltins(UplcAst.Term term, PlutusLanguage language, int protocolMajor) {
    java.util.ArrayDeque<UplcAst.Term> todo = new java.util.ArrayDeque<>();
    todo.push(term);
    while (!todo.isEmpty()) {
      switch (todo.pop()) {
        case UplcAst.Term.Builtin(var index) -> {
          UplcAst.BuiltinFunction b = UplcAst.BuiltinFunction.byIndex(index);
          if (!BuiltinAvailability.isAvailable(b, language, protocolMajor)) {
            throw new NdcUplcCompare.GateFailure(
                b + " is not available in " + language + " at protocol version " + protocolMajor);
          }
        }
        case UplcAst.Term.Lambda(var n, var body) -> todo.push(body);
        case UplcAst.Term.Apply(var f, var a) -> {
          todo.push(f);
          todo.push(a);
        }
        case UplcAst.Term.Delay(var body) -> todo.push(body);
        case UplcAst.Term.Force(var body) -> todo.push(body);
        case UplcAst.Term.Constr(var tag, var fields) -> fields.forEach(todo::push);
        case UplcAst.Term.Case(var s, var branches) -> {
          todo.push(s);
          branches.forEach(b -> todo.push(b.body()));
        }
        case UplcAst.Term.Variable x -> {}
        case UplcAst.Term.Constant x -> {}
        case UplcAst.Term.Error x -> {}
      }
    }
  }

  // ── the goldens ─────────────────────────────────────────────────────────

  /**
   * What the vector expects, from {@code <program>.expected} and {@code <program>.budget.expected},
   * as amaru's harness reads them. A vector amaru's {@code build.rs} overrides expects "out of
   * budget" whatever its golden says.
   */
  static Expected expected(Vector v) {
    String text = NdcUplcVectors.read(v.expectedFile()).strip();
    ExBudget shown = parseBudget(NdcUplcVectors.read(v.budgetFile()));
    if (v.overriddenToOutOfBudget()) {
      // amaru shows the unmodified budget golden next to the override and does not score it.
      return new Expected(NdcUplcCompare.OUT_OF_BUDGET, null, null, shown);
    }
    if (text.equals(NdcUplcCompare.PARSE_ERROR)
        || text.equals(NdcUplcCompare.EVALUATION_FAILURE)
        || text.equals(NdcUplcCompare.OUT_OF_BUDGET)) {
      return new Expected(text, null, null, null);
    }
    UplcAst.Term term = UplcParser.toDeBruijn(parseText(text)).term();
    if (shown == null) {
      throw new IllegalStateException("a success golden with no readable budget golden");
    }
    return new Expected(NdcUplcCompare.SUCCESS, term, shown, shown);
  }

  /**
   * System property that switches the runner to the strict textual reading: {@code
   * -Dndc.uplc.strictParse=true} parses with {@link UplcParser#parse(String, PlutusRules)} and the
   * rules of bean's pinned plutus ({@link PlutusRules#LEGACY_1_68}), which refuse a {@code value}
   * literal that is not in canonical form. Default (unset or any other value) is the canonicalising
   * {@link UplcParser#parse(String)}, the reading the vendored {@code 252301cb} corpus pins. Opt-in
   * only: the owner decides the default.
   */
  static final String STRICT_PARSE_PROPERTY = "ndc.uplc.strictParse";

  /** Whether {@link #STRICT_PARSE_PROPERTY} selects the strict reading in this JVM. */
  static boolean strictParse() {
    return Boolean.getBoolean(STRICT_PARSE_PROPERTY);
  }

  /** The textual parse both the program and the golden term go through. */
  static UplcAst.Program parseText(String text) {
    return strictParse() ? UplcParser.parse(text, PlutusRules.LEGACY_1_68) : UplcParser.parse(text);
  }

  private static ExBudget parseBudget(String text) {
    Matcher m = BUDGET.matcher(text);
    return m.find() ? new ExBudget(Long.parseLong(m.group(1)), Long.parseLong(m.group(2))) : null;
  }

  private static Object budgetObject(ExBudget b) {
    return b == null ? null : Map.of("cpu", b.cpu(), "mem", b.memory());
  }

  // ── scoring ─────────────────────────────────────────────────────────────

  /** Score a vector that gave outcome class {@code actual} (a term and budget for a success). */
  private static Row scored(
      Vector v,
      Expected expected,
      Object budgetExpected,
      String actual,
      UplcAst.Term actualTerm,
      ExBudget actualBudget,
      String detail) {
    boolean evalPassed;
    String evalActual = actual;
    String error = null;
    if (!expected.outcome().equals(actual)) {
      evalPassed = false;
      error =
          "expected "
              + expected.outcome()
              + ", got "
              + actual
              + (detail == null ? "" : " (" + clip(detail) + ")");
    } else if (actualTerm == null) {
      evalPassed = true; // the same failure class
    } else if (NdcUplcCompare.equal(expected.term(), actualTerm)) {
      evalPassed = true;
    } else {
      evalPassed = false;
      evalActual = "result mismatch";
      error =
          "mismatch: expected "
              + clip(ConformanceTest.formatTermResolved(expected.term()))
              + " got "
              + clip(ConformanceTest.formatTermResolved(actualTerm));
    }
    Dimension evaluation = new Dimension(expected.outcome(), evalActual, evalPassed);

    Dimension budget;
    if (expected.budget() == null) {
      // No scored budget: parse error, evaluation failure, out of budget. amaru's overridden
      // vectors show the budget golden unscored.
      budget = new Dimension(budgetExpected, null, null);
    } else if (actualBudget == null) {
      budget = new Dimension(budgetExpected, null, false);
    } else {
      budget =
          new Dimension(
              budgetExpected,
              Map.of("cpu", actualBudget.cpu(), "mem", actualBudget.memory()),
              actualBudget.equals(expected.budget()));
    }
    boolean passed = evaluation.passed() && (budget.passed() == null || budget.passed());
    if (!passed && error == null && Boolean.FALSE.equals(budget.passed())) {
      error = "budget differs from the golden";
    }
    return new Row(v, evaluation, budget, passed, error);
  }

  /** A diagnostic string of bounded length. */
  private static String clip(String s) {
    return s.length() <= 300 ? s : s.substring(0, 300) + "...(" + s.length() + " chars)";
  }

  private static Row runnerFailure(Vector v, Expected expected, String what) {
    Object e = expected == null ? null : expected.outcome();
    Object b = expected == null ? null : budgetObject(expected.budgetShown());
    boolean budgetScored = expected != null && expected.budget() != null;
    return new Row(
        v,
        new Dimension(e, "runner failure", false),
        new Dimension(b, null, budgetScored ? Boolean.FALSE : null),
        false,
        "runner: " + clip(what));
  }
}
