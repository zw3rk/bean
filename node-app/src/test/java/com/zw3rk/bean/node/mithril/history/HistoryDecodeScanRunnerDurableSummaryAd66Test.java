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
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * AD66: the scan summary uses the cursor's durable write (fsync file, atomic move, fsync dir).
 * Power loss cannot be simulated in a unit test; this pins the behaviour of the shared helper.
 */
final class HistoryDecodeScanRunnerDurableSummaryAd66Test {

  /** (+) the file is written, and a second write replaces it atomically leaving no temp file. */
  @Test
  void ad66DurableReplaceWritesAndReplaces(@TempDir Path dir) throws IOException {
    HistoryDecodeScanRunner.durableReplace(dir, "scan-summary.json", "{\"a\":1}\n");
    HistoryDecodeScanRunner.durableReplace(dir, "scan-summary.json", "{\"a\":2}\n");
    assertEquals("{\"a\":2}\n", Files.readString(dir.resolve("scan-summary.json"), StandardCharsets.UTF_8));
    assertFalse(Files.exists(dir.resolve("scan-summary.json.tmp")));
  }

  /** (-) a missing work directory fails loudly instead of being silently skipped. */
  @Test
  void ad66MissingDirectoryFails(@TempDir Path dir) {
    org.junit.jupiter.api.Assertions.assertThrows(
        IOException.class,
        () -> HistoryDecodeScanRunner.durableReplace(dir.resolve("nope"), "scan-summary.json", "x"));
  }
}
