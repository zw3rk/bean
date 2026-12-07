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
package com.zw3rk.bean.testkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** AD176: a malformed TSV line is a diagnosed IllegalStateException naming the line. */
final class Regression_w3_j4_historical_fixture_line {

  // AD176 (+): a well-formed line parses, and the bundled resource still loads.
  @Test
  void wellFormedLineParses() {
    HistoricalEraFixtures.ChainTx t = HistoricalEraFixtures.parseLine("5\tn\tl\ts\t00ff\t0a");
    assertEquals(5, t.era());
    assertEquals("l", t.label());
    assertEquals(2, t.txId().length);
    assertFalse(HistoricalEraFixtures.chainTxs().isEmpty());
  }

  // AD176 (-): too few fields, a non-numeric era and bad hex all name the line.
  @Test
  void malformedLinesAreDiagnosed() {
    for (String bad : new String[] {"5\tn\tl", "x\tn\tl\ts\t00\t00", "5\tn\tl\ts\tzz\t00"}) {
      IllegalStateException e =
          assertThrows(IllegalStateException.class, () -> HistoricalEraFixtures.parseLine(bad));
      assertTrue(e.getMessage().contains(bad), e.getMessage());
    }
  }
}
