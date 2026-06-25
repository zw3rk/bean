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
package com.zw3rk.bean.index.analytics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** JSONEachRow sinks used by the CNT/DEX exporter. */
final class JsonEachRowSinksTest {

  @TempDir Path dir;

  @Test
  void directorySinkPublishesJsonlAtomicallyOnClose() throws Exception {
    Path finalFile = dir.resolve("cnt_asset.jsonl");
    Path tmpFile = dir.resolve("cnt_asset.jsonl.tmp");

    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(dir)) {
      sink.accept("cnt_asset", "{\"network\":\"mainnet\"}");
      assertTrue(Files.exists(tmpFile), "rows are staged in the tmp file while writing");
      assertFalse(Files.exists(finalFile), "final file is not visible until close");
    }

    assertFalse(Files.exists(tmpFile), "tmp file is atomically moved away");
    assertEquals("{\"network\":\"mainnet\"}\n", Files.readString(finalFile));
  }
}
