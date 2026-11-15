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

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxAdmission;
import com.zw3rk.bean.network.protocols.keepalive.RttTracker;
import com.zw3rk.bean.node.BlockValidator;
import com.zw3rk.bean.node.localclient.LedgerHandleTxApplier;
import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.node.ConsumerRegistry;
import com.zw3rk.bean.node.MempoolTxs;
import com.zw3rk.bean.node.perf.LiveMetrics.Snapshot;
import com.zw3rk.bean.node.perf.MetricsServer.MempoolGauges;
import com.zw3rk.bean.observability.Cdf;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** Unit tests for the /metrics exporter + summary line (live-perf framework §8 C8). */
final class MetricsServerTest {

  private static Snapshot sample() {
    // noticed→adopted = {20ms, 40ms} → p50 30ms; fetched→adopted empty.
    return new Snapshot(
        5, 3, 100, Cdf.of(new long[] {20_000_000, 40_000_000}), Cdf.EMPTY, 10L * 1024 * 1024);
  }

  @Test
  void prometheusRenderingHasLockFreeMempoolGauges() {
    String text =
        MetricsServer.renderPrometheus(
            sample(), new TxIngestActivity(System::nanoTime), new MempoolGauges(2, 350));
    assertTrue(text.contains("bean_mempool_txs 2"), text);
    assertTrue(text.contains("bean_mempool_bytes 350"), text);
    assertTrue(text.contains("# TYPE bean_mempool_txs gauge"), text);
    assertFalse(text.contains("bean_mempool_txs{"), text);
  }

  @Test
  void mempoolGaugesSumServedViewSizesNotByteSize() {
    // Production uses Mempool.Tx.size() on servedView(), never synchronized byteSize(). HC29:
    // a held tx carries its bytes, so its size is its standalone CBOR length.
    Mempool.Tx small = MempoolTxs.of(MempoolTxs.minimal(1));
    Mempool.Tx large = MempoolTxs.of(MempoolTxs.minimal(1_000_000_000L));
    assertEquals(
        small.standaloneCbor().orElseThrow().length + large.standaloneCbor().orElseThrow().length,
        small.size() + large.size());
    assertEquals(0, MempoolGauges.of(null).txs());
    assertEquals(0, MempoolGauges.of(null).bytes());
  }

  @Test
  void phase2RefusalCountersAreLiveMetrics() {
    String text = MetricsServer.renderPrometheus(sample());
    assertTrue(
        text.contains(
            "bean_phase2_eb_refusals_total " + LedgerHandleTxApplier.phase2RefusalCount()),
        text);
    assertTrue(
        text.contains(
            "bean_phase2_mempool_refusals_total " + DijkstraTxAdmission.phase2RefusalCount()),
        text);
    assertTrue(
        text.contains(
            "bean_phase2_block_conway_refusals_total " + BlockValidator.conwayPhase2RefusalCount()),
        text);
    assertTrue(
        text.contains(
            "bean_phase2_block_dijkstra_refusals_total "
                + BlockValidator.dijkstraPhase2RefusalCount()),
        text);
    assertTrue(text.contains("# TYPE bean_phase2_eb_refusals_total counter"), text);
    assertTrue(text.contains("# TYPE bean_phase2_mempool_refusals_total counter"), text);
  }

