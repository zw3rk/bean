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
package com.zw3rk.bean.node.perf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.perf.LiveMetrics.Snapshot;
import com.zw3rk.bean.observability.Cdf;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;

/** Unit tests for the /metrics exporter + summary line (live-perf framework §8 C8). */
final class MetricsServerTest {

  private static Snapshot sample() {
    // noticed→adopted = {20ms, 40ms} → p50 30ms; fetched→adopted empty.
    return new Snapshot(
        5, 3, 100, Cdf.of(new long[] {20_000_000, 40_000_000}), Cdf.EMPTY, 10L * 1024 * 1024);
  }

  @Test
  void prometheusRenderingHasCountersAndQuantiles() {
    String text = MetricsServer.renderPrometheus(sample());
    assertTrue(text.contains("bean_blocks_adopted_total 3"), text);
    assertTrue(text.contains("bean_blocks_noticed_total 5"), text);
    assertTrue(text.contains("bean_last_adopted_slot 100"), text);
    assertTrue(text.contains("bean_noticed_to_adopted_ms{quantile=\"0.5\"} 30.000"), text);
    assertTrue(text.contains("bean_noticed_to_adopted_ms_count 2"), text);
    assertTrue(text.contains("# TYPE bean_noticed_to_adopted_ms summary"), text);
  }

  @Test
  void summaryLineIsCompactAndCorrect() {
    String line = MetricsServer.summaryLine(sample());
    assertTrue(line.contains("adopted=3"), line);
    assertTrue(line.contains("noticed=5"), line);
    assertTrue(line.contains("adopt_p50=30ms"), line);
    assertTrue(line.contains("slot=100"), line);
  }

  @Test
  void servesMetricsOverHttp() throws Exception {
    try (MetricsServer server = new MetricsServer(0, MetricsServerTest::sample);
        HttpClient client = HttpClient.newHttpClient()) {
      server.start();
      HttpResponse<String> resp =
          client.send(
              HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + "/metrics"))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(200, resp.statusCode());
      assertTrue(resp.body().contains("bean_blocks_adopted_total 3"), resp.body());
    }
  }

  @Test
  void returns500WhenRenderingFailsRatherThanHanging() throws Exception {
    // A snapshot supplier that throws must yield a 500 (and a completed/closed exchange), not a
    // dangling connection the scraper waits on until timeout.
    try (MetricsServer server =
            new MetricsServer(
                0,
                () -> {
                  throw new IllegalStateException("boom");
                });
        HttpClient client = HttpClient.newHttpClient()) {
      server.start();
      HttpResponse<String> resp =
          client.send(
              HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + "/metrics"))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(500, resp.statusCode());
    }
  }
}
