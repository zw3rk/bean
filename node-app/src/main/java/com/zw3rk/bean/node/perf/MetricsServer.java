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

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.node.perf.LiveMetrics.Snapshot;
import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.observability.Cdf;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * Exposes {@link LiveMetrics} over a dependency-free {@code /metrics} endpoint in Prometheus text
 * format, using only the JDK's {@link HttpServer} (lode/plan/live-performance-framework.md §4 — "no
 * new runtime dependency"). Also renders the one-line operator summary that replaces the per-block
 * {@code printf} on the follow path.
 *
 * <p>{@link #renderPrometheus} and {@link #summaryLine} are pure (unit-testable); the server is a
 * thin wrapper that calls a {@code Supplier<Snapshot>} per scrape.
 */
public final class MetricsServer implements AutoCloseable {

  private final HttpServer server;

  public MetricsServer(int port, Supplier<Snapshot> snapshot) throws IOException {
    server = HttpServer.create(new InetSocketAddress(port), 0);
    server.createContext(
        "/metrics",
        exchange -> {
          // Always complete + close the exchange. If the snapshot/render ever throws, send a 500
          // (best-effort) rather than abandoning the connection open — else a scraper blocks until
          // its own timeout on every scrape.
          try {
            byte[] body = renderPrometheus(snapshot.get()).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain; version=0.0.4");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
              os.write(body);
            }
          } catch (RuntimeException renderFailed) {
            try {
              byte[] err =
                  ("# bean metrics error: " + renderFailed).getBytes(StandardCharsets.UTF_8);
              exchange.sendResponseHeaders(500, err.length);
              try (OutputStream os = exchange.getResponseBody()) {
                os.write(err);
              }
            } catch (IOException | RuntimeException ignored) {
              // headers may already be sent; the finally close() still frees the exchange
            }
          } finally {
            exchange.close();
          }
        });
    server.setExecutor(null); // a small default executor is fine for scrape traffic
  }

  /** The bound port (useful when constructed with port 0). */
  public int port() {
    return server.getAddress().getPort();
  }

  public void start() {
    server.start();
  }

  @Override
  public void close() {
    server.stop(0);
  }

  /** Render a snapshot as Prometheus exposition text (latency summaries in milliseconds). */
  public static String renderPrometheus(Snapshot s) {
    return renderPrometheus(s, TxIngestActivity.shared());
  }

  /**
   * As above, reading tx-ingest from an explicit registry — the test seam. Production uses the
   * one-argument form, which reads {@link TxIngestActivity#shared()}, so no call site needs wiring.
   */
  static String renderPrometheus(Snapshot s, TxIngestActivity ingest) {
    StringBuilder b = new StringBuilder(1024);
    counter(b, "bean_blocks_noticed_total", "Block headers noticed (cumulative)", s.noticedCount());
    counter(b, "bean_blocks_adopted_total", "Blocks adopted (cumulative)", s.adoptedCount());
    gauge(
        b,
        "bean_last_adopted_slot",
        "Slot of the most recently adopted block",
        s.lastAdoptedSlot());
    summaryMs(b, "bean_noticed_to_adopted_ms", "Noticed→Adopted latency", s.noticedToAdoptedNs());
    summaryMs(b, "bean_fetched_to_adopted_ms", "Fetched→Adopted latency", s.fetchedToAdoptedNs());
    gauge(b, "bean_heap_used_bytes", "JVM heap in use", s.heapUsedBytes());
    txIngest(b, ingest);
    return b.toString();
  }

  /**
   * Per-connection TxSubmission2 <b>ingest</b> ({@code tx.r}) liveness, labelled by peer. This is
   * the early warning the 2026-08-05 incident asked for: the producer took ZERO transactions for
   * 50.5 h because every peer's ingest responder was parked, and nothing on the node said so. An
   * idle age climbing without bound on one peer while the others stay near zero IS the wedge; alert
   * on {@code max(bean_txsub2_ingest_idle_seconds)}.
   *
   * <p><b>Every family here is emitted unconditionally</b>, including with no session live at all
   * (BEAN-ADR-20260817-09). A registry-derived metric rendered only when the registry is non-empty
   * disappears at exactly the moment the subsystem it watches dies: a responder that dies
   * deregisters itself on every exit path of {@code TxSubmission2Server.run}, including the two
   * silent ones, so total ingest death used to produce no series at all. {@code max(...)} over no
   * series is <em>no data</em>, not a high value — the dashboard reads clean and no alert can fire.
   * The alertable statements are therefore {@code bean_txsub2_ingest_sessions == 0} (ingest is
   * gone), {@code rate(bean_txsub2_ingest_sessions_closed_total) > 0} with a flat session count
   * (ingest is churning — each redial presents a fresh session whose own counters restart at zero,
   * which is why no per-session series can show this), and {@code
   * rate(bean_txsub2_ingest_offers_all_total) == 0} (ingest is delivering nothing, stated positively
   * rather than as an empty query).
   */
  private static void txIngest(StringBuilder b, TxIngestActivity ingest) {
    TxIngestActivity.Totals totals = ingest.totals();
    gauge(
        b,
        "bean_txsub2_ingest_sessions",
        "Live TxSubmission2 ingest sessions (0 means ingest is dead, not absent)",
        totals.liveSessions());
    counter(
        b,
        "bean_txsub2_ingest_sessions_closed_total",
        "TxSubmission2 ingest sessions terminated (cumulative; a rising rate is bearer churn)",
        totals.closedSessions());
    counter(
        b,
        "bean_txsub2_ingest_offers_all_total",
        "TxSubmission2 requests answered across all sessions, terminated ones included",
        totals.offers());
    counter(
        b,
        "bean_txsub2_ingest_txids_all_total",
        "Transaction ids advertised to us across all sessions, terminated ones included",
        totals.txIds());

    List<TxIngestActivity.Sample> samples = ingest.samples();
    b.append("# HELP bean_txsub2_ingest_idle_seconds ")
        .append("Seconds since this peer last answered our TxSubmission2 request\n");
    b.append("# TYPE bean_txsub2_ingest_idle_seconds gauge\n");
    for (TxIngestActivity.Sample s : samples) {
      labelled(b, "bean_txsub2_ingest_idle_seconds", s.peer(), s.idleMillis() / 1000L);
    }
    b.append("# HELP bean_txsub2_ingest_offers_total ")
        .append("TxSubmission2 requests this peer has answered (cumulative)\n");
    b.append("# TYPE bean_txsub2_ingest_offers_total counter\n");
    for (TxIngestActivity.Sample s : samples) {
      labelled(b, "bean_txsub2_ingest_offers_total", s.peer(), s.offers());
    }
    b.append("# HELP bean_txsub2_ingest_txids_total ")
        .append("Transaction ids this peer has advertised to us (cumulative)\n");
    b.append("# TYPE bean_txsub2_ingest_txids_total counter\n");
    for (TxIngestActivity.Sample s : samples) {
      labelled(b, "bean_txsub2_ingest_txids_total", s.peer(), s.txIds());
    }
  }

  private static void labelled(StringBuilder b, String name, String peer, long v) {
    b.append(name).append("{peer=\"").append(escapeLabel(peer)).append("\"} ").append(v).append('\n');
  }

  /** Prometheus label values escape backslash, double quote and newline — and nothing else. */
  static String escapeLabel(String value) {
    return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
  }

  /** A compact single-line operator summary (replaces the per-block printf). */
  public static String summaryLine(Snapshot s) {
    return String.format(
        Locale.ROOT,
        "🫘 perf: adopted=%d noticed=%d adopt_p50=%.0fms adopt_p99=%.0fms heap=%dMiB slot=%d",
        s.adoptedCount(),
        s.noticedCount(),
        s.noticedToAdoptedNs().p50() / 1_000_000.0,
        s.noticedToAdoptedNs().p99() / 1_000_000.0,
        s.heapUsedBytes() / (1024 * 1024),
        s.lastAdoptedSlot());
  }

  private static void counter(StringBuilder b, String name, String help, long v) {
    b.append("# HELP ").append(name).append(' ').append(help).append('\n');
    b.append("# TYPE ").append(name).append(" counter\n");
    b.append(name).append(' ').append(v).append('\n');
  }

  private static void gauge(StringBuilder b, String name, String help, long v) {
    b.append("# HELP ").append(name).append(' ').append(help).append('\n');
    b.append("# TYPE ").append(name).append(" gauge\n");
    b.append(name).append(' ').append(v).append('\n');
  }

  private static void summaryMs(StringBuilder b, String name, String help, Cdf c) {
    b.append("# HELP ").append(name).append(' ').append(help).append('\n');
    b.append("# TYPE ").append(name).append(" summary\n");
    quantile(b, name, "0.5", c.p50());
    quantile(b, name, "0.9", c.p90());
    quantile(b, name, "0.99", c.p99());
    b.append(name).append("_count ").append(c.count()).append('\n');
  }

  private static void quantile(StringBuilder b, String name, String q, double nanos) {
    b.append(name)
        .append("{quantile=\"")
        .append(q)
        .append("\"} ")
        .append(String.format(Locale.ROOT, "%.3f", nanos / 1_000_000.0))
        .append('\n');
  }
}
