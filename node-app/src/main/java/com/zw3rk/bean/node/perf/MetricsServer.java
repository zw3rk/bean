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
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.node.perf.LiveMetrics.Snapshot;
import com.zw3rk.bean.observability.Cdf;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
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

  private static final System.Logger LOG = System.getLogger(MetricsServer.class.getName());

  private final HttpServer server;

  /** The tx-ingest registry this server's {@code /metrics} handler renders from. */
  private final TxIngestActivity ingest;

  private final Supplier<MempoolGauges> mempool;

  private final Supplier<String> peersJson;

  /**
   * O-PEERS: whether this server answers {@code /peers} at all. True on a loopback bind (the
   * tunnelled deployment the endpoint was built for) and, off-box, only under the separate {@code
   * --peers-expose} opt-in.
   */
  private final boolean peersServed;

  /**
   * Lock-free mempool depth for {@code /metrics}, read from the published {@link Mempool.Served}
   * view — never {@link Mempool#byteSize()}, which takes the ingest monitor.
   *
   * <p><b>O(1) per scrape (O-GAUGE).</b> This used to sum {@link Mempool.Tx#size()} over the served
   * view, so every Prometheus scrape walked the whole mempool — a full pass over 42k transactions
   * under the magic-164 flood, for a running total the mempool already maintains per admit and per
   * eviction. It also read the depth and the byte sum as two separate lock-free reads, which could
   * pair a count with a different publish's bytes. Both come from one published object now.
   */
  public record MempoolGauges(long txs, long bytes) {
    public static final MempoolGauges EMPTY = new MempoolGauges(0, 0);

    public static MempoolGauges of(Mempool mempool) {
      return mempool == null ? EMPTY : ofView(mempool.servedView());
    }

    /**
     * As above from an already-read published view — the seam a test can hand a counting list.
     *
     * <p>Named distinctly rather than overloading {@code of}: {@code of(null)} is an existing call
     * and must keep resolving, not become ambiguous.
     */
    public static MempoolGauges ofView(Mempool.Served view) {
      // transactions().size() is O(1) on the published PrefixList; the elements are never touched.
      return view == null ? EMPTY : new MempoolGauges(view.transactions().size(), view.bytes());
    }
  }

  /**
   * Bind {@code /metrics} on <b>loopback only</b> — the safe default (A-MED-19). This endpoint is
   * unauthenticated telemetry (tip, adoption/propagation CDFs, per-peer ingest liveness), and it
   * used to be created with the WILDCARD-address {@code InetSocketAddress(port)} constructor, so
   * {@code --metrics-port 9100} published a producer's telemetry on every interface the host is on
   * while the startup line advertised {@code http://localhost:9100/metrics} — inviting the operator
   * to skip the firewall rule. Use {@link #MetricsServer(int, String, Supplier)} to expose it
   * deliberately.
   */
  public MetricsServer(int port, Supplier<Snapshot> snapshot) throws IOException {
    this(port, null, snapshot);
  }

  /**
   * As {@link #MetricsServer(int, Supplier)}, with an explicit bind interface. Renders from {@link
   * TxIngestActivity#shared()} — use {@link #MetricsServer(int, String, Supplier,
   * TxIngestActivity)} to wire a private registry (the test seam; every production call site wants
   * {@code shared()}).
   *
   * @param bindHost the interface to bind — null/blank ⇒ loopback only (the default); otherwise the
   *     operator's explicit off-box opt-in (e.g. a private-vSwitch address, or {@code 0.0.0.0} for
   *     every interface). The caller must state the real bind address at startup ({@link
   *     #endpoint()}) rather than a hardcoded {@code localhost}.
   */
  public MetricsServer(int port, String bindHost, Supplier<Snapshot> snapshot) throws IOException {
    this(port, bindHost, snapshot, TxIngestActivity.shared());
  }

  /**
   * As {@link #MetricsServer(int, String, Supplier)}, with an explicit tx-ingest registry (A2.1 of
   * the de-static plan) — so a caller wiring several co-resident registries (or a test) is not
   * forced through the process-wide {@link TxIngestActivity#shared()} singleton.
   */
  public MetricsServer(
      int port, String bindHost, Supplier<Snapshot> snapshot, TxIngestActivity ingest)
      throws IOException {
    this(port, bindHost, snapshot, ingest, () -> MempoolGauges.EMPTY, () -> PeersJson.EMPTY);
  }

  /**
   * As the canonical constructor, with {@code /peers} left at its safe default — served on a
   * loopback bind, withheld off-box.
   */
  public MetricsServer(
      int port,
      String bindHost,
      Supplier<Snapshot> snapshot,
      TxIngestActivity ingest,
      Supplier<MempoolGauges> mempool,
      Supplier<String> peersJson)
      throws IOException {
    this(port, bindHost, snapshot, ingest, mempool, peersJson, false);
  }

  /**
   * Canonical constructor: {@code /metrics} plus {@code /peers} JSON on the same loopback-default
   * server. {@code mempool} must be lock-free (see {@link MempoolGauges#of(Mempool)}).
   *
   * <p><b>{@code /peers} does not inherit the metrics bind (O-PEERS).</b> It used to: the context
   * was registered on this same server with no independent control, so an operator who set {@code
   * --metrics-bind <private address>} — as the pool deployment does — thereby published every peer
   * id, connection age, per-peer RTT and candidate tip of a block producer, unauthenticated, with
   * no config change of their own. That is the topology disclosure a targeted eclipse needs, and
   * the design is explicit that {@code /peers} takes the STRICTER bind of the two, never the
   * looser (lode/plan/remote-node-observability.md). So off-box it answers {@code 403} and
   * discloses nothing unless {@code peersExposeOffBox} — the separate {@code --peers-expose} opt-in
   * — says the operator meant it.
   *
   * @param peersExposeOffBox publish {@code /peers} even when the bind is not loopback
   */
  public MetricsServer(
      int port,
      String bindHost,
      Supplier<Snapshot> snapshot,
      TxIngestActivity ingest,
      Supplier<MempoolGauges> mempool,
      Supplier<String> peersJson,
      boolean peersExposeOffBox)
      throws IOException {
    this.ingest = ingest;
    this.mempool = mempool == null ? () -> MempoolGauges.EMPTY : mempool;
    this.peersJson = peersJson == null ? () -> PeersJson.EMPTY : peersJson;
    server =
        HttpServer.create(
            bindHost == null || bindHost.isBlank()
                ? new InetSocketAddress(InetAddress.getLoopbackAddress(), port)
                : new InetSocketAddress(bindHost.trim(), port),
            0);
    this.peersServed =
        peersExposeOffBox || server.getAddress().getAddress().isLoopbackAddress();
    if (!this.peersServed) {
      LOG.log(
          System.Logger.Level.INFO,
          "🔒 /peers WITHHELD on "
              + endpoint()
              + " — the bind is not loopback and /peers publishes this node's peer topology."
              + " Tunnel the scrape, or pass --peers-expose to publish it deliberately.");
    }
    server.createContext(
        "/metrics",
        exchange -> {
          // Always complete + close the exchange. If the snapshot/render ever throws, send a 500
          // (best-effort) rather than abandoning the connection open — else a scraper blocks until
          // its own timeout on every scrape.
          try {
            byte[] body =
                renderPrometheus(snapshot.get(), ingest, this.mempool.get())
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain; version=0.0.4");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
              os.write(body);
            }
          } catch (RuntimeException renderFailed) {
            // L-15: do NOT return the exception text to a scraper (it can leak internal detail).
            // Log it server-side; the response body is a fixed, information-free marker.
            LOG.log(System.Logger.Level.WARNING, "[metrics] render failed: " + renderFailed);
            try {
              byte[] err = "# bean metrics render error\n".getBytes(StandardCharsets.UTF_8);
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
    server.createContext(
        "/peers",
        exchange -> {
          try {
            if (!this.peersServed) {
              // Refuse in the open rather than 404: an operator reading the response must be able
              // to tell "withheld by policy" from "this build has no /peers". The body names the
              // reason and nothing about the topology it is protecting.
              byte[] refused = PEERS_WITHHELD.getBytes(StandardCharsets.UTF_8);
              exchange.getResponseHeaders().add("Content-Type", "application/json");
              exchange.sendResponseHeaders(403, refused.length);
              try (OutputStream os = exchange.getResponseBody()) {
                os.write(refused);
              }
              return;
            }
            byte[] body = this.peersJson.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
              os.write(body);
            }
          } catch (RuntimeException renderFailed) {
            LOG.log(System.Logger.Level.WARNING, "[peers] render failed: " + renderFailed);
            try {
              byte[] err = "{\"error\":\"render\"}".getBytes(StandardCharsets.UTF_8);
              exchange.sendResponseHeaders(500, err.length);
              try (OutputStream os = exchange.getResponseBody()) {
                os.write(err);
              }
            } catch (IOException | RuntimeException ignored) {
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

  /** The address the endpoint is ACTUALLY bound to — loopback unless a bind host was named. */
  public InetSocketAddress boundAddress() {
    return server.getAddress();
  }

  /**
   * {@code host:port} of the real bind, for an honest startup line (never a hardcoded host). An
   * IPv6 literal is bracketed so the line is a usable URL authority.
   */
  public String endpoint() {
    InetSocketAddress bound = server.getAddress();
    String host = bound.getAddress().getHostAddress();
    return (host.indexOf(':') >= 0 ? "[" + host + "]" : host) + ":" + bound.getPort();
  }

  /** Whether the endpoint is reachable off-box (i.e. the operator needs a firewall rule). */
  public boolean exposedOffBox() {
    return !server.getAddress().getAddress().isLoopbackAddress();
  }

  /**
   * Whether {@code /peers} answers on this server (O-PEERS). Exposed so the startup line states
   * what is actually served rather than assuming, and so a test asserts the posture without HTTP.
   */
  public boolean peersServed() {
    return peersServed;
  }

  /** The {@code 403} body for a withheld {@code /peers} — a reason, never a peer. */
  static final String PEERS_WITHHELD =
      "{\"error\":\"peers-withheld\",\"reason\":\"/peers publishes this node's peer topology"
          + " and the metrics bind is not loopback; pass --peers-expose to publish it\"}";

  public void start() {
    server.start();
  }

  @Override
  public void close() {
    server.stop(0);
  }

  /** Render a snapshot as Prometheus exposition text (latency summaries in milliseconds). */
  public static String renderPrometheus(Snapshot s) {
    return renderPrometheus(s, TxIngestActivity.shared(), MempoolGauges.EMPTY);
  }

  /**
   * As above, reading tx-ingest from an explicit registry — the test seam. Production uses the
   * one-argument form, which reads {@link TxIngestActivity#shared()}, so no call site needs wiring.
   */
  static String renderPrometheus(Snapshot s, TxIngestActivity ingest) {
    return renderPrometheus(s, ingest, MempoolGauges.EMPTY);
  }

  static String renderPrometheus(Snapshot s, TxIngestActivity ingest, MempoolGauges mempool) {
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
    MempoolGauges g = mempool == null ? MempoolGauges.EMPTY : mempool;
    gauge(b, "bean_mempool_txs", "Mempool transaction count (lock-free served view)", g.txs());
    gauge(
        b,
        "bean_mempool_bytes",
        "Mempool occupied bytes (sum of served-view sizes, not byteSize())",
        g.bytes());
    txIngest(b, ingest);
    return b.toString();
  }

  /**
   * TxSubmission2 <b>ingest</b> ({@code tx.r}) liveness. This is the early warning the 2026-08-05
   * incident asked for: the producer took ZERO transactions for 50.5 h because every peer's ingest
   * responder was parked, and nothing on the node said so. An idle age climbing without bound on
   * one peer while the others stay near zero IS the wedge; alert on {@code
   * max(bean_txsub2_ingest_idle_seconds)}.
   *
   * <p><b>Every family here is emitted unconditionally</b>, including with no session live at all
   * (BEAN-ADR-20260817-09). A registry-derived metric that is only rendered when the registry is
   * non-empty disappears at exactly the moment the subsystem it watches dies: a responder that dies
   * deregisters itself on every exit path of {@code TxSubmission2Server.run}, including the silent
   * ones, so total ingest death used to produce no series at all. {@code max(...)} over no series
   * is <em>no data</em>, not a high value — the dashboard reads clean and no alert can fire. The
   * alertable statements are therefore {@code bean_txsub2_ingest_sessions == 0} (ingest is gone),
   * {@code rate(bean_txsub2_ingest_sessions_closed_total) > 0} with a flat session count (ingest is
   * churning — each redial presents a fresh session whose own counters restart at zero, which is
   * why no per-session series can show this), and {@code rate(bean_txsub2_ingest_offers_all_total)
   * == 0} (ingest is delivering nothing, stated positively rather than as an empty query).
   *
   * <p>The per-peer families are labelled by the session's bounded-cardinality {@link
   * TxIngestActivity.Sample#label()}, not by its full connection identity, and several sessions
   * sharing a label are AGGREGATED into one series — worst (largest) idle age, summed counters.
   * Emitting one line per session would put duplicate label sets in a single scrape, which is a
   * hard parse error, and per-connection labels would grow without bound (BEAN-ADR-20260817-22).
   * The full per-connection detail stays in {@link TxIngestActivity#describe()}, which the operator
   * log prints.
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

    // label -> {worst idle seconds, offers, txids}, in most-idle-first order (samples() is sorted).
    Map<String, long[]> byLabel = new LinkedHashMap<>();
    for (TxIngestActivity.Sample s : ingest.samples()) {
      long[] agg = byLabel.computeIfAbsent(s.label(), k -> new long[3]);
      agg[0] = Math.max(agg[0], s.idleMillis() / 1000L);
      agg[1] += s.offers();
      agg[2] += s.txIds();
    }
    labelledFamily(
        b,
        "bean_txsub2_ingest_idle_seconds",
        "gauge",
        "Seconds since this peer last answered our TxSubmission2 request",
        byLabel,
        0);
    labelledFamily(
        b,
        "bean_txsub2_ingest_offers_total",
        "counter",
        "TxSubmission2 requests this peer has answered (cumulative)",
        byLabel,
        1);
    labelledFamily(
        b,
        "bean_txsub2_ingest_txids_total",
        "counter",
        "Transaction ids this peer has advertised to us (cumulative)",
        byLabel,
        2);
  }

  /**
   * Emit one peer-labelled family, taking each series' value from column {@code column} of the
   * aggregate. The HELP/TYPE header is written even when there is no series, so the family is
   * declared as present-and-empty rather than looking like a metric that was never implemented.
   */
  private static void labelledFamily(
      StringBuilder b,
      String name,
      String type,
      String help,
      Map<String, long[]> byLabel,
      int column) {
    b.append("# HELP ").append(name).append(' ').append(help).append('\n');
    b.append("# TYPE ").append(name).append(' ').append(type).append('\n');
    for (Map.Entry<String, long[]> e : byLabel.entrySet()) {
      labelled(b, name, e.getKey(), e.getValue()[column]);
    }
  }

  private static void labelled(StringBuilder b, String name, String peer, long v) {
    b.append(name)
        .append("{peer=\"")
        .append(escapeLabel(peer))
        .append("\"} ")
        .append(v)
        .append('\n');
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
