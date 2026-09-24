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
import com.zw3rk.bean.node.NodeConfig;
import com.zw3rk.bean.node.perf.LiveMetrics.Snapshot;
import com.zw3rk.bean.node.perf.MetricsServer.MempoolGauges;
import com.zw3rk.bean.observability.Cdf;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;

/**
 * O-PEERS — {@code /peers} must not inherit {@code --metrics-bind}.
 *
 * <p>{@code /peers} was registered on the same {@link java.net.http.HttpClient}-facing {@code
 * HttpServer} as {@code /metrics}, with no independent bind and no auth, while the off-box warning
 * named only {@code /metrics}. An operator who had already set {@code --metrics-bind <vSwitch
 * addr>} — which the 2026-08-17 catalogue instructs {@code bean-pool.nix} to do — therefore
 * published every peer id, connection age, per-peer RTT and candidate tip of a <em>block
 * producer</em>, unauthenticated, with no config change of their own.
 *
 * <p>That is the targeted-eclipse disclosure the design doc calls out, and the doc is explicit
 * about the posture: "the {@code /peers} context inherits {@code /metrics}' posture and must not be
 * given a weaker one … if the two ever need to differ, {@code /peers} is the one that gets the
 * stricter bind, not the looser" (lode/plan/remote-node-observability.md).
 *
 * <p>So the two are decoupled: an off-box bind serves {@code /metrics} and withholds {@code /peers}
 * unless the operator opts in separately with {@code --peers-expose}.
 */
final class Regression_o_peers_topology_is_not_published_off_box {

  private static final String PEERS_BODY =
      "{\"peers\":[{\"id\":\"outbound:1.2.3.4:3001\"}],\"candidates\":[]}";

  /**
   * (−) The off-box bind an operator already had: topology must NOT come with it.
   *
   * <p>Deliberately built through the SIX-argument constructor — the one every pre-fix call site
   * used — so this assertion is meaningful against the unfixed tree, where it returned 200 and the
   * peer id.
   */
  @Test
  void anOffBoxMetricsBindDoesNotAlsoPublishTheTopology() throws Exception {
    try (MetricsServer server =
            new MetricsServer(
                0,
                "0.0.0.0",
                Regression_o_peers_topology_is_not_published_off_box::sample,
                TxIngestActivity.shared(),
                () -> MempoolGauges.EMPTY,
                () -> PEERS_BODY);
        HttpClient client = HttpClient.newHttpClient()) {
      server.start();
      assertTrue(server.exposedOffBox(), "precondition: the bind is off-box");

      HttpResponse<String> peers = get(client, server, "/peers");
      assertEquals(403, peers.statusCode(), peers.body());
      assertFalse(
          peers.body().contains("1.2.3.4"), "no peer may leak in the refusal: " + peers.body());

      // The scrape itself is unaffected — this decouples the two, it does not disable metrics.
      HttpResponse<String> metrics = get(client, server, "/metrics");
      assertEquals(200, metrics.statusCode());
      assertTrue(metrics.body().contains("bean_blocks_adopted_total"), metrics.body());
    }
  }

  /** (−) And the posture is readable without HTTP, so the startup line can state it honestly. */
  @Test
  void theWithheldPostureIsReadable() throws Exception {
    try (MetricsServer server = offBox(false)) {
      assertTrue(server.exposedOffBox());
      assertFalse(server.peersServed(), "/peers must be withheld on an off-box bind");
    }
  }

  /** (+) The separate, deliberate opt-in publishes it — the operator asked for this one. */
  @Test
  void theSeparateOptInPublishesItDeliberately() throws Exception {
    try (MetricsServer server = offBox(true);
        HttpClient client = HttpClient.newHttpClient()) {
      server.start();
      assertTrue(server.peersServed(), "--peers-expose is the explicit opt-in");

      HttpResponse<String> peers = get(client, server, "/peers");
      assertEquals(200, peers.statusCode());
      assertTrue(peers.body().contains("outbound:1.2.3.4:3001"), peers.body());
    }
  }

  /** (+) Loopback is the tunnelled deployment the endpoint was built for: unchanged. */
  @Test
  void loopbackStillServesPeersWithNoOptIn() throws Exception {
    try (MetricsServer server =
            new MetricsServer(
                0,
                null,
                Regression_o_peers_topology_is_not_published_off_box::sample,
                TxIngestActivity.shared(),
                () -> MempoolGauges.EMPTY,
                () -> PEERS_BODY);
        HttpClient client = HttpClient.newHttpClient()) {
      server.start();
      assertFalse(server.exposedOffBox());
      assertTrue(server.peersServed());
      assertEquals(200, get(client, server, "/peers").statusCode());
    }
  }

  /** (+) The opt-in is a flag of its own, defaulting off, not a rider on {@code --metrics-bind}. */
  @Test
  void peersExposeIsItsOwnFlagAndDefaultsOff() {
    assertFalse(
        NodeConfig.parse(new String[] {"--metrics-bind", "20.0.0.21"}).peersExpose(),
        "moving /metrics off-box must not move /peers with it");
    assertTrue(NodeConfig.parse(new String[] {"--peers-expose"}).peersExpose());
  }

  // ---- harness -------------------------------------------------------------------------------

  private static MetricsServer offBox(boolean peersExpose) throws Exception {
    return new MetricsServer(
        0,
        "0.0.0.0",
        Regression_o_peers_topology_is_not_published_off_box::sample,
        TxIngestActivity.shared(),
        () -> MempoolGauges.EMPTY,
        () -> PEERS_BODY,
        peersExpose);
  }

  private static HttpResponse<String> get(HttpClient client, MetricsServer server, String path)
      throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + path)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private static Snapshot sample() {
    return new Snapshot(5, 3, 100, Cdf.EMPTY, Cdf.EMPTY, 10L * 1024 * 1024);
  }
}
