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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** S3a: the {@code --fetch-threads} flag and the temp-space bound that scales with it. */
final class MithrilHistoryBackfillMainFetchThreadsTest {

  private static final String[] BASE = {
    "--to-chunk", "9", "--work-dir", "/tmp/w", "--digests-file", "/tmp/d.json"
  };

  private static String[] with(String... extra) {
    String[] all = new String[BASE.length + extra.length];
    System.arraycopy(BASE, 0, all, 0, BASE.length);
    System.arraycopy(extra, 0, all, BASE.length, extra.length);
    return all;
  }

  @Test
  void defaultsToEightFetchThreads() {
    assertEquals(8, MithrilHistoryBackfillMain.parseArgs(BASE).fetchThreads());
  }

  @Test
  void oneMeansTheSequentialBehaviour() {
    assertEquals(
        1, MithrilHistoryBackfillMain.parseArgs(with("--fetch-threads", "1")).fetchThreads());
  }

  @Test
  void rejectsZeroNegativeAndNonNumeric() {
    for (String bad : new String[] {"0", "-3", "many", "65"}) {
      assertThrows(
          IllegalArgumentException.class,
          () -> MithrilHistoryBackfillMain.parseArgs(with("--fetch-threads", bad)),
          bad);
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> MithrilHistoryBackfillMain.parseArgs(with("--fetch-threads")));
  }

  @Test
  void theTemporaryRequirementScalesWithTheFetchSlots() {
    long one = HistoryBackfillRunner.requiredTempBytes();
    assertEquals(one, HistoryBackfillRunner.requiredTempBytes(1));
    assertEquals(8 * one, HistoryBackfillRunner.requiredTempBytes(8));
    assertTrue(HistoryBackfillRunner.requiredTempBytes(8) > one);
  }
}
