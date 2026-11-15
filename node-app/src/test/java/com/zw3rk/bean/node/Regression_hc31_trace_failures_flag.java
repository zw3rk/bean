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
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.ledger.conway.Phase2Validator;
import org.junit.jupiter.api.Test;

/** HC31: {@code --plutus-trace-failures} is the CLI switch for the phase-2 failure trace log. */
final class Regression_hc31_trace_failures_flag {

  private static final String KEY = Phase2Validator.TRACE_FAILURES_PROPERTY;

  @Test
  void theFlagSetsTheProperty_andIsOffWithoutIt() {
    String prev = System.getProperty(KEY);
    try {
      System.clearProperty(KEY);
      NodeConfig.parse(new String[] {});
      assertNull(System.getProperty(KEY), "off by default");
      NodeConfig.parse(new String[] {"--plutus-trace-failures"});
      assertEquals("true", System.getProperty(KEY));
    } finally {
      if (prev == null) {
        System.clearProperty(KEY);
      } else {
        System.setProperty(KEY, prev);
      }
    }
  }
}
