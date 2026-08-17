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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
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
  void perConnectionTxIngestIdleAgeIsExported() {
    // The 2026-08-05 early warning: the producer took ZERO transactions for 50.5 h and nothing on
    // the node reported it. Every live ingest session must appear, labelled by peer, so an operator
    // can alert on max(bean_txsub2_ingest_idle_seconds) instead of reading a post-mortem drop log.
    try (TxIngestActivity.Session wedged = TxIngestActivity.shared().open("in/20.0.0.11:3000")) {
      String text = MetricsServer.renderPrometheus(sample());
      assertTrue(text.contains("# TYPE bean_txsub2_ingest_idle_seconds gauge"), text);
      assertTrue(
          text.contains("bean_txsub2_ingest_idle_seconds{peer=\"in/20.0.0.11:3000\"}"), text);
      assertTrue(
          text.contains("bean_txsub2_ingest_offers_total{peer=\"in/20.0.0.11:3000\"} 0"), text);
      wedged.noteOffer(4);
      String fed = MetricsServer.renderPrometheus(sample());
      assertTrue(fed.contains("bean_txsub2_ingest_offers_total{peer=\"in/20.0.0.11:3000\"} 1"), fed);
      assertTrue(fed.contains("bean_txsub2_ingest_txids_total{peer=\"in/20.0.0.11:3000\"} 4"), fed);
    }
    // A closed session leaves no stale series behind.
    assertTrue(!MetricsServer.renderPrometheus(sample()).contains("in/20.0.0.11:3000"));
  }

  @Test
  void metricLabelsAreEscaped() {
    assertEquals("a\\\\b\\\"c", MetricsServer.escapeLabel("a\\b\"c"));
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

  @Test
  void bindsLoopbackByDefault() throws Exception {
    // A-MED-19: the endpoint is UNAUTHENTICATED producer telemetry (tip, adoption/propagation CDFs,
    // per-peer ingest liveness) and it used to be created with the WILDCARD-address
    // `new InetSocketAddress(port)` constructor — so --metrics-port published it on every interface
    // the host is on, while the startup line advertised `http://localhost:PORT/metrics`. The
    // default bind must be loopback, and the server must be able to say what it really bound.
    try (MetricsServer server = new MetricsServer(0, MetricsServerTest::sample)) {
      assertTrue(
          server.boundAddress().getAddress().isLoopbackAddress(),
          "default bind must be loopback, not the wildcard address: " + server.boundAddress());
      assertFalse(
          server.boundAddress().getAddress().isAnyLocalAddress(),
          "the wildcard address is exactly the defect: " + server.boundAddress());
      assertFalse(server.exposedOffBox(), "a loopback bind needs no firewall rule");
      assertTrue(server.endpoint().endsWith(":" + server.port()), server.endpoint());
    }
  }

  @Test
  void anExplicitBindHostIsTheOffBoxOptIn() throws Exception {
    // Exposing the endpoint stays possible — but only deliberately, and the server then reports the
    // REAL bind address so the startup line can state it (and warn) instead of saying "localhost".
    try (MetricsServer server = new MetricsServer(0, "0.0.0.0", MetricsServerTest::sample)) {
      assertTrue(
          server.boundAddress().getAddress().isAnyLocalAddress(),
          "an explicit 0.0.0.0 bind must be honoured: " + server.boundAddress());
      assertTrue(server.exposedOffBox(), "a non-loopback bind must announce that it is off-box");
      // The JDK may report the dual-stack wildcard as the IPv6 ANY address; either way the endpoint
      // names the real bind and the real port, and an IPv6 literal is bracketed for the URL.
      assertTrue(server.endpoint().endsWith(":" + server.port()), server.endpoint());
      assertFalse(server.endpoint().contains("localhost"), server.endpoint());
    }
  }

  @Test
  void aBlankBindHostFallsBackToLoopback() throws Exception {
    // An unset/blank BEAN_METRICS_BIND must never widen the bind (the `--peers ""` shape).
    try (MetricsServer server = new MetricsServer(0, "  ", MetricsServerTest::sample)) {
      assertTrue(
          server.boundAddress().getAddress().isLoopbackAddress(),
          "a blank bind host is 'unset', not 'all interfaces': " + server.boundAddress());
    }
  }

  @Test
  void loopbackBoundServerStillServesTheScraper() throws Exception {
    // (+) the safe default does not break local scraping — the deployed path is a scraper reaching
    // the endpoint over loopback (or an SSH/vSwitch forward), which still gets a 200.
    try (MetricsServer server = new MetricsServer(0, MetricsServerTest::sample);
        HttpClient client = HttpClient.newHttpClient()) {
      server.start();
      HttpResponse<String> resp =
          client.send(
              HttpRequest.newBuilder(URI.create("http://" + server.endpoint() + "/metrics"))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(200, resp.statusCode());
      assertTrue(resp.body().contains("bean_blocks_adopted_total 3"), resp.body());
    }
  }
}
