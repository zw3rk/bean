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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.perf.LiveMetrics.Snapshot;
import com.zw3rk.bean.observability.Cdf;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;

/**
 * Plan section 10 item 3: an additive, late-bound registration of extra Prometheus text on {@code
 * /metrics} (the Mithril signer starts after the metrics server). Nothing registered renders the
 * exposition unchanged; a failing section never breaks the scrape.
 */
final class MetricsSectionsTest {

  private static final Snapshot SAMPLE =
      new Snapshot(1, 1, 1, Cdf.of(new long[] {1}), Cdf.EMPTY, 1024L);

  private static String scrape(MetricsServer server) throws Exception {
    HttpResponse<String> r =
        HttpClient.newHttpClient()
            .send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/metrics"))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
    assertTrue(r.statusCode() == 200, "status " + r.statusCode());
    return r.body();
  }

  @Test
  void aRegisteredSectionIsServedAfterTheBuiltInMetricsAndRemovedOnClose() throws Exception {
    try (MetricsServer server = new MetricsServer(0, null, () -> SAMPLE)) {
      server.start();
      assertFalse(scrape(server).contains("bean_extra_probe"));
      try (AutoCloseable reg =
          MetricsSections.shared().register("probe", () -> "bean_extra_probe 7\n")) {
        String text = scrape(server);
        assertTrue(text.contains("bean_blocks_adopted_total"), "built-in series stay");
        assertTrue(text.contains("bean_extra_probe 7"), text);
      }
      assertFalse(scrape(server).contains("bean_extra_probe"), "close unregisters");
    }
  }

  @Test
  void aThrowingSectionDoesNotBreakTheScrapeOrTheOthers() throws Exception {
    try (MetricsServer server = new MetricsServer(0, null, () -> SAMPLE);
        AutoCloseable bad =
            MetricsSections.shared()
                .register(
                    "bad",
                    () -> {
                      throw new IllegalStateException("boom");
                    });
        AutoCloseable good = MetricsSections.shared().register("good", () -> "bean_extra_ok 1\n")) {
      server.start();
      String text = scrape(server);
      assertTrue(text.contains("bean_extra_ok 1"), text);
      assertTrue(text.contains("bean_blocks_adopted_total"), text);
    }
  }
}
