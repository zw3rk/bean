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
package com.zw3rk.bean.sentry.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Evidence-main output contract for local pending/filled order proof. */
final class PendingOrderEvidenceMainTest {

  @TempDir Path temp;

  @Test
  void capturesStreamFramesFromLocalSseSubscriber() throws Exception {
    Path out = temp.resolve("evidence");

    PendingOrderEvidenceMain.main(new String[] {"--out", out.toString()});

    Properties summary = loadProperties(out.resolve("summary.properties"));
    assertEquals("mainnet", summary.getProperty("network"));
    assertEquals("2", summary.getProperty("pending_order_posts"));
    assertEquals("local_sse", summary.getProperty("stream_source"));
    assertEquals("2", summary.getProperty("stream_frames"));
    assertEquals("true", summary.getProperty("pending_seen"));
    assertEquals("true", summary.getProperty("filled_seen"));

    List<String> posts =
        Files.readAllLines(out.resolve("pending-order-posts.jsonl"), StandardCharsets.UTF_8)
            .stream()
            .filter(line -> !line.isBlank())
            .toList();
    List<String> streamData =
        Files.readAllLines(out.resolve("stream-frames.txt"), StandardCharsets.UTF_8).stream()
            .filter(line -> line.startsWith("data: "))
            .map(line -> line.substring("data: ".length()))
            .toList();

    assertEquals(posts, streamData);
    assertEquals(
        2,
        countOccurrences(
            Files.readString(out.resolve("stream-frames.txt")), "event: pending_order"));
    assertTrue(streamData.get(0).contains("\"status\":\"pending\""));
    assertTrue(streamData.get(1).contains("\"status\":\"filled\""));
  }

  private static Properties loadProperties(Path file) throws IOException {
    Properties properties = new Properties();
    try (var in = Files.newInputStream(file)) {
      properties.load(in);
    }
    return properties;
  }

  private static int countOccurrences(String text, String needle) {
    int count = 0;
    int from = 0;
    while ((from = text.indexOf(needle, from)) >= 0) {
      count++;
      from += needle.length();
    }
    return count;
  }
}
