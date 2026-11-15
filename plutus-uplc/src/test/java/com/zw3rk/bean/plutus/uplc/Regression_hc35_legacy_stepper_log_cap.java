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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import org.junit.jupiter.api.Test;

/**
 * Regression HC35: a recording model's {@link PrefixTemplate.LogCapExceeded} is a recording abort,
 * not a script verdict — {@code CekMachine.rethrowBuiltin} passes it through so the caller falls
 * back. The single-step stepper ({@code CekMachine.step}, driven by the differential oracle) caught
 * it in {@code applyFunToArg}'s generic {@code RuntimeException} arm and turned it into a {@code
 * CekState.Error("Builtin addInteger failed: prefix log cap exceeded")} — a builtin failure.
 *
 * <p>(-) fails before the fix (some cap lands on the builtin charge and yields an Error state); (+)
 * holds on both.
 */
final class Regression_hc35_legacy_stepper_log_cap {

  private static final UplcAst.Term ADD =
      UplcParser.parse("(program 1.1.0 [(builtin addInteger) (con integer 1) (con integer 2)])")
          .term();

  /** Outcome of driving the stepper under a recording log of {@code cap} entries. */
  private enum Outcome {
    HALTED,
    LOG_CAP,
    ERROR_STATE
  }

  private static Outcome drive(int cap) {
    CostModel cost = new CostModel();
    cost.setChargeLog(new PrefixTemplate.ChargeLog(cap));
    var stack = new ArrayList<CekMachine.CekFrame>();
    CekMachine.CekState state =
        new CekMachine.CekState.Computing(ADD, CekMachine.CekEnvironment.EMPTY);
    try {
      while (true) {
        state = CekMachine.step(state, stack, cost, null);
        if (state instanceof CekMachine.CekState.Halted) {
          return Outcome.HALTED;
        }
        if (state instanceof CekMachine.CekState.Error) {
          return Outcome.ERROR_STATE;
        }
      }
    } catch (PrefixTemplate.LogCapExceeded e) {
      return Outcome.LOG_CAP;
    }
  }

  /** (-) No cap may surface as a builtin-failure Error state, wherever it trips. */
  @Test
  void logCapIsNeverABuiltinFailure() {
    boolean sawCap = false;
    for (int cap = 0; cap <= 16; cap++) {
      Outcome o = drive(cap);
      assertFalse(o == Outcome.ERROR_STATE, "cap " + cap + " surfaced as a builtin failure");
      sawCap |= o == Outcome.LOG_CAP;
    }
    assertTrue(sawCap, "the sweep must trip the cap at least once");
  }

  /** (+) A cap above the program's charge count evaluates to completion. */
  @Test
  void generousCapHalts() {
    assertTrue(drive(1_000) == Outcome.HALTED);
  }
}
