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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** M5: the KES wire-only count is exported as a Prometheus counter. */
final class Regression_m5_kes_wire_only_metric {

  /** (+) The section names the counter, types it, and prints the live count. */
  @Test
  void theSectionCarriesTheCounterAndItsCurrentValue() {
    String text = HeaderValidator.prometheus();
    assertTrue(text.contains("# TYPE bean_consensus_kes_wire_only_total counter\n"), text);
    assertTrue(
        text.contains("\nbean_consensus_kes_wire_only_total " + HeaderValidator.kesWireOnlyCount()),
        text);
  }

  /** (-) Every line is complete Prometheus text: HELP, TYPE, sample, ending in a newline. */
  @Test
  void theSectionIsCompleteLines() {
    String text = HeaderValidator.prometheus();
    assertTrue(text.startsWith("# HELP bean_consensus_kes_wire_only_total "), text);
    assertTrue(text.endsWith("\n"), text);
  }
}
