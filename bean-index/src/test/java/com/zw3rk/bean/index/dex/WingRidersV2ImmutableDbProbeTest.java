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
package com.zw3rk.bean.index.dex;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** Read-only operator diagnostic for WingRiders V2 settled-chain export RCA. */
final class WingRidersV2ImmutableDbProbeTest {

  @Test
  void probeKnownWingRidersFixtureBlocksInImmutableDb() throws Exception {
    String dbPath =
        firstNonBlank(
            System.getProperty("wingriders.probe.immutabledb"),
            System.getenv("WINGRIDERS_PROBE_IMMUTABLEDB"));
    assumeTrue(!dbPath.isEmpty(), "set -Dwingriders.probe.immutabledb=<immutable-db>");
    Path out =
        Path.of(
            firstNonBlank(
                System.getProperty("wingriders.probe.out"),
                System.getenv("WINGRIDERS_PROBE_OUT"),
                "build/reports/wingriders-v2-immutabledb-probe.txt"));
    if (out.getParent() != null) {
      Files.createDirectories(out.getParent());
    }

    String report = WingRidersV2ImmutableDbProbeMain.probe(Path.of(dbPath));
    Files.writeString(out, report);

    assertTrue(report.contains("[target add_liquidity_61d6]"), report);
    assertTrue(report.contains("[target withdraw_liquidity_1e39]"), report);
    assertTrue(report.contains("probe_mode=diagnostic_single_block"), report);
    assertTrue(report.contains("production_export_evidence=false"), report);
    assertTrue(report.contains("with_replay_index_wingriders_pool_rows="), report);
  }

  @Test
  void probeValidationRejectsMissingTargetTransaction() {
    String report =
        """
        probe_mode=diagnostic_single_block
        [target add_liquidity_61d6]
        with_replay_index_wingriders_pool_rows=1
        target_tx_present=false
        """;

    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () -> WingRidersV2ImmutableDbProbeMain.validateDiagnosticReport(report));

    assertTrue(ex.getMessage().contains("target transaction missing"), ex.getMessage());
  }

  @Test
  void probeValidationRejectsZeroWingRidersRows() {
    String report =
        """
        probe_mode=diagnostic_single_block
        [target add_liquidity_61d6]
        target_tx_present=true
        with_replay_index_wingriders_pool_rows=0
        """;

    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () -> WingRidersV2ImmutableDbProbeMain.validateDiagnosticReport(report));

    assertTrue(ex.getMessage().contains("zero pool rows"), ex.getMessage());
  }

  private static String firstNonBlank(String... values) {
    for (String value : values) {
      if (value != null && !value.isBlank()) {
        return value.trim();
      }
    }
    return "";
  }
}
