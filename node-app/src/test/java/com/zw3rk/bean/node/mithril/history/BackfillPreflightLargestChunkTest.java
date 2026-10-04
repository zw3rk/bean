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

import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * S2c: the temporary-filesystem pre-flight is sized on a documented worst-case chunk, not the
 * mainnet average, and its refusal says it is a floor.
 */
final class BackfillPreflightLargestChunkTest {

  @Test
  void theTemporaryRequirementCoversTheLargestChunkNotTheAverage() {
    assertTrue(
        HistoryBackfillRunner.requiredTempBytes() >= 128L * 1024 * 1024,
        "a busy Alonzo/Babbage chunk is several times the 25 MB average");
  }

  @Test
  void theRefusalSaysTheRequirementIsAFloorNotAGuarantee() {
    IOException e =
        assertThrows(
            IOException.class,
            () -> HistoryBackfillRunner.requireSpace(Path.of("/some/dir"), 10, 11, "temporary"));
    assertEquals(true, e.getMessage().contains("floor"), e.getMessage());
  }
}
