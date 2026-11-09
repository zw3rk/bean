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
package com.zw3rk.bean.node.bench;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Locale;
import org.junit.jupiter.api.Test;

/**
 * The bench tools' command-line handling. ZD70: {@code --runs 0} gave a vacuously green summary.
 * ZD173: a trailing flag with no value was dropped silently. ZD174: {@code --validate monitor}
 * crashed under a Turkish locale. ZD175: an unknown-network corpus crashed on {@code
 * NetworkTarget.resolve}.
 */
final class Regression_zd70_173_174_175_bench_cli {

  @Test
  void zeroOrNegativeRunsAreRefusedAndOneIsAccepted() {
    assertThrows(IllegalArgumentException.class, () -> ReplayBenchmarkMain.parseRuns("0"));
    assertThrows(IllegalArgumentException.class, () -> ReplayBenchmarkMain.parseRuns("-3"));
    assertEquals(1, ReplayBenchmarkMain.parseRuns("1"));
    assertEquals(5, ReplayBenchmarkMain.parseRuns("5"));
  }

  @Test
  void aTrailingFlagWithoutAValueIsRefused() {
    assertThrows(
        IllegalArgumentException.class,
        () -> CliArgs.requirePairs(new String[] {"--snapshot", "s", "--runs"}));
    assertDoesNotThrow(() -> CliArgs.requirePairs(new String[] {"--snapshot", "s", "--runs", "2"}));
    assertDoesNotThrow(() -> CliArgs.requirePairs(new String[] {}));
  }

  @Test
  void validateParsesUnderATurkishLocale() {
    Locale saved = Locale.getDefault();
    try {
      Locale.setDefault(Locale.forLanguageTag("tr-TR"));
      assertEquals(
          ReplayBenchmarkMain.Validate.MONITOR, ReplayBenchmarkMain.parseValidate("monitor"));
      assertEquals(ReplayBenchmarkMain.Validate.NONE, ReplayBenchmarkMain.parseValidate("none"));
    } finally {
      Locale.setDefault(saved);
    }
  }

  @Test
  void anUnknownNetworkFallsBackToTheTestnetId() {
    assertEquals(1, ReplayBenchmarkMain.networkIdFor("mainnet"));
    assertEquals(0, ReplayBenchmarkMain.networkIdFor("preview"));
    assertEquals(0, ReplayBenchmarkMain.networkIdFor("synthetic-net"));
  }
}
