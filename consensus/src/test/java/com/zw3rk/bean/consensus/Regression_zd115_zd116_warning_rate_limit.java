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

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** ZD115/ZD116 nit: peer-triggerable WARNING lines are rate-limited, with a suppressed count. */
class Regression_zd115_zd116_warning_rate_limit {

  private static final long GAP = 10_000_000_000L;

  @Test
  void onlyOneLinePerGapAndTheNextCarriesTheSuppressedCount() {
    RateLimitedLog gate = new RateLimitedLog(GAP);
    List<String> lines = new ArrayList<>();
    System.Logger sink =
        new System.Logger() {
          public String getName() {
            return "t";
          }

          public boolean isLoggable(Level level) {
            return true;
          }

          public void log(Level l, java.util.ResourceBundle b, String m, Throwable t) {
            lines.add(m);
          }

          public void log(Level l, java.util.ResourceBundle b, String f, Object... p) {
            lines.add(f);
          }
        };
    long t0 = System.nanoTime() + GAP;
    assertTrue(gate.warnAt(t0, sink, n -> "first +" + n));
    for (int i = 1; i <= 100; i++) {
      assertFalse(gate.warnAt(t0 + i * 1_000_000L, sink, n -> "burst +" + n));
    }
    assertEquals(List.of("first +0"), lines, "a burst inside the gap writes nothing");
    assertTrue(gate.warnAt(t0 + GAP, sink, n -> "second +" + n));
    assertEquals("second +100", lines.get(1));
  }
}
