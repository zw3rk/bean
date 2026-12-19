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
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxAdmission;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.node.BlockValidator;
import com.zw3rk.bean.node.MultiPeerBranchLedgerGate;
import com.zw3rk.bean.node.OcertBaselineGate;
import com.zw3rk.bean.node.localclient.LedgerHandleTxApplier;
import com.zw3rk.bean.node.perf.LiveMetrics.Snapshot;
import com.zw3rk.bean.node.relay.TxDiffuseFailures;
import com.zw3rk.bean.observability.Cdf;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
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

  /** WS57 L2d: the multi-peer branch ledger gate's counters, read per scrape. */
  private final Supplier<GateGauges> gate;

  /** WS64 item 4: the single-peer follow's per-cause block-rejection counters, read per scrape. */
  private final Supplier<RejectionGauges> rejections;

  /** #202: monitor-mode header VRF-key binding mismatches; set once before {@link #start}. */
  private volatile java.util.function.LongSupplier vrfBindingMonitorMismatches = () -> 0L;

  /** Export the monitor-mode VRF-key binding mismatch count on /metrics (default: always 0). */
  public void vrfBindingMonitorMismatches(java.util.function.LongSupplier source) {
    this.vrfBindingMonitorMismatches = source == null ? () -> 0L : source;
  }

  /**
   * W42-4b D2: cross-epoch certificates counted on the header path. Default 0 until ServeStage
   * wires the followers.
   */
  private volatile java.util.function.LongSupplier leiosCertCrossEpoch = () -> 0L;

  /** Export {@code bean_leios_cert_cross_epoch_total} (default: always 0). */
  public void leiosCertCrossEpoch(java.util.function.LongSupplier source) {
    this.leiosCertCrossEpoch = source == null ? () -> 0L : source;
  }

  /**
   * W42-5-R2 D2: followed blocks whose W42 sub-transaction ExUnits total would fail. Default 0
   * until ServeStage wires the follower's {@code BlockValidator}.
   */
  private volatile java.util.function.LongSupplier leiosSubtxExUnits = () -> 0L;

  /** Export {@code bean_leios_subtx_exunits_total} (default: always 0). */
  public void leiosSubtxExUnits(java.util.function.LongSupplier source) {
    this.leiosSubtxExUnits = source == null ? () -> 0L : source;
  }

  /**
   * W42-6 / W42-5-R2 D2: followed blocks whose invalid arm would fail. Default 0 until ServeStage
   * wires the follower's {@code BlockValidator}.
   */
  private volatile java.util.function.LongSupplier leiosInvalidArm = () -> 0L;

  /** Export {@code bean_leios_invalid_arm_total} (default: always 0). */
  public void leiosInvalidArm(java.util.function.LongSupplier source) {
    this.leiosInvalidArm = source == null ? () -> 0L : source;
  }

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
   * ZD224: {@code tx-diffuse} threads that ended on a RuntimeException (connection closed), by
   * exception class. HELP/TYPE is emitted with no series, as {@link #peerThreadFailures} does.
   */
  static void txDiffuseFailures(StringBuilder b, Map<String, Long> byCause) {
    String name = "bean_n2n_tx_diffuse_failures_total";
    b.append("# HELP ")
        .append(name)
        .append(" Tx diffusion to a peer ended by a RuntimeException, by exception class\n");
    b.append("# TYPE ").append(name).append(" counter\n");
    for (Map.Entry<String, Long> e : byCause.entrySet()) {
      b.append(name)
          .append("{cause=\"")
          .append(escapeLabel(e.getKey()))
          .append("\"} ")
          .append(e.getValue())
          .append('\n');
    }
  }

  /**
   * OWNER 2026-12-18: quarantined peer bytes by protocol: written, deduped (the same bytes
   * again) and dropped (queue full or a failed write). HELP/TYPE always; a series once a
   * protocol counted.
   */
  static void quarantineCounters(StringBuilder b, com.zw3rk.bean.network.mux.Quarantine q) {
    quarantineCounter(b, "bean_quarantine_written_total", "Quarantined items written", q.written());
    quarantineCounter(
        b, "bean_quarantine_deduped_total", "Quarantine repeats of stored bytes", q.deduped());
    quarantineCounter(
        b, "bean_quarantine_dropped_total", "Quarantine items dropped", q.dropped());
  }

  /**
   * OWNER 2026-12-18 (B): the poison txid set (size, offers skipped) and the producer backhaul's
   * violation closes and the violation backoff each relay link is waiting now (0 when none).
   */
  static void poisonAndViolationMetrics(StringBuilder b) {
    com.zw3rk.bean.network.protocols.txsubmission2.PoisonTxIds poison =
        com.zw3rk.bean.network.protocols.txsubmission2.PoisonTxIds.installed();
    b.append("# HELP bean_txsub_poison_size Txids held as poison (expired ones until touched)\n");
    b.append("# TYPE bean_txsub_poison_size gauge\n");
    b.append("bean_txsub_poison_size ").append(poison.size()).append('\n');
    b.append("# HELP bean_txsub_poison_hits_total Offers of a poison txid not fetched\n");
    b.append("# TYPE bean_txsub_poison_hits_total counter\n");
    b.append("bean_txsub_poison_hits_total ").append(poison.hits()).append('\n');
    b.append(
        "# HELP bean_relay_violation_closes_total Backhaul links closed on a protocol"
            + " violation\n");
    b.append("# TYPE bean_relay_violation_closes_total counter\n");
    b.append("bean_relay_violation_closes_total ")
        .append(com.zw3rk.bean.node.relay.RelayUpstreamClient.violationCloses())
        .append('\n');
    b.append(
        "# HELP bean_relay_violation_backoff_ms The violation backoff a relay link is waiting"
            + " now, 0 when none\n");
    b.append("# TYPE bean_relay_violation_backoff_ms gauge\n");
    for (Map.Entry<String, Long> e :
        com.zw3rk.bean.node.relay.RelayUpstreamClient.violationBackoffMs().entrySet()) {
      b.append("bean_relay_violation_backoff_ms{relay=\"")
          .append(escapeLabel(e.getKey()))
          .append("\"} ")
          .append(e.getValue())
          .append('\n');
    }
  }

  private static void quarantineCounter(
      StringBuilder b, String name, String help, Map<String, Long> byProtocol) {
    b.append("# HELP ").append(name).append(' ').append(help).append(", by protocol\n");
    b.append("# TYPE ").append(name).append(" counter\n");
    for (Map.Entry<String, Long> e : byProtocol.entrySet()) {
      b.append(name)
          .append("{protocol=\"")
          .append(escapeLabel(e.getKey()))
          .append("\"} ")
          .append(e.getValue())
          .append('\n');
    }
  }

  /**
   * ZD222: ChainSync sessions evicted by a reply timeout, by the state they timed out in. HELP/TYPE
   * is emitted with no series, as {@link #peerThreadFailures} does.
   */
  static void chainSyncTimeoutEvictions(StringBuilder b, Map<String, Long> byState) {
    String name = "bean_chainsync_timeout_evictions_total";
    b.append("# HELP ")
        .append(name)
        .append(" ChainSync sessions evicted by a reply timeout, by protocol state\n");
    b.append("# TYPE ").append(name).append(" counter\n");
    for (Map.Entry<String, Long> e : byState.entrySet()) {
      b.append(name)
          .append("{state=\"")
          .append(escapeLabel(e.getKey()))
          .append("\"} ")
          .append(e.getValue())
          .append('\n');
    }
  }

  /**
   * WS57 L2d: the multi-peer branch ledger gate's counters (WS52 L2: {@code MONITOR_DROPPED} and
   * {@code MONITOR_STALE} existed only in logs before this). {@code EMPTY} when no gate is
   * installed (single-peer {@code --target}, {@code -Dcardano.bean.multipeer.ledgerGate=off}, or no
   * {@code BlockValidator} wired) — every family is still emitted (BEAN-ADR-20260817-09 applies
   * here too: a gate that dies must not make its own series disappear), just at zero.
   */
  public record GateGauges(
      long validated,
      long divergent,
      long phase2Divergent,
      long unavailable,
      long refused,
      long monitorDropped,
      long monitorStale,
      long monitorJudged,
      long monitorWorkerFaults,
      long closureHeldBack,
      long monitorDisabled) {
    public static final GateGauges EMPTY = new GateGauges(0, 0, 0, 0, 0, 0, 0, 0, 0);

    /** As the canonical constructor, with the monitor not disabled (every gate before T2). */
    public GateGauges(
        long validated,
        long divergent,
        long phase2Divergent,
        long unavailable,
        long refused,
        long monitorDropped,
        long monitorStale,
        long monitorJudged,
        long monitorWorkerFaults,
        long closureHeldBack) {
      this(
          validated,
          divergent,
          phase2Divergent,
          unavailable,
          refused,
          monitorDropped,
          monitorStale,
          monitorJudged,
          monitorWorkerFaults,
          closureHeldBack,
          0);
    }

    /** As the canonical constructor, with no closure held back (every gate before X20). */
    public GateGauges(
        long validated,
        long divergent,
        long phase2Divergent,
        long unavailable,
        long refused,
        long monitorDropped,
        long monitorStale,
        long monitorJudged,
        long monitorWorkerFaults) {
      this(
          validated,
          divergent,
          phase2Divergent,
          unavailable,
          refused,
          monitorDropped,
          monitorStale,
          monitorJudged,
          monitorWorkerFaults,
          0);
    }

    public static GateGauges of(MultiPeerBranchLedgerGate gate) {
      return gate == null
          ? EMPTY
          : new GateGauges(
              gate.validatedBranches(),
              gate.divergentBranches(),
              gate.phase2DivergentBranches(),
              gate.unavailableBranches(),
              gate.refusedBranches(),
              gate.monitorDropped(),
              gate.monitorStale(),
              gate.monitorJudged(),
              gate.monitorWorkerFaults(),
              gate.closureHeldBackBranches(),
              gate.monitorDisabled() ? 1 : 0);
    }
  }

  /**
   * WS64 item 4: per-cause block-path rejection counters (next to the gate counters above). {@code
   * byCause}'s keys are a {@link com.zw3rk.bean.ledger.conway.MonitoredRule} name, {@code
   * SCRIPT_INTEGRITY}, {@code PHASE1_BASELINE}, {@code PHASE2}, or {@code HEADER} — see {@code
   * RejectedBlockForensics.Rejection#cause()} (that class stays package-private to {@code node};
   * {@link #of} takes its counter snapshot rather than the instance, so this package never needs to
   * see the type). {@code EMPTY} off the single-peer {@code --target} path (the multi-peer gate is
   * monitor-only by default and has no bounded capture of its own — WS64 scoped items 2-4 to the
   * path that produced the #156 wedge).
   */
  public record RejectionGauges(java.util.Map<String, Long> byCause) {
    public static final RejectionGauges EMPTY = new RejectionGauges(java.util.Map.of());

    public RejectionGauges {
      byCause = java.util.Map.copyOf(byCause);
    }

    /** {@code byCause == null} (no follow has built a forensics instance yet) ⇒ EMPTY. */
    public static RejectionGauges of(java.util.Map<String, Long> byCause) {
      return byCause == null || byCause.isEmpty() ? EMPTY : new RejectionGauges(byCause);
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
   * As the canonical constructor, with {@code /peers} left at its safe default — served on a
   * loopback bind, withheld off-box.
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
    this(
        port,
        bindHost,
        snapshot,
        ingest,
        mempool,
        peersJson,
        peersExposeOffBox,
        () -> GateGauges.EMPTY);
  }

  /**
   * As the canonical constructor, with no block-rejection counters (WS64 item 4) — every call site
   * from before that item.
   *
   * @param gate WS57 L2d: the multi-peer branch ledger gate's counters, read per scrape. {@code
   *     null} (or a supplier returning {@code null}) renders as {@link GateGauges#EMPTY}.
   */
  public MetricsServer(
      int port,
      String bindHost,
      Supplier<Snapshot> snapshot,
      TxIngestActivity ingest,
      Supplier<MempoolGauges> mempool,
      Supplier<String> peersJson,
      boolean peersExposeOffBox,
      Supplier<GateGauges> gate)
      throws IOException {
    this(port, bindHost, snapshot, ingest, mempool, peersJson, peersExposeOffBox, gate, null);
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
   * the design is explicit that {@code /peers} takes the STRICTER bind of the two, never the looser
   * (lode/plan/remote-node-observability.md). So off-box it answers {@code 403} and discloses
   * nothing unless {@code peersExposeOffBox} — the separate {@code --peers-expose} opt-in — says
   * the operator meant it.
   *
   * @param peersExposeOffBox publish {@code /peers} even when the bind is not loopback
   * @param gate WS57 L2d: the multi-peer branch ledger gate's counters, read per scrape. {@code
   *     null} (or a supplier returning {@code null}) renders as {@link GateGauges#EMPTY}.
   * @param rejections WS64 item 4: the single-peer follow's per-cause block-rejection counters,
   *     read per scrape. {@code null} (or a supplier returning {@code null}) renders as {@link
   *     RejectionGauges#EMPTY}.
   */
  public MetricsServer(
      int port,
      String bindHost,
      Supplier<Snapshot> snapshot,
      TxIngestActivity ingest,
      Supplier<MempoolGauges> mempool,
      Supplier<String> peersJson,
      boolean peersExposeOffBox,
      Supplier<GateGauges> gate,
      Supplier<RejectionGauges> rejections)
      throws IOException {
    this.ingest = ingest;
    this.mempool = mempool == null ? () -> MempoolGauges.EMPTY : mempool;
    this.peersJson = peersJson == null ? () -> PeersJson.EMPTY : peersJson;
    this.gate = gate == null ? () -> GateGauges.EMPTY : gate;
    this.rejections = rejections == null ? () -> RejectionGauges.EMPTY : rejections;
    server =
        HttpServer.create(
            bindHost == null || bindHost.isBlank()
                ? new InetSocketAddress(InetAddress.getLoopbackAddress(), port)
                : new InetSocketAddress(bindHost.trim(), port),
            0);
    this.peersServed = peersExposeOffBox || server.getAddress().getAddress().isLoopbackAddress();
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
                (renderPrometheus(
                            snapshot.get(),
                            ingest,
                            this.mempool.get(),
                            this.gate.get(),
                            this.rejections.get(),
                            this.vrfBindingMonitorMismatches.getAsLong(),
                            this.leiosCertCrossEpoch.getAsLong(),
                            this.leiosSubtxExUnits.getAsLong(),
                            this.leiosInvalidArm.getAsLong())
                        // Late-registered sections (the Mithril signer starts after this server).
                        + MetricsSections.shared().render())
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
    // WS78: the JDK's default executor, plus a halt on an Error (see NODE_FATAL_ON_ERROR).
    server.setExecutor(NODE_FATAL_ON_ERROR);
  }

  /**
   * WS78: runs each exchange on the dispatcher thread, as the JDK's default executor does, and
   * halts the node (NodeFatal) on an {@link Error}. Without it the JDK logs a handler's Error at
   * TRACE and goes on serving (JDK 25 {@code sun.net.httpserver.ServerImpl}: {@code
   * DefaultExecutor} {@code :202-205}; {@code Exchange.run} rethrows any {@code Throwable} {@code
   * :899-902}; {@code Dispatcher.handle} catches it {@code :616-618}). A handler's {@link
   * RuntimeException} keeps its 500 response above.
   */
  static final Executor NODE_FATAL_ON_ERROR =
      task -> {
        try {
          task.run();
        } catch (Error fatal) {
          NodeFatal.fail(Thread.currentThread().getName() + " (metrics server)", fatal);
          throw fatal;
        }
      };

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
    return renderPrometheus(s, ingest, mempool, GateGauges.EMPTY);
  }

  static String renderPrometheus(
      Snapshot s, TxIngestActivity ingest, MempoolGauges mempool, GateGauges gate) {
    return renderPrometheus(s, ingest, mempool, gate, RejectionGauges.EMPTY);
  }

  /**
   * As above, also rendering WS64 item 4's per-cause block-rejection counters (see {@link
   * #blockRejections}).
   */
  static String renderPrometheus(
      Snapshot s,
      TxIngestActivity ingest,
      MempoolGauges mempool,
      GateGauges gate,
      RejectionGauges rejections) {
    return renderPrometheus(s, ingest, mempool, gate, rejections, 0L);
  }

  /** As above, also rendering the #202 header VRF-key binding monitor counter. */
  static String renderPrometheus(
      Snapshot s,
      TxIngestActivity ingest,
      MempoolGauges mempool,
      GateGauges gate,
      RejectionGauges rejections,
      long vrfBindingMonitorMismatches) {
    return renderPrometheus(s, ingest, mempool, gate, rejections, vrfBindingMonitorMismatches, 0L);
  }

  /** As above, also rendering the W42-4b cross-epoch certificate count. */
  static String renderPrometheus(
      Snapshot s,
      TxIngestActivity ingest,
      MempoolGauges mempool,
      GateGauges gate,
      RejectionGauges rejections,
      long vrfBindingMonitorMismatches,
      long leiosCertCrossEpoch) {
    return renderPrometheus(
        s,
        ingest,
        mempool,
        gate,
        rejections,
        vrfBindingMonitorMismatches,
        leiosCertCrossEpoch,
        0L,
        0L);
  }

  /** As above, also rendering the W42 block-path ExUnits and invalid-arm counts. */
  static String renderPrometheus(
      Snapshot s,
      TxIngestActivity ingest,
      MempoolGauges mempool,
      GateGauges gate,
      RejectionGauges rejections,
      long vrfBindingMonitorMismatches,
      long leiosCertCrossEpoch,
      long leiosSubtxExUnits,
      long leiosInvalidArm) {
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
    branchLedgerGate(b, gate == null ? GateGauges.EMPTY : gate);
    blockRejections(b, rejections == null ? RejectionGauges.EMPTY : rejections);
    counter(
        b,
        "bean_header_vrf_key_binding_monitor_mismatches_total",
        "Headers whose VRF key did not hash to the pool's registered hash, admitted because"
            + " -Dcardano.bean.peer.vrfKeyBinding=monitor (cumulative; always 0 in enforce/off)",
        vrfBindingMonitorMismatches);
    counter(
        b,
        "bean_leios_cert_cross_epoch_total",
        "Leios certificates whose announcement is in an earlier epoch, counted while"
            + " -Dcardano.bean.leiosCertCrossEpoch.blockEnforce is not true (W42-4b D2;"
            + " HeaderMonitor plus every PeerHeaderValidator; cumulative)",
        leiosCertCrossEpoch);
    counter(
        b,
        "bean_leios_subtx_exunits_total",
        "Followed blocks whose W42 sub-transaction ExUnits total would fail the fee or the"
            + " ex-units cap, counted while -Dcardano.bean.leiosSubtxExunits.blockEnforce is"
            + " not true (W42-5-R2 D2; the follower's BlockValidator; cumulative)",
        leiosSubtxExUnits);
    counter(
        b,
        "bean_leios_invalid_arm_total",
        "Followed W42 blocks whose invalid arm would fail, counted while"
            + " -Dcardano.bean.leiosInvalidArm.blockEnforce is not true (W42-6 D2;"
            + " the follower's BlockValidator; cumulative)",
        leiosInvalidArm);
    counter(
        b,
        "bean_leios_closure_commitment_mismatch_total",
        "Leios closure replies rejected whole because a tx body did not hash to its EB reference"
            + " (upstream JobCommitmentMismatch); each ended that peer's connection, the EB stays"
            + " fetchable from other sources (BF-3; cumulative)",
        com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower.closureCommitmentMismatches());
    leiosFetchAdmission(
        b, com.zw3rk.bean.network.protocols.leios.demo.LeiosFetchAdmission.totals());
    counter(
        b,
        "bean_leios_eb_tx_store_rehash_mismatch_total",
        "Stored Leios EB closures whose bytes did not re-hash to the EB hash they are keyed under"
            + " (local corruption; counted and still served by default, refused and re-acquired"
            + " with -Dcardano.bean.leios.ebTxStore.rehash=enforce; BF-3; cumulative)",
        com.zw3rk.bean.node.leios.EbTxClosureCheck.mismatches());
    counter(
        b,
        "bean_opcert_baseline_would_reject_total",
        "Headers from an issuer with no recorded op-cert counter (seed map not complete) whose"
            + " first counter upstream refuses (CounterOverIncrementedOCERT 0 n or"
            + " NoCounterForKeyHashOCERT); admitted unless -Dcardano.bean.opcert.baseline.enforce"
            + "=true (OCERT-BASELINE; every PeerHeaderValidator; cumulative)",
        OcertBaselineGate.wouldRejectCount());
    counter(
        b,
        "bean_opcert_baseline_undecidable_total",
        "Headers from an issuer with no recorded op-cert counter admitted because no settled stake"
            + " distribution chooses upstream's staked/unstaked arm (OCERT-BASELINE; cumulative)",
        OcertBaselineGate.undecidableCount());
    counter(
        b,
        "bean_opcert_baseline_fastforward_would_reject_total",
        "Stored headers fast-forwarded without the op-cert check whose first-seen counter"
            + " upstream refuses; recorded anyway (OCERT-BASELINE; cumulative)",
        OcertBaselineGate.fastForwardWouldRejectCount());
    counter(
        b,
        "bean_phase2_eb_refusals_total",
        "EB closure transactions refused by Dijkstra phase 2 (cumulative)",
        LedgerHandleTxApplier.phase2RefusalCount());
    counter(
        b,
        "bean_phase2_mempool_refusals_total",
        "Mempool submissions refused by Dijkstra phase 2 (cumulative)",
        DijkstraTxAdmission.phase2RefusalCount());
    counter(
        b,
        "bean_phase2_block_conway_refusals_total",
        "Blocks the follower refused for a Conway phase-2 line, including NOT JUDGED (cumulative)",
        BlockValidator.conwayPhase2RefusalCount());
    counter(
        b,
        "bean_phase2_block_dijkstra_refusals_total",
        "Blocks the follower refused for a Dijkstra phase-2 line, including NOT JUDGED"
            + " (cumulative)",
        BlockValidator.dijkstraPhase2RefusalCount());
    peerThreadFailures(b, PeerThreadFailures.shared().counts());
    txDiffuseFailures(b, TxDiffuseFailures.shared().counts());
    quarantineCounters(b, com.zw3rk.bean.network.mux.Quarantine.installed());
    poisonAndViolationMetrics(b);
    chainSyncTimeoutEvictions(
        b,
        com.zw3rk.bean.network.protocols.chainsync.ChainSyncTimeoutEvictions.shared()
            .counts());
    return b.toString();
  }

  /**
   * WS78: per-connection threads that died on a failure their body did not handle, by thread role —
   * each one ended that peer's connection (or, for a non-essential responder's exception, only its
   * mini-protocol). The HELP/TYPE header is emitted even with no series, as {@link #txIngest} does,
   * so the family reads as present and zero rather than missing.
   */
  static void peerThreadFailures(StringBuilder b, Map<String, Long> byRole) {
    String name = "bean_peer_thread_failures_total";
    b.append("# HELP ")
        .append(name)
        .append(" Per-connection threads ended by an unhandled failure, by thread role\n");
    b.append("# TYPE ").append(name).append(" counter\n");
    for (Map.Entry<String, Long> e : byRole.entrySet()) {
      b.append(name)
          .append("{thread=\"")
          .append(escapeLabel(e.getKey()))
          .append("\"} ")
          .append(e.getValue())
          .append('\n');
    }
  }

  /**
   * WS57 L2d: the multi-peer branch ledger gate's counters (WS52 L2 — {@code MONITOR_DROPPED} and
   * {@code MONITOR_STALE} used to exist only in WARNING log lines). Emitted unconditionally, like
   * {@link #txIngest}, so a gate that stops running (single-peer follow, or an operator flipping
   * {@code -Dcardano.bean.multipeer.ledgerGate=off}) reads as zero rather than making the whole
   * family disappear.
   */
  private static void branchLedgerGate(StringBuilder b, GateGauges g) {
    counter(
        b,
        "bean_multipeer_gate_validated_total",
        "Multi-peer candidate branches judged clean (cumulative)",
        g.validated());
    counter(
        b,
        "bean_multipeer_gate_divergent_total",
        "Multi-peer candidate branches with at least one phase-1/2 divergence (cumulative)",
        g.divergent());
    counter(
        b,
        "bean_multipeer_gate_phase2_divergent_total",
        "Multi-peer candidate branches with an is_valid (phase-2) divergence (cumulative)",
        g.phase2Divergent());
    counter(
        b,
        "bean_multipeer_gate_unavailable_total",
        "Multi-peer candidate branches this gate could not judge (STATE_UNAVAILABLE, cumulative)",
        g.unavailable());
    counter(
        b,
        "bean_multipeer_gate_refused_total",
        "Multi-peer candidate branches ENFORCE refused adoption of (cumulative)",
        g.refused());
    counter(
        b,
        "bean_multipeer_gate_" + MultiPeerBranchLedgerGate.MONITOR_DROPPED + "_total",
        "Async MONITOR blocks dropped: the worker queue was full (cumulative, in blocks)",
        g.monitorDropped());
    counter(
        b,
        "bean_multipeer_gate_" + MultiPeerBranchLedgerGate.MONITOR_STALE + "_total",
        "Async MONITOR blocks left unjudged: the pin went stale before/during judging (cumulative,"
            + " in blocks)",
        g.monitorStale());
    counter(
        b,
        "bean_multipeer_gate_monitor_judged_total",
        "Async MONITOR blocks actually judged (cumulative, in blocks; excludes dropped/stale)",
        g.monitorJudged());
    counter(
        b,
        "bean_multipeer_gate_monitor_worker_faults_total",
        "Async MONITOR worker faults (caught, never propagated; cumulative)",
        g.monitorWorkerFaults());
    counter(
        b,
        "bean_multipeer_hash_only_anchor_total",
        "Peer fragments refused because the anchor had no authoritative block number/slot (M3;"
            + " cumulative; the peer is not blamed)",
        com.zw3rk.bean.node.MultiPeerFollower.hashOnlyAnchorRefusals());
    gauge(
        b,
        "bean_multipeer_gate_monitor_disabled",
        "1 when the async MONITOR worker hit a non-VM Error and switched itself off (T2; the node"
            + " carries on and the gate adopts unjudged)",
        g.monitorDisabled());
    counter(
        b,
        "bean_multipeer_gate_closure_held_back_total",
        "Multi-peer candidates not judged in full because a block certifies an Endorser Block"
            + " whose closure was not held (P10/X20; cumulative, one per attempt)",
        g.closureHeldBack());
  }

  /**
   * WS64 item 4: the single-peer follow's per-cause block-path rejection counters, labelled {@code
   * rule} (a {@code MonitoredRule} name, {@code SCRIPT_INTEGRITY}, {@code PHASE1_BASELINE}, {@code
   * PHASE2}, or {@code HEADER}). The HELP/TYPE header is written even with no series yet (matching
   * {@link #txIngest}'s BEAN-ADR-20260817-09 stance), so the family reads as present-and-empty
   * rather than unimplemented; a series appears only once that cause has rejected at least once
   * (unlike the gate counters, a label set here is small and bounded by the fixed cause vocabulary,
   * so this never grows unbounded).
   */
  private static void blockRejections(StringBuilder b, RejectionGauges g) {
    String name = "bean_block_rejections_total";
    b.append("# HELP ")
        .append(name)
        .append(
            " Block-path rejections by cause (cumulative; an enforced MonitoredRule name,"
                + " SCRIPT_INTEGRITY, PHASE1_BASELINE, PHASE2, or HEADER)")
        .append('\n');
    b.append("# TYPE ").append(name).append(" counter\n");
    for (Map.Entry<String, Long> e : g.byCause().entrySet()) {
      b.append(name)
          .append("{rule=\"")
          .append(escapeLabel(e.getKey()))
          .append("\"} ")
          .append(e.getValue())
          .append('\n');
    }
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

  /**
   * BF-5: the Leios fetch admission (per-datum copy cap with its hedge gate, node-wide outstanding
   * byte budget, redundant-reply discard), process-wide.
   */
  private static void leiosFetchAdmission(
      StringBuilder b, com.zw3rk.bean.network.protocols.leios.demo.LeiosFetchAdmission.Counters c) {
    counter(
        b,
        "bean_leios_fetch_admitted_total",
        "Leios fetch copies (EB body or closure) admitted, primaries and hedges (BF-5; cumulative)",
        c.admitted());
    counter(
        b,
        "bean_leios_fetch_hedges_total",
        "Leios fetch copies admitted next to an existing copy because every existing copy had"
            + " stalled past -Dcardano.bean.leios.fetch.hedgeMillis (BF-5; cumulative)",
        c.hedges());
    counter(
        b,
        "bean_leios_fetch_capped_multiplicity_total",
        "Leios fetch copies held back by the hedge gate or the per-datum copy cap"
            + " -Dcardano.bean.leios.fetch.maxCopies (BF-5; cumulative)",
        c.cappedMultiplicity());
    counter(
        b,
        "bean_leios_fetch_capped_bytes_total",
        "Leios fetch requests held back by the node-wide outstanding byte budget"
            + " -Dcardano.bean.leios.fetch.maxOutstandingBytes (BF-5; cumulative)",
        c.cappedBytes());
    counter(
        b,
        "bean_leios_fetch_redundant_discarded_total",
        "Leios fetch replies dropped undecoded because their EB body or closure was already held"
            + " (BF-5; cumulative)",
        c.redundantDiscarded());
    counter(
        b,
        "bean_leios_fetch_held_while_waiting_total",
        "Leios fetch copies that stopped waiting because another copy acquired the datum"
            + " (BF-5; cumulative)",
        c.heldWhileWaiting());
    counter(
        b,
        "bean_leios_fetch_deferred_total",
        "Leios fetch copies or requests refused at their deadline or stopped while waiting;"
            + " nothing was sent (BF-5; cumulative)",
        c.deferred());
    gauge(
        b,
        "bean_leios_fetch_outstanding_bytes",
        "Reply bytes reserved by Leios fetch requests now outstanding (BF-5)",
        c.outstandingBytes());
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
