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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.observability.trace.LocliTraceEmitter;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * A3: the shutdown hook's {@code Shutdown.Requesting} line matches the workbench healthcheck's
 * {@code last_shutdown_requesting} predicate (namespace plus {@code kind}) and carries the real
 * trigger as the reason at {@code Warning} severity.
 */
final class ServeStageShutdownLocliTest {

  @Test
  void shutdownRequestingMatchesTheHealthcheckPredicate() {
    StringBuilder sink = new StringBuilder();
    LocliTraceEmitter previous =
        LocliTraceHookup.setInstalledForTests(
            new LocliTraceEmitter(
                sink,
                () -> Instant.parse("2026-10-29T12:34:56.123456789Z"),
                "testhost",
                () -> "42"));
    try {
      ServeStage.emitShutdownRequesting("JVM shutdown hook");
      String line = sink.toString().trim();
      assertTrue(
          line.contains("\"ns\":\"Shutdown.Requesting\""), "namespace, got: " + line);
      assertTrue(
          line.contains("\"kind\":\"RequestingShutdown\""), "kind, got: " + line);
      assertTrue(
          line.contains("\"reason\":\"JVM shutdown hook\""), "real reason, got: " + line);
      assertTrue(line.contains("\"sev\":\"Warning\""), "severity, got: " + line);
      assertEquals(1, sink.toString().lines().count(), "one line, got: " + sink);
    } finally {
      LocliTraceHookup.clearInstalledForTests();
      if (previous != null) {
        LocliTraceHookup.setInstalledForTests(previous);
      }
    }
  }

  @Test
  void shutdownRequestingIsSilentWhenTheTraceIsOff() {
    LocliTraceHookup.clearInstalledForTests();
    // Must not throw with no emitter installed: the trace can never break shutdown.
    ServeStage.emitShutdownRequesting("JVM shutdown hook");
  }
}
