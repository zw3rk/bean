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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.CostModel;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import com.zw3rk.bean.plutus.uplc.PlutusRules;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression HC31 (consumer): with {@code -Dcardano.bean.plutus.traceFailures=true} (CLI {@code
 * --plutus-trace-failures}) a failed redeemer's explanation carries its trace log, re-run on the
 * plain interpreter; off (the default) it carries nothing and nothing is re-run.
 */
final class Regression_hc31_phase2_failure_trace {

  private static final String FAILING =
      "(program 1.1.0 [(lam x (force [(force (builtin trace)) (con string \"checked datum\")"
          + " (delay (error))])) (con unit ())])";

  private static final ExBudget HUGE = new ExBudget(10_000_000_000L, 14_000_000L);

  private static String explain(boolean on) {
    UplcAst.Program p = UplcParser.toDeBruijn(UplcParser.parse(FAILING));
    PlutusRules rules =
        Phase2Validator.plutusRules(com.zw3rk.bean.ledger.conway.LeiosPrototype.NONE);
    int pv = rules.protocolVersion(11);
    var params = new CekMachine.MachineParameters(rules, pv, p.version());
    String prev = System.getProperty(Phase2Validator.TRACE_FAILURES_PROPERTY);
    try {
      if (on) {
        System.setProperty(Phase2Validator.TRACE_FAILURES_PROPERTY, "true");
      } else {
        System.clearProperty(Phase2Validator.TRACE_FAILURES_PROPERTY);
      }
      return Phase2Validator.traceExplanation(p.term(), params, () -> new CostModel(HUGE));
    } finally {
      if (prev == null) {
        System.clearProperty(Phase2Validator.TRACE_FAILURES_PROPERTY);
      } else {
        System.setProperty(Phase2Validator.TRACE_FAILURES_PROPERTY, prev);
      }
    }
  }

  /** (-) On, the explanation carries the failed script's messages. */
  @Test
  void onTheExplanationCarriesTheTraceLog() {
    assertEquals(" [trace: checked datum]", explain(true));
  }

  /** (+) Off (the default), the explanation is unchanged. */
  @Test
  void offTheExplanationIsUnchanged() {
    assertEquals("", explain(false));
  }

  /** (+) The rendered log is bounded. */
  @Test
  void theRenderedLogIsBounded() {
    List<String> many = new ArrayList<>(Collections.nCopies(100, "m"));
    String r = Phase2Validator.renderTraceLog(many);
    assertTrue(r.endsWith("| ... (36 more)"), r);
    assertEquals("none", Phase2Validator.renderTraceLog(List.of()));
  }
}
