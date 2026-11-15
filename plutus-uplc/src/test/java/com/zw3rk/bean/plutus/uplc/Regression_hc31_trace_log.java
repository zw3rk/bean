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
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression HC31: upstream's {@code trace} emits its message after the builtin is charged ({@code
 * Default/Builtins.hs} d42f3e6897:1398-1399; {@code Cek/Internal.hs} :654-661) and Verbose
 * evaluation returns the log ({@code PlutusLedgerApi/Common/Eval.hs} :155-159). Bean validated the
 * message and dropped it: no consumer could see a log. A {@link CostModel} now carries an optional
 * trace log ({@link CostModel#collectTraces}); off by default, and never a cost or a verdict.
 *
 * <p>(-) did not exist before (no emitter); (+) budgets and verdicts are unchanged by collecting.
 */
final class Regression_hc31_trace_log {

  private static final String PROGRAM =
      "(program 1.1.0 [(force (builtin trace)) (con string \"first\")"
          + " [(force (builtin trace)) (con string \"second\") (con unit ())]])";

  private static final String FAILING =
      "(program 1.1.0 (force [(force (builtin trace)) (con string \"before\") (delay (error))]))";

  private static UplcAst.Term term(String program) {
    return UplcParser.toDeBruijn(UplcParser.parse(program)).term();
  }

  /** (-) Verbose evaluation records every message in evaluation order. */
  @Test
  void messagesAreCollectedInOrder() {
    List<String> log = new ArrayList<>();
    CostModel cost = new CostModel();
    cost.collectTraces(log);
    CekMachine.evaluateWithBudget(term(PROGRAM), cost);
    // The inner application is evaluated (as the argument) before the outer trace runs.
    assertEquals(List.of("second", "first"), log);
  }

  /** (-) A failing script's messages up to the failure are kept. */
  @Test
  void aFailingScriptKeepsItsMessages() {
    List<String> log = new ArrayList<>();
    CostModel cost = new CostModel();
    cost.collectTraces(log);
    assertThrows(RuntimeException.class, () -> CekMachine.evaluateWithBudget(term(FAILING), cost));
    // trace returns the delayed `error`, which fails when forced after the message was emitted.
    assertEquals(List.of("before"), log);
  }

  /** (+) Collecting changes no charge: the budget equals the Quiet run's. */
  @Test
  void collectingDoesNotChangeTheBudget() {
    CostModel quiet = new CostModel();
    CostModel verbose = new CostModel();
    verbose.collectTraces(new ArrayList<>());
    assertEquals(
        CekMachine.evaluateWithBudget(term(PROGRAM), quiet).budget(),
        CekMachine.evaluateWithBudget(term(PROGRAM), verbose).budget());
  }

  /** (+) By default nothing is collected and evaluation is the same. */
  @Test
  void quietByDefault() {
    CekMachine.EvalResult r = CekMachine.evaluateWithBudget(term(PROGRAM), new CostModel());
    assertEquals(UplcAst.Const.UnitValue.INSTANCE, ((CekMachine.CekValue.Con) r.value()).value());
  }
}
