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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import org.junit.jupiter.api.Test;

/**
 * WS79 (WS77-REVIEW F6) — a turbo-residue catch-up abort logs at WARNING, naming which path
 * aborted, the cause, and the remedy.
 *
 * <p>Before this fix the same event logged at INFO. The node's {@code System.Logger} backend
 * ({@code BeanConsoleLogger}) routes INFO to stdout and only WARNING/ERROR to stderr (see {@code
 * Regression_ws57_l2c_no_pin_logs_loudly}, this project's own idiom for asserting a log level by
 * which stream it lands on). The abort itself stays benign by design — turbo is an optimisation,
 * never a boot dependency, so the follower always takes over and replays the residue normally — but
 * WS77 (WS75-REVIEW F6) flagged its INFO level as one of three residual quiet sites for an explicit
 * owner decision ({@code reports/WS77.md}); WS79 makes it loud.
 */
final class Regression_ws79_turbo_residue_abort_is_loud {

  @Test
  void singlePeerAbortLogsOnStderrWithTheCauseAndTheRemedy() {
    RuntimeException cause = new RuntimeException("peer reset the connection");
    String log = stderrOf(() -> TurboResidueBoot.logAbort("", cause));
    assertTrue(!log.isEmpty(), "a WARNING (or louder) reaches stderr; INFO goes to stdout");
    assertTrue(log.contains(cause.getMessage()), "names the cause:\n" + log);
    assertTrue(log.contains("no action needed"), "names the remedy:\n" + log);
  }

  @Test
  void multiPeerAbortLogsOnStderrNamingThePath() {
    RuntimeException cause = new RuntimeException("checkpoint write failed");
    String log = stderrOf(() -> TurboResidueBoot.logAbort("multi-peer ", cause));
    assertTrue(!log.isEmpty(), "a WARNING (or louder) reaches stderr; INFO goes to stdout");
    assertTrue(log.contains("multi-peer"), "names which path aborted:\n" + log);
    assertTrue(log.contains(cause.getMessage()), "names the cause:\n" + log);
  }

  private static String stderrOf(Runnable call) {
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    try {
      System.setErr(new PrintStream(err, true));
      call.run();
    } finally {
      System.setErr(saved);
    }
    return err.toString();
  }
}
