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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import org.junit.jupiter.api.Test;

/**
 * WS79 (WS77-REVIEW F6) — the CardanoDatabase digest-unavailable skip logs at WARNING, naming the
 * epoch, the decode failure's cause, and the remedy.
 *
 * <p>Before this fix the same event logged at DEBUG. The node's {@code System.Logger} backend
 * ({@code BeanConsoleLogger}) is a plain console logger: DEBUG is suppressed entirely unless {@code
 * -Dcardano.bean.log.debug=true}, and even then goes to stdout, while WARNING/ERROR write to {@code
 * System.err} (see {@code Regression_ws57_l2c_no_pin_logs_loudly}, this project's own idiom).
 * Redirecting {@code System.err} and asserting the content lands there is therefore the correct,
 * level-agnostic way to prove this moved from a suppressed/stdout level to a WARNING. WS77
 * (WS75-REVIEW F6) left this as one of three residual quiet sites for an explicit owner decision
 * ({@code reports/WS77.md}); WS79 makes it loud.
 */
final class Regression_ws79_cardanodatabase_digest_failure_is_loud {

  @Test
  void logsOnStderrWithTheEpochTheCauseAndTheRemedy() {
    RuntimeException cause =
        new IllegalStateException("chunk 0 is not folded (snapshot-bootstrapped store)");

    String log = stderrOf(() -> MithrilSignerLoop.logCardanoDatabaseDigestUnavailable(640L, cause));

    assertTrue(
        !log.isEmpty(),
        "a WARNING (or louder) reaches stderr; DEBUG is suppressed and INFO goes to stdout");
    assertTrue(log.contains("640"), "names the epoch:\n" + log);
    assertTrue(log.contains(cause.getMessage()), "names the decode failure's cause:\n" + log);
    assertTrue(log.contains("re-sync"), "names the remedy:\n" + log);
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
