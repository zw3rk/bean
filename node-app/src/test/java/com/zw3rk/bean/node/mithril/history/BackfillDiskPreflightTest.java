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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * The disk pre-flight sizes for what the tool holds at once: one archive's extraction on the
 * temporary filesystem plus the small stores on the work filesystem. It must not scale with the
 * number of chunks in the span (the round-2f finding: the full 9,233-chunk span asked for about 349
 * GB although one archive is held at a time).
 */
final class BackfillDiskPreflightTest {

  @Test
  void theTemporaryRequirementIsOneArchiveNotTheWholeSpan() {
    long one = HistoryBackfillRunner.requiredTempBytes();
    assertEquals(true, one > 0 && one < 200L * 1024 * 1024, "one archive, was " + one);
  }

  @Test
  void aTooSmallFilesystemIsRefusedAndNamesTheDirectory() {
    IOException e =
        assertThrows(
            IOException.class,
            () -> HistoryBackfillRunner.requireSpace(Path.of("/some/dir"), 10, 11, "temp"));
    assertEquals(true, e.getMessage().contains("/some/dir"), e.getMessage());
  }

  @Test
  void anExactlySufficientFilesystemPasses() {
    assertDoesNotThrow(() -> HistoryBackfillRunner.requireSpace(Path.of("/d"), 11, 11, "temp"));
  }
}
