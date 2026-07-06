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
package com.zw3rk.bean.index.anchor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link JsonlAnchorSink} appends one JSON object per archive row, durable on flush. */
final class JsonlAnchorSinkTest {

  private static MetadataArchive.ArchiveRow row(String kind) {
    return new MetadataArchive.ArchiveRow(
        "preview",
        kind,
        "subj",
        "https://x",
        "abc123",
        "raw/preview/meta/abc123",
        "OK",
        "NONE",
        200,
        "https://x",
        "",
        "",
        "",
        1L,
        1L,
        1L);
  }

  @Test
  void appendsRowsAsJsonLines(@TempDir Path dir) throws IOException {
    Path file = dir.resolve("metadata_anchor.jsonl");
    try (JsonlAnchorSink sink = new JsonlAnchorSink(file)) {
      sink.accept(row("pool"));
      sink.accept(row("drep"));
      sink.flush();
    }
    List<String> lines = Files.readAllLines(file);
    assertEquals(2, lines.size(), "one line per row");
    assertTrue(lines.get(0).contains("\"anchor_kind\":\"pool\""));
    assertTrue(lines.get(1).contains("\"anchor_kind\":\"drep\""));
  }
}
