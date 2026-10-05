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
package com.zw3rk.bean.node.mithril.history;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** S2e: {@code --aggregator} names the aggregator that certifies the digest list. */
final class MithrilHistoryBackfillMainAggregatorArgTest {

  private static final String[] BASE = {
    "--to-chunk", "1", "--work-dir", "/tmp/w", "--digests-file", "/tmp/d"
  };

  @Test
  void theAggregatorDefaultsToTheNetworkOnesAndCanBeOverridden() {
    assertNull(MithrilHistoryBackfillMain.parseArgs(BASE).aggregator());
    String[] withFlag = java.util.Arrays.copyOf(BASE, BASE.length + 2);
    withFlag[BASE.length] = "--aggregator";
    withFlag[BASE.length + 1] = "http://127.0.0.1:1/aggregator";
    assertEquals(
        "http://127.0.0.1:1/aggregator",
        MithrilHistoryBackfillMain.parseArgs(withFlag).aggregator());
  }

  @Test
  void aTrailingAggregatorFlagWithoutAValueIsAnIllegalArgument() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> MithrilHistoryBackfillMain.parseArgs(new String[] {"--aggregator"}));
    assertEquals("--aggregator requires a value", e.getMessage());
  }
}