  @Test
  void prometheusRenderingHasCountersAndQuantiles() {
    String text = MetricsServer.renderPrometheus(sample());
    assertTrue(text.contains("bean_mempool_txs 0"), text);
    assertTrue(text.contains("bean_mempool_bytes 0"), text);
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
      assertTrue(
          fed.contains("bean_txsub2_ingest_offers_total{peer=\"in/20.0.0.11:3000\"} 1"), fed);
      assertTrue(fed.contains("bean_txsub2_ingest_txids_total{peer=\"in/20.0.0.11:3000\"} 4"), fed);
    }
    // A closed session leaves no stale series behind.
    assertTrue(!MetricsServer.renderPrometheus(sample()).contains("in/20.0.0.11:3000"));
  }

  /**
   * BEAN-ADR-20260817-09 (negative). A dead ingest subsystem must report a value, not disappear.
   * {@code TxSubmission2Server.run} deregisters its session on EVERY exit path, including the two
   * silent ones, so with the family rendered only when the registry is non-empty, total ingest
   * death produced no series at all — {@code max(bean_txsub2_ingest_idle_seconds)} is then "no
   * data", the dashboard reads clean, and no alert can fire. Absence must never be the encoding of
   * failure.
   */
  @Test
  void deadIngestReportsZeroSessionsRatherThanVanishingFromTheExposition() {
    // No session open: exactly the state a wedged-then-collapsed producer is in.
    String text = MetricsServer.renderPrometheus(sample());
    assertTrue(text.contains("# TYPE bean_txsub2_ingest_sessions gauge"), text);
    assertTrue(text.contains("bean_txsub2_ingest_sessions "), text);
    assertTrue(text.contains("# TYPE bean_txsub2_ingest_sessions_closed_total counter"), text);
    assertTrue(text.contains("# TYPE bean_txsub2_ingest_offers_all_total counter"), text);
    assertTrue(text.contains("# TYPE bean_txsub2_ingest_txids_all_total counter"), text);
    // The per-peer family is declared present-and-empty, not silently omitted.
    assertTrue(text.contains("# TYPE bean_txsub2_ingest_idle_seconds gauge"), text);
  }

  /**
   * BEAN-ADR-20260817-22 (negative). Once sessions are labelled by something stable across a
   * redial, two connections from one peer share a label — and one line per session would then put a
   * DUPLICATE label set in a single scrape, which Prometheus rejects outright. They must aggregate
   * to one series carrying the worst idle age and the summed counters.
   */
  @Test
  void severalSessionsSharingALabelCollapseIntoOneSeries() {
    try (TxIngestActivity.Session first = TxIngestActivity.shared().open("inbound:/20.0.0.77");
        TxIngestActivity.Session second = TxIngestActivity.shared().open("inbound:/20.0.0.77")) {
      first.noteOffer(3);
      second.noteOffer(5);
      String text = MetricsServer.renderPrometheus(sample());
      assertEquals(
          1,
          occurrences(text, "bean_txsub2_ingest_idle_seconds{peer=\"inbound:/20.0.0.77\"}"),
          text);
      assertTrue(
          text.contains("bean_txsub2_ingest_offers_total{peer=\"inbound:/20.0.0.77\"} 2"), text);
      assertTrue(
          text.contains("bean_txsub2_ingest_txids_total{peer=\"inbound:/20.0.0.77\"} 8"), text);
    }
  }

  /**
   * BEAN-ADR-20260817-09, over a private registry so the values are exact. The state after a wedge
   * has been recovered by collapsing the bearer — no live session, but work and a termination in
   * the past — must render as numbers an alert can evaluate, not as an empty query result.
   */
  @Test
  void aRecoveredWedgeRendersAsNumbersNotAsAnAbsentFamily() {
    TxIngestActivity ingest = new TxIngestActivity(System::nanoTime);
    TxIngestActivity.Session session =
        ingest.open("inbound:/20.0.0.11:51234", "inbound:/20.0.0.11");
    session.noteOffer(4);
    session.close();

    String text = MetricsServer.renderPrometheus(sample(), ingest);
    assertTrue(text.contains("\nbean_txsub2_ingest_sessions 0\n"), text);
    assertTrue(text.contains("\nbean_txsub2_ingest_sessions_closed_total 1\n"), text);
    assertTrue(text.contains("\nbean_txsub2_ingest_offers_all_total 1\n"), text);
    assertTrue(text.contains("\nbean_txsub2_ingest_txids_all_total 4\n"), text);
    // No stale per-peer series for a session that is gone.
    assertTrue(!text.contains("{peer=\"inbound:/20.0.0.11\"}"), text);
  }

  /**
   * The healthy path (positive). A live, fed session still exports its per-peer idle age and
   * counters — under its stable label — and the aggregates agree with it.
   */
  @Test
  void healthyIngestStillExportsPerPeerDetailUnderItsStableLabel() {
    TxIngestActivity ingest = new TxIngestActivity(System::nanoTime);
    try (TxIngestActivity.Session session =
        ingest.open("inbound:/20.0.0.11:51234", "inbound:/20.0.0.11")) {
      session.noteOffer(7);
      String text = MetricsServer.renderPrometheus(sample(), ingest);
      assertTrue(text.contains("\nbean_txsub2_ingest_sessions 1\n"), text);
      assertTrue(text.contains("\nbean_txsub2_ingest_sessions_closed_total 0\n"), text);
      assertTrue(text.contains("\nbean_txsub2_ingest_offers_all_total 1\n"), text);
      assertTrue(text.contains("\nbean_txsub2_ingest_txids_all_total 7\n"), text);
      assertTrue(
          text.contains("bean_txsub2_ingest_idle_seconds{peer=\"inbound:/20.0.0.11\"} 0"), text);
      assertTrue(
          text.contains("bean_txsub2_ingest_offers_total{peer=\"inbound:/20.0.0.11\"} 1"), text);
      assertTrue(
          text.contains("bean_txsub2_ingest_txids_total{peer=\"inbound:/20.0.0.11\"} 7"), text);
    }
  }

  private static int occurrences(String haystack, String needle) {
    int n = 0;
    for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) {
      n++;
    }
    return n;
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
  void servesFromAnExplicitTxIngestRegistryNotShared() throws Exception {
    // A2.1 of the de-static plan: the canonical constructor gains an explicit TxIngestActivity
    // parameter, so a caller (this test, or in production a future multi-registry composition
    // root) can wire a private registry instead of always reading TxIngestActivity.shared(). A
    // session opened only on the PRIVATE registry must appear; a session opened only on shared()
    // must not leak into a server wired to the private one.
    TxIngestActivity privateRegistry = new TxIngestActivity(System::nanoTime);
    try (TxIngestActivity.Session privateSession = privateRegistry.open("private-peer-a2-1");
        TxIngestActivity.Session sharedSession =
            TxIngestActivity.shared().open("shared-peer-a2-1");
        MetricsServer server =
            new MetricsServer(0, null, MetricsServerTest::sample, privateRegistry);
        HttpClient client = HttpClient.newHttpClient()) {
      server.start();
      HttpResponse<String> resp =
          client.send(
              HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + "/metrics"))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(200, resp.statusCode());
      assertTrue(
          resp.body().contains("bean_txsub2_ingest_idle_seconds{peer=\"private-peer-a2-1\"}"),
          resp.body());
      assertFalse(
          resp.body().contains("shared-peer-a2-1"),
          "a server wired to a private registry must not render shared()'s sessions: "
              + resp.body());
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

  @Test
  void servesPeersJsonOnTheSameLoopbackServer() throws Exception {
    try (MetricsServer server =
            new MetricsServer(
                0,
                null,
                MetricsServerTest::sample,
                TxIngestActivity.shared(),
                () -> new MempoolGauges(1, 8),
                () -> "{\"peers\":[{\"id\":\"outbound:1.2.3.4:3001\"}],\"candidates\":[]}");
        HttpClient client = HttpClient.newHttpClient()) {
      server.start();
      HttpResponse<String> peers =
          client.send(
              HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + "/peers"))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(200, peers.statusCode());
      assertTrue(peers.body().contains("outbound:1.2.3.4:3001"), peers.body());
      HttpResponse<String> metrics =
          client.send(
              HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + "/metrics"))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertTrue(metrics.body().contains("bean_mempool_txs 1"), metrics.body());
      assertTrue(metrics.body().contains("bean_mempool_bytes 8"), metrics.body());
    }
  }

  @Test
  void peersRenderThrowReturns500AndCloses() throws Exception {
    try (MetricsServer server =
            new MetricsServer(
                0,
                null,
                MetricsServerTest::sample,
                TxIngestActivity.shared(),
                () -> MempoolGauges.EMPTY,
                () -> {
                  throw new IllegalStateException("boom");
                });
        HttpClient client = HttpClient.newHttpClient()) {
      server.start();
      HttpResponse<String> resp =
          client.send(
              HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + "/peers"))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(500, resp.statusCode());
    }
  }

  @Test
  void peersJsonJoinsConsumerRegistryAndRttWithoutPerConnectionPrometheusLabels() {
    ConsumerRegistry registry = new ConsumerRegistry();
    registry.register("outbound:9.9.9.9:3001");
    RttTracker rtt = new RttTracker();
    rtt.record("9.9.9.9:3001", Duration.ofMillis(12));
    String json = PeersJson.render(registry, rtt, new TxIngestActivity(System::nanoTime), null);
    assertTrue(json.contains("\"id\":\"outbound:9.9.9.9:3001\""), json);
    assertTrue(json.contains("\"dir\":\"out\""), json);
    assertTrue(json.contains("\"rttEwmaMillis\":"), json);
    assertTrue(json.contains("\"candidates\":[]"), json);
  }
}
