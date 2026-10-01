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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * WS79 (WS77-REVIEW F6) — {@code RelayUpstreamClient.servedTipBlockNo} (the P3.2 egress heartbeat's
 * served-tip reader) logs at WARNING when the chain reader's {@code tip()} throws, naming the
 * cause, instead of returning {@code -1} silently.
 *
 * <p>This is heartbeat telemetry only — the relay serve path itself already fails loudly elsewhere
 * (egress status DOWN / reconnect) — so the behaviour (return {@code -1}) is unchanged; only the
 * silence is fixed. WS77 (WS75-REVIEW F6) flagged this as one of three residual quiet sites for an
 * explicit owner decision ({@code reports/WS77.md}). The node's {@code System.Logger} backend
 * routes WARNING/ERROR to {@code System.err} and everything else to {@code System.out} ({@code
 * Regression_ws57_l2c_no_pin_logs_loudly}, this project's own idiom for asserting a log level by
 * which stream it lands on).
 */
final class Regression_ws79_served_tip_failure_is_loud {

  @Test
  void logsOnStderrWithTheCauseAndStillReturnsMinusOne() {
    RuntimeException cause = new IllegalStateException("store is closed");
    ChainReader failing =
        new ChainReader() {
          @Override
          public Tip tip() {
            throw cause;
          }

          @Override
          public Optional<Point> findIntersect(List<Point> points) {
            return Optional.empty();
          }

          @Override
          public Optional<ServedHeader> nextHeader(Point cursor) {
            return Optional.empty();
          }

          @Override
          public Optional<byte[]> block(Point point) {
            return Optional.empty();
          }
        };

    long[] result = {Long.MIN_VALUE};
    String log = stderrOf(() -> result[0] = RelayUpstreamClient.servedTipBlockNo(failing));

    assertEquals(-1L, result[0], "the serve path is unaffected -- still -1 on failure");
    assertTrue(!log.isEmpty(), "a WARNING (or louder) reaches stderr, not silence");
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
