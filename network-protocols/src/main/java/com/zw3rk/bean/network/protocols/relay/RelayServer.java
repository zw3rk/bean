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
package com.zw3rk.bean.network.protocols.relay;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxIngressBudget;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.ProtocolViolationType;
import com.zw3rk.bean.network.protocols.Responders;
import com.zw3rk.bean.network.protocols.Suppressing;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchSendObservers;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.handshake.VersionData;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetchServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosServable;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingServer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.IntFunction;

/**
 * A Node-to-Node relay: it listens for inbound peers and serves each our chain. Per accepted
 * connection it muxes the socket, runs the handshake responder, and — once a version is agreed —
 * serves ChainSync and BlockFetch from the shared {@link ChainReader} and (when a {@link
 * TxConsumer} is configured) pulls the peer's mempool via the TxSubmission2 consumer (each protocol
 * on its own virtual thread). The connection is dropped when the peer disconnects (the mux closes
 * its channels) or the handshake is refused.
 *
 * <p>Each connection is its own mux, so a peer that purely initiates and a relay that purely
 * responds route correctly by mini-protocol id; full bidirectional (M-bit) operation on a single
 * connection is a later refinement.
 *
 * <h2>Multi-network dispatch (Plan B)</h2>
 *
 * <p>A listener can also answer a second network magic on the SAME port: {@link #addNetwork} binds
 * a {@link NetworkBinding} to a magic, and {@code serve()} dispatches each inbound connection to
 * whichever bound magic its handshake proposal actually offers (see {@code dispatchMagic}), not to
 * whichever port it happened to dial. bean already refuses a foreign magic with {@code
 * MsgRefuse(Refused(version, reason))} (wire code 2 — never {@code MsgRefuse(VersionMismatch)},
 * which is reserved for no common version number at all); this adds TOLERANCE for a peer that lands
 * on the "wrong" port, and the option of one shared port later — it is not a misrouting fix, and a
 * peer naming neither the primary nor a bound secondary is refused exactly as a single-network
 * listener refuses today.
 *
 * <p><b>This is deliberately DARK:</b> {@code addNetwork} is never called from {@code
 * FullNodeMain}, {@code NodeConfig}, or any CLI flag. One listener per network stays the default,
 * for one honest reason: the PRE-handshake accept surface — the global {@link #connectionSlots}
 * semaphore, the per-IP cap, and the handshake deadline — is necessarily spent before a
 * connection's proposal reveals which magic it wants, so on a shared port that surface is shared
 * across every network the listener answers. A connection flood against one network then degrades
 * every sibling network's ability to even START a handshake, no matter how tightly {@link
 * NetworkBinding#maxServing} sub-budgets what happens AFTER a magic is known. Collapsing to one
 * shared port is therefore an explicit operator decision with a real cost, never a default and
 * never something inferred from config.
 *
 * <p><b>HS-MAGIC-FALLBACK:</b> the dispatch above tolerates a peer whose proposal's HIGHEST version
 * names a magic neither owned network recognises while a LOWER version names one we do — {@code
 * dispatchMagic} finds it with a descending scan, and {@code serve()} passes {@code
 * allowMagicFallback = true} to {@link
 * com.zw3rk.bean.network.protocols.handshake.HandshakeServer#decide} only when {@code
 * bindings} holds more than the primary (i.e. {@code addNetwork} was actually called), so the same
 * scan can land the handshake there instead of refusing on the top version. Upstream
 * ouroboros-network has no such tolerance (it decides only the single greatest common version and
 * refuses outright on a magic mismatch); a plain node/producer/single-network relay — every
 * listener in production today, since {@code addNetwork} is DARK — gets that exact upstream
 * behaviour, never this fallback.
 */
public final class RelayServer implements AutoCloseable, LoadSheddable {

  private static final System.Logger LOG = System.getLogger(RelayServer.class.getName());

  /**
   * PROXY-HEADER-INTERRUPTIBLE — one shared daemon scheduler arms the PROXY-header watchdog of
   * every inbound connection. The header parse checks its budget only before each read, so a sender
   * that stops mid-header would hold a blocked read until the per-read {@code SO_TIMEOUT}; the
   * watchdog closes the socket when the budget expires, which ends that read. This is the pattern
   * and the rationale of {@code Mux}'s shared write/SDU watchdog (N-SDU, {@code c593472d8}):
   * scheduling and then cancelling one timeout on a shared queue is far cheaper than a thread per
   * connection, and a watchdog only fires on a stalled header (rare). {@code removeOnCancelPolicy}
   * keeps the queue from holding the cancelled timeouts of the headers that complete at once. No
   * per-connection or per-network state: each task closes over its own socket.
   */
  private static final java.util.concurrent.ScheduledThreadPoolExecutor PROXY_HEADER_WATCHDOG =
      newProxyHeaderWatchdog();

  private static java.util.concurrent.ScheduledThreadPoolExecutor newProxyHeaderWatchdog() {
    java.util.concurrent.ScheduledThreadPoolExecutor exec =
        new java.util.concurrent.ScheduledThreadPoolExecutor(
            1,
            r -> {
              Thread t = new Thread(r, "relay-proxy-header-watchdog");
              t.setDaemon(true);
              // WS78: as Mux's shared watchdog — node-wide; a task's failure stays in its future.
              t.setUncaughtExceptionHandler(NodeFatal.HANDLER);
              return t;
            });
    exec.setRemoveOnCancelPolicy(true);
    return exec;
  }

  /**
   * Default maximum simultaneous inbound connections (MUX-7). The accept loop refuses (and closes)
   * further sockets beyond this, so a connection-flood — each connection costing an ingress thread
   * plus per-protocol serving threads and reassembly buffers — cannot exhaust memory/threads. N2N
   * is unauthenticated, so this is the only gate on the inbound surface. The effective cap is the
   * per-instance {@link #maxConnections}; this is its default. A multi-pool producer scales it up
   * (#63) so its many registered relays — all collapsed to one source IP behind a WG/SSH forwarder
   * — are not squeezed out by the global cap.
   */
  static final int MAX_CONNECTIONS = 256;

  /**
   * Maximum simultaneous inbound connections from a single remote IP. Without this, one IP can grab
   * all {@link #MAX_CONNECTIONS} slots — an eclipse / single-source connection flood. A coarse
   * per-exact-IP cap (a /64-prefix grouping for IPv6 would be a refinement) generous enough that a
   * legitimate peer — even several behind one NAT — is unaffected, while one source cannot
   * monopolise the inbound surface.
   */
  public static final int MAX_CONNECTIONS_PER_IP = 32;

  /**
   * Read timeout (ms) applied to the socket <em>during the handshake only</em>: a peer that
   * connects but is slow/silent to complete the version handshake is dropped rather than parking an
   * ingress thread (slow-loris). Cleared (set to infinite) once a version is agreed, so a
   * steady-state connection that legitimately idles (e.g. ChainSync caught up at the tip) is never
   * torn down.
   */
  private volatile int handshakeTimeoutMillis = 10_000;

  /**
   * BEAN-AR-20260818-03 — <b>total wall-clock deadline for completing the handshake</b>, alongside
   * (not instead of) the per-read {@link #handshakeTimeoutMillis} above.
   *
   * <p>{@code SO_TIMEOUT} bounds one {@code read()}; any read returning ≥ 1 byte restarts the
   * window. So a peer sending one byte every 9.9 s never trips the 10 s read timeout and holds a
   * global + per-IP connection slot until the handshake channel's 5 760-byte reassembly cap tears
   * the link — ≈ 15.8 h, and instantly renewable. Eight source IPs × {@link
   * #MAX_CONNECTIONS_PER_IP} then park all {@link #MAX_CONNECTIONS} slots and every legitimate
   * inbound peer is refused; where the per-IP cap is waived (loopback / the reverse-SSH tunnel that
   * carries production inbound, {@code forwardedInbound}) a <b>single</b> source holds the whole
   * surface. The field's javadoc above claimed such peers were "dropped rather than parking an
   * ingress thread"; only a deadline actually does that.
   *
   * <p>30 s is three times the per-read window and 3× upstream ouroboros-network's 10 s budget for
   * the whole handshake. The peer's proposal is its first message, sent immediately on connect, so
   * the honest cost is one round trip — no conforming peer can need 30 s, and the adversarial hold
   * drops from ~15.8 h to 30 s (≈ 1900×).
   */
  private volatile int handshakeDeadlineMillis = 30_000;

  /**
   * Steady-state read timeout (ms) applied <em>after</em> a successful handshake (HS-2). A peer
   * that completes the handshake then goes silently dead (no FIN/RST — it just stops) otherwise
   * held its global + per-IP slot until OS {@code SO_KEEPALIVE} fired (≈2 h default); this bounds
   * it to a few minutes. Set generously above any reasonable KeepAlive cadence: a
   * protocol-compliant N2N peer is the KeepAlive <em>initiator</em> and sends us periodic
   * keep-alives (which {@link com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer}
   * answers), so a healthy peer — even one idling on ChainSync caught up at the tip — keeps this
   * read alive well within the window; only a peer sending <em>nothing at all</em> for the whole
   * window is reaped. The prior value was 0 (infinite), which is what left a silent peer pinned.
   * Replaces that with a bounded backstop.
   *
   * <p>Note: this value is applied to the socket <em>before</em> the handshake accept is written,
   * so every read after the handshake — including the one that follows the peer's first
   * post-handshake SDU — carries it. Only a read already blocked when the accept is written (the
   * ingress read parked since the proposal) may still run out the handshake window; a peer that
   * goes silent the instant the handshake completes is reaped within that window, the rest within
   * this one. A refused handshake keeps {@link #handshakeTimeoutMillis}.
   */
  private volatile int steadyStateReadTimeoutMillis = 300_000;

  private final ServerSocket serverSocket;
  private final long networkMagic;
  private final ChainReader reader;
  private final TxConsumer txConsumer; // nullable: when set, pull peers' txs via TxSubmission2
  // Per-peer reader decorator (default identity): a caller can wrap the served ChainReader per
  // connection — node-app uses this for diffusion logging/timing; a passive observer passes
  // identity. This is the one seam that kept RelayServer in node-app; injecting it lets
  // RelayServer be shared.
  private final BiFunction<ChainReader, String, ChainReader> perPeerReader;
  // Connection lifecycle callbacks (default no-op): notified with the peer label when a connection
  // finishes the handshake and starts serving (onPeerConnected) and when it tears down
  // (onPeerDisconnected). node-app uses these to register/unregister a chain consumer keyed by the
  // connection id (consumer observability, #48). Plain JDK Consumers so RelayServer stays free of a
  // node-app dependency — the same node-app-free seam as perPeerReader. onPeerDisconnected fires
  // exactly once per successful connect, paired in the finally with the per-IP/slot release.
  private final Consumer<String> onPeerConnected;
  private final Consumer<String> onPeerDisconnected;
  // #63: the effective global inbound cap (default {@link #MAX_CONNECTIONS}); a multi-pool producer
  // scales it with its pool count so its many registered relays are not squeezed out.
  private final int maxConnections;
  // #63: when true, the inbound surface arrives behind a WG/SSH forwarder that collapses every
  // remote peer to ONE source IP (as the reverse-SSH tunnel does for loopback) — so the per-IP
  // eclipse cap would wrongly throttle the whole legitimate inbound surface. When set, the per-IP
  // cap is waived (bounded only by the global {@link #maxConnections}), exactly as loopback is.
  private final boolean forwardedInbound;
  // #96: when true, this listener sits behind a load balancer configured to prepend a PROXY v2
  // header, so a forwarded external peer arrives with its REAL client IP in that header. serve()
  // reads the header before the mux handshake and uses the real IP as the peer LABEL/identity (the
  // #89 external-vs-sibling gauge). Direct private-network siblings + loopback tunnel peers reach
  // the SAME listener without a header, so an absent header falls back to the socket address
  // unchanged; a present-but-malformed header is rejected. Off ⇒ the label is the socket address,
  // exactly as before (the WG/socat/test paths).
  private final boolean expectProxyHeader;

  /**
   * N-PXSPOOF: the source addresses allowed to prepend a PROXY header. Empty = the built-in default
   * set ({@link #isDefaultTrustedForwarder}); a non-empty list REPLACES it. Volatile because an
   * operator may set it between construction and {@link #start()}, and the accept threads read it.
   */
  private volatile List<Cidr> proxyTrustedCidrs = List.of();

  private volatile LeiosServable leiosStore; // nullable: when set, also serve the Leios layer
  private volatile WireGeneration leiosWire = WireGeneration.W36;
  private final Semaphore connectionSlots;
  // NET-1: node-wide cap on buffered-but-unread inbound bytes across all bearers.
  private final MuxIngressBudget ingressBudget;
  // NET-3: tip-parked peers (mux label -> park-start nanos) for LRU eviction when full.
  private final ConcurrentHashMap<String, Long> parkedAtTip = new ConcurrentHashMap<>();
  private final AtomicLong parkedEvictions = new AtomicLong();
  private final ConcurrentHashMap<InetAddress, Integer> connectionsPerIp =
      new ConcurrentHashMap<>();
  // Live resources retained so close() can tear down and join the complete responder tree.
  private final Set<Mux> activeMuxes = ConcurrentHashMap.newKeySet();
  // The same live muxes by inbound label, so eviction resolves its victim in O(1) instead of
  // scanning the set per parked entry. Maintained alongside activeMuxes (register after
  // peerLabel, remove in the same finally).
  private final ConcurrentHashMap<String, Mux> activeMuxesByLabel = new ConcurrentHashMap<>();
  private final Set<Socket> activeSockets = ConcurrentHashMap.newKeySet();
  // Sockets that hold a connection slot but whose mux is not registered yet (PROXY header read,
  // mux construction). shedExcess must close these too, or it under-sheds in that window.
  private final Set<Socket> preMuxSockets = ConcurrentHashMap.newKeySet();
  private final Set<Thread> connectionTasks = ConcurrentHashMap.newKeySet();
  private static final ThreadLocal<Boolean> RESPONDER_TASK = ThreadLocal.withInitial(() -> false);
  private final Object lifecycleLock = new Object();
  private volatile Thread acceptTask;
  private static final long SHUTDOWN_JOIN_MILLIS = 5_000;
  private volatile boolean running = true;

  // ---- N-ACCLOG: refusal logging is aggregated, not per-connection ----------------------------
  //
  // Both cap refusals below used to emit one WARNING per refused connection, pre-handshake, with no
  // dedup or rate limit. Holding the 32 connection slots and then hammering connect() drives
  // roughly 5 k refusals/s at ~80 B each — about 34 GB of log per day, from an unauthenticated
  // peer. That is a disk-exhaustion vector, not a nuisance: this project has already lost darwin-2
  // to a full disk (which took sshd with it) and has carried a >5 GB node log.
  //
  // The first refusal of each kind still logs immediately, because an operator needs to see the
  // condition start. After that the refusals are counted and summarised at most once per interval.

  /** How often a refusal summary may be emitted, once the first line has been logged. */
  private static final long REFUSAL_SUMMARY_INTERVAL_NANOS = 60L * 1_000_000_000L;

  /**
   * Cap on distinct source addresses tracked for the summary. The counter map is keyed by source
   * IP, so it is itself a memory vector under a spoofed flood — the very attack being logged.
   * Bounded with FIFO eviction, the same discipline {@code LeiosClosureDivergence} uses.
   */
  private static final int MAX_TRACKED_REFUSAL_SOURCES = 256;

  private final AtomicLong refusedAtCap = new AtomicLong();
  private final AtomicLong refusedPerIp = new AtomicLong();
  private final AtomicLong proxiedPerIpOverCap = new AtomicLong();
  private final AtomicLong refusalsSinceSummary = new AtomicLong();
  private volatile boolean enforceProxiedPerIpCap =
      Boolean.parseBoolean(System.getProperty("cardano.bean.relay.proxyPerIpCap", "false"));

  /**
   * How many refusal lines this relay has actually emitted. The point of N-ACCLOG is a bound on
   * emitted lines, so the bound is asserted on a counter the code owns rather than by scraping a
   * log handler — {@code System.Logger} does not reliably surface through a {@code
   * java.util.logging} handler in tests, and a capture that silently sees nothing makes the
   * assertion pass vacuously at zero. That is exactly the trap this counter removes.
   */
  private final AtomicLong refusalLogLines = new AtomicLong();

  private final AtomicLong lastRefusalSummaryNanos = new AtomicLong(Long.MIN_VALUE);

  /** source → refusals since the last summary. Bounded, insertion-ordered, FIFO eviction. */
  private final Map<String, Long> refusalsBySource =
      java.util.Collections.synchronizedMap(
          new LinkedHashMap<>(16, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
              return size() > MAX_TRACKED_REFUSAL_SOURCES;
            }
          });

  /**
   * Record one refused connection and log either the first occurrence or an interval summary.
   *
   * @param reason short kind, e.g. {@code "connection cap"} or {@code "per-IP cap"}
   * @param source the refused peer's address, or {@code null} when unknown
   */
  // Package-private so the aggregation itself is unit-testable without a socket flood.
  void recordRefusal(String reason, Object source) {
    String key = source == null ? "unknown" : String.valueOf(source);
    refusalsBySource.merge(key, 1L, Long::sum);
    refusalsSinceSummary.incrementAndGet();

    long now = System.nanoTime();
    long last = lastRefusalSummaryNanos.get();
    boolean first = last == Long.MIN_VALUE;
    if (!first && now - last < REFUSAL_SUMMARY_INTERVAL_NANOS) {
      return; // counted, not logged — this is the flood path
    }
    if (!lastRefusalSummaryNanos.compareAndSet(last, now)) {
      return; // another thread is emitting this interval's line
    }
    if (first) {
      refusalLogLines.incrementAndGet();
      LOG.log(
          System.Logger.Level.WARNING,
          "relay: refusing peer "
              + key
              + " ("
              + reason
              + ") — further refusals are summarised"
              + " at most once per "
              + (REFUSAL_SUMMARY_INTERVAL_NANOS / 1_000_000_000L)
              + "s");
      return;
    }
    long window = refusalsSinceSummary.getAndSet(0);
    String top;
    synchronized (refusalsBySource) {
      top =
          refusalsBySource.entrySet().stream()
              .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
              .limit(5)
              .map(e -> e.getKey() + "×" + e.getValue())
              .reduce((a, b) -> a + ", " + b)
              .orElse("none");
      refusalsBySource.clear();
    }
    refusalLogLines.incrementAndGet();
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "relay: refused %d inbound connection(s) in the last %ds (cap=%d per-IP=%d total;"
                + " latest reason: %s; top sources: %s)",
            window,
            REFUSAL_SUMMARY_INTERVAL_NANOS / 1_000_000_000L,
            refusedAtCap.get(),
            refusedPerIp.get(),
            reason,
            top));
  }

  /** How many refusal log lines this relay has emitted (the N-ACCLOG bound, for tests). */
  long refusalLogLineCount() {
    return refusalLogLines.get();
  }

  /** How many distinct sources the bounded refusal map currently retains (tests). */
  int trackedRefusalSourceCount() {
    synchronized (refusalsBySource) {
      return refusalsBySource.size();
    }
  }

  // ---- SEC-E-3: connect/disconnect/drop churn logging is rate-limited, not per-connection ----
  //
  // The handshake-OK, disconnect and connection-dropped lines below used to emit one line per
  // connection. A churning peer (or a scanner sweeping the port) drives thousands of
  // connects/disconnects per minute — the same disk-exhaustion shape N-ACCLOG fixed for refusals.
  // The first event of each kind logs immediately, because an operator needs to see the condition
  // start; the rest are counted and summarised at most once per interval.

  /** How often a churn summary may be emitted, once the first line has been logged. */
  private static final long CHURN_LOG_INTERVAL_NANOS = 60L * 1_000_000_000L;

  /** One kind's window: the last emission time and the lines suppressed since. */
  private static final class ChurnWindow {
    final AtomicLong lastEmitNanos = new AtomicLong(Long.MIN_VALUE);
    final AtomicLong suppressed = new AtomicLong();
  }

  /**
   * The per-kind churn windows. Only three kinds ever exist ({@code handshake-ok}, {@code
   * disconnect}, {@code connection-dropped}), so the map is bounded by construction — no eviction.
   */
  private final java.util.concurrent.ConcurrentHashMap<String, ChurnWindow> churnWindows =
      new java.util.concurrent.ConcurrentHashMap<>();

  /** How many churn lines this relay has actually emitted (the SEC-E-3 bound, for tests). */
  private final AtomicLong churnLogLines = new AtomicLong();

  /** How many churn lines this relay has emitted (tests). */
  long churnLogLineCount() {
    return churnLogLines.get();
  }

  /**
   * Log the first event of {@code kind} per interval immediately; count the rest and emit a summary
   * when the next interval's first event arrives.
   */
  void logChurn(String kind, System.Logger.Level level, String line) {
    ChurnWindow window = churnWindows.computeIfAbsent(kind, k -> new ChurnWindow());
    long now = System.nanoTime();
    long last = window.lastEmitNanos.get();
    boolean first = last == Long.MIN_VALUE;
    if (!first && now - last < CHURN_LOG_INTERVAL_NANOS) {
      window.suppressed.incrementAndGet(); // counted, not logged — this is the flood path
      return;
    }
    if (!window.lastEmitNanos.compareAndSet(last, now)) {
      window.suppressed.incrementAndGet(); // another thread is emitting this interval's line
      return;
    }
    long dropped = window.suppressed.getAndSet(0);
    if (!first && dropped > 0) {
      churnLogLines.incrementAndGet();
      LOG.log(
          level,
          "relay: suppressed "
              + dropped
              + " further '"
              + kind
              + "' line(s) in the last "
              + (CHURN_LOG_INTERVAL_NANOS / 1_000_000_000L)
              + "s");
    }
    churnLogLines.incrementAndGet();
    LOG.log(level, line);
  }

  /** Total connections refused at the global cap since start (diagnostics / tests). */
  public long refusedAtCapCount() {
    return refusedAtCap.get();
  }

  /** Total connections refused by the per-IP cap since start (diagnostics / tests). */
  public long refusedPerIpCount() {
    return refusedPerIp.get();
  }

  /**
   * Total PROXY-forwarded connections whose real client IP exceeded {@link #MAX_CONNECTIONS_PER_IP}
   * since start (counted in both shadow and enforce modes; {@code Z-PROXYIPCAP} / {@code
   * IF-MUX-2}).
   */
  public long proxiedPerIpOverCapCount() {
    return proxiedPerIpOverCap.get();
  }

  /**
   * Enable or disable active refusal when a PROXY-forwarded real client IP exceeds {@link
   * #MAX_CONNECTIONS_PER_IP}. Defaults to {@code -Dcardano.bean.relay.proxyPerIpCap} ({@code false}
   * by default so operators can observe {@link #proxiedPerIpOverCapCount()} before flipping).
   */
  public RelayServer enforceProxiedPerIpCap(boolean enforce) {
    this.enforceProxiedPerIpCap = enforce;
    return this;
  }

  /**
   * N-PXSPOOF — restrict which peer addresses may prepend a PROXY protocol header.
   *
   * <p>With {@code expectProxyHeader} on, the header was read from <em>every</em> inbound socket,
   * so any direct peer could name itself whatever it liked. The label is not cosmetic: it keys the
   * consumer registry ({@code putIfAbsent}/{@code remove}, so a collision evicts a legitimate
   * peer's entry) and all telemetry attribution. This is the {@code set_real_ip_from} rule every
   * reverse proxy has — believe the header only from a forwarder you trust.
   *
   * <p>The default (an empty or {@code null} list) is loopback plus the private / link-local
   * ranges, which is where a balancer fronting this node sits: the #96 rationale is precisely that
   * a proxied external peer "arrives from the balancer's private-network address". An operator
   * whose forwarder is on a public address names it here; a non-empty list REPLACES the default
   * rather than adding to it, so the trusted set is always exactly what the operator can see.
   *
   * <p>An untrusted source is simply served as a direct peer — its socket address stays its
   * identity, exactly as on a listener with no PROXY parsing. It is not refused: the trust decision
   * is about the header, not the peer.
   *
   * @param cidrs forwarder networks in {@code address/prefix} form (IPv4 or IPv6)
   * @throws IllegalArgumentException if a CIDR cannot be parsed — a silently ignored typo here
   *     would leave the listener believing every peer's header
   */
  public void proxyTrustedSources(List<String> cidrs) {
    if (cidrs == null || cidrs.isEmpty()) {
      this.proxyTrustedCidrs = List.of();
      return;
    }
    List<Cidr> parsed = new java.util.ArrayList<>(cidrs.size());
    for (String cidr : cidrs) {
      parsed.add(Cidr.parse(cidr));
    }
    this.proxyTrustedCidrs = List.copyOf(parsed);
  }

  /**
   * Whether {@code source} may prepend a PROXY header on this listener (N-PXSPOOF).
   * Package-private: the trust decision is unit-tested directly, because the interesting cases are
   * public addresses a loopback test cannot originate from.
   */
  boolean acceptsProxyHeaderFrom(InetAddress source) {
    if (source == null) {
      return false;
    }
    List<Cidr> configured = proxyTrustedCidrs;
    if (configured.isEmpty()) {
      return isDefaultTrustedForwarder(source);
    }
    for (Cidr cidr : configured) {
      if (cidr.contains(source)) {
        return true;
      }
    }
    return false;
  }

  /**
   * The default trusted-forwarder set: loopback, the RFC1918 / RFC4193 private ranges, and
   * link-local. A load balancer or sidecar that prepends a PROXY header for this node reaches it
   * over one of these; a peer arriving from a routable public address is, by construction, not our
   * forwarder.
   */
  private static boolean isDefaultTrustedForwarder(InetAddress address) {
    if (address.isLoopbackAddress()
        || address.isAnyLocalAddress()
        || address.isLinkLocalAddress()
        || address.isSiteLocalAddress()) {
      return true;
    }
    // IPv6 unique-local (fc00::/7) has no InetAddress predicate; isSiteLocalAddress only covers the
    // deprecated fec0::/10. A modern private IPv6 fabric uses fd00::/8, so check it explicitly.
    byte[] bytes = address.getAddress();
    return bytes.length == 16 && (bytes[0] & 0xFE) == 0xFC;
  }

  /**
   * One trusted-forwarder network. Matching is a prefix compare on the raw address bytes, so an
   * IPv4 CIDR never matches an IPv6 peer (or vice versa) — the family is part of the identity.
   */
  private record Cidr(byte[] network, int prefixBits) {

    static Cidr parse(String spec) {
      int slash = spec.indexOf('/');
      if (slash < 0) {
        throw new IllegalArgumentException("trusted proxy source must be address/prefix: " + spec);
      }
      InetAddress address;
      try {
        address = InetAddress.getByName(spec.substring(0, slash).trim());
      } catch (java.net.UnknownHostException notAnAddress) {
        throw new IllegalArgumentException("not an IP address: " + spec, notAnAddress);
      }
      int bits;
      try {
        bits = Integer.parseInt(spec.substring(slash + 1).trim());
      } catch (NumberFormatException notANumber) {
        throw new IllegalArgumentException("not a prefix length: " + spec, notANumber);
      }
      byte[] network = address.getAddress();
      if (bits < 0 || bits > network.length * 8) {
        throw new IllegalArgumentException("prefix length out of range for the family: " + spec);
      }
      return new Cidr(network, bits);
    }

    boolean contains(InetAddress candidate) {
      byte[] other = candidate.getAddress();
      if (other.length != network.length) {
        return false; // a v4 CIDR never contains a v6 peer
      }
      int wholeBytes = prefixBits / 8;
      for (int i = 0; i < wholeBytes; i++) {
        if (network[i] != other[i]) {
          return false;
        }
      }
      int remainder = prefixBits % 8;
      if (remainder == 0) {
        return true;
      }
      int mask = 0xFF << (8 - remainder);
      return (network[wholeBytes] & mask) == (other[wholeBytes] & mask);
    }
  }

  // Memory-governor soft cap (RelayMemoryGovernor, node-app) on FUTURE accepts: defaults to the
  // hard
  // {@link #maxConnections} ceiling and is driven DOWN under RSS pressure, back up when it eases.
  // It
  // sits ABOVE the hard {@link #connectionSlots} semaphore (so it can only ever throttle inbound,
  // never
  // admit past the ceiling): the accept loop refuses a peer once activeConnections() would exceed
  // this,
  // holding the fan-out under a 256 MB microVM's kernel kill line. Paired with {@link
  // #shedExcess(int)}
  // (which closes CURRENT connections) so a governor cut takes effect immediately, not only on new
  // accepts. Volatile-immutable int, not a lock.
  private volatile int effectiveMaxConnections;

  // #131: when set, advertise PeerSharingEnabled in our handshake AND serve the PeerSharing
  // responder. Advertising makes peers willing to share OUR address (so more nodes discover and
  // follow us → forged blocks reach more peers); the responder honours the advertisement (a peer
  // that then queries us must get a reply, not a dead protocol). The source yields up to n of our
  // PUBLIC peers — the caller MUST PS-1-filter it (never loopback / the reverse-SSH-tunnel
  // address).
  // null ⇒ peer-sharing off (advertise Disabled, no responder) — the prior behaviour.
  private volatile IntFunction<List<PeerAddress>> peerSource;

  // Where inbound peer protocol violations are logged + counted (the owner directive: every
  // adversarial action attributable to the peer). Defaults to the process-wide stderr-emitting
  // counting sink; a caller can swap it (e.g. to share one tally across the whole node, or NOOP in
  // a test). Volatile-immutable reference, not mutable global state.
  private volatile ProtocolViolationLog violations = ProtocolViolationLog.shared();

  // The tx-ingest registry each served TxSubmission2Server responder registers its session with
  // (A2.2 of the de-static plan). Defaults to the process-wide registry; a caller can swap it (e.g.
  // to share one registry across several co-resident servers, or a private one in a test).
  // Volatile-immutable reference, not mutable global state — mirrors `violations` above.
  private volatile TxIngestActivity ingest = TxIngestActivity.shared();

  // Plan B (dispatch): every network this listener can answer, keyed by magic. The canonical
  // constructor seeds this with a single entry for `networkMagic`; a DARK `addNetwork` (not yet
  // exposed through any production wiring) is how a second magic would be added. Reads always go
  // through effectiveBinding(magic), never this map directly, because the primary entry's
  // violations/leiosStore/peerSource must stay live-mutable (see effectiveBinding's javadoc).
  private final ConcurrentHashMap<Long, NetworkBinding> bindings = new ConcurrentHashMap<>();

  // Plan B step B4: per-network POST-handshake serving sub-budget, keyed by magic and lazily built
  // (most listeners only ever look up the primary). Nests strictly INSIDE connectionSlots/the
  // per-IP cap — see serve()'s use for why it must be acquired before decide(), not after.
  private final ConcurrentHashMap<Long, Semaphore> servingSlots = new ConcurrentHashMap<>();

  /**
   * The {@link NetworkBinding} that answers {@code magic} for this connection. For the PRIMARY
   * network ({@code magic == this.networkMagic}) this builds a FRESH record on every call,
   * overlaying the current {@link #violations}, {@link #leiosStore}, and {@link #peerSource}
   * volatiles — so a live {@link #violationLog}/{@link #leiosRelay}/{@link #servePeerSharing} swap
   * keeps taking effect exactly as it did before {@link NetworkBinding} existed, when {@code
   * serve()} read those fields directly. A secondary network (added via a future {@code
   * addNetwork}) has no such setters, so its stored immutable record is returned as-is.
   */
  NetworkBinding effectiveBinding(long magic) {
    if (magic == this.networkMagic) {
      return new NetworkBinding(
          this.networkMagic,
          this.reader,
          this.txConsumer,
          this.perPeerReader,
          this.onPeerConnected,
          this.onPeerDisconnected,
          this.violations,
          this.ingest,
          this.leiosStore,
          this.peerSource,
          this.maxConnections); // B4: the primary's serving budget is the global cap — a no-op
    }
    return bindings.get(magic);
  }

  /**
   * Plan B / B3 — DARK dispatch API: not called from {@code FullNodeMain}, {@code NodeConfig}, or
   * any CLI flag, and ships that way. Let this listener also answer {@code binding.magic()} on the
   * SAME port, served under {@code binding}'s own reader/consumer/callbacks/violations/leiosStore/
   * peerSource. A peer whose proposal names an owned secondary magic is served under it (see {@link
   * #dispatchMagic}); a peer naming neither the primary nor any bound secondary is refused exactly
   * as a single-network listener refuses today — {@code addNetwork} adds tolerance for a peer that
   * lands on the "wrong" port, it does not change what a truly foreign magic gets.
   *
   * <p>The one real cost of sharing a port this way: the PRE-handshake accept/DoS budget
   * (connection slots, per-IP caps, the handshake deadline) is spent before the peer's proposal
   * reveals which magic it wants, so it is necessarily shared across every network this listener
   * answers. That is why one-listener-per-network stays the default and this method is never called
   * in production — see the class javadoc's "Multi-network dispatch" section.
   *
   * @throws IllegalArgumentException if {@code binding.magic()} is this listener's primary network,
   *     or a magic already bound (including re-adding the same secondary)
   */
  public void addNetwork(NetworkBinding binding) {
    long magic = binding.magic();
    if (magic == this.networkMagic) {
      throw new IllegalArgumentException(
          "network magic " + magic + " is already this listener's primary network");
    }
    if (bindings.putIfAbsent(magic, binding) != null) {
      throw new IllegalArgumentException("network magic " + magic + " is already bound");
    }
  }

  /**
   * Plan B / B3 — which network's rules should decide an already-received proposal. Scans
   * highest-to-lowest version (mirroring {@link HandshakeServer#decide}'s own preference order) and
   * returns the first offered magic this listener owns, primary or a magic added via {@link
   * #addNetwork}. DO NOT turn this into a set intersection: the descending scan is what lets the
   * primary win when the proposal names it at a HIGHER version than a secondary it also offers —
   * losing that order would silently prefer the wrong network on a dual-stack peer. A proposal
   * naming no owned magic falls back to the primary, so the ensuing {@code decide} call refuses
   * EXACTLY as a single-network listener refuses today — no new refusal path: a magic mismatch is
   * {@code MsgRefuse(Refused(version, reason))} (wire code 2, naming the greatest common version
   * and the reason), while {@code MsgRefuse(VersionMismatch)} (wire code 0) is only ever sent when
   * no version number is common at all.
   */
  private long dispatchMagic(NavigableMap<Integer, VersionData> proposal) {
    for (var e : proposal.descendingMap().entrySet()) {
      long m = e.getValue().networkMagic();
      if (m == networkMagic || bindings.containsKey(m)) {
        return m;
      }
    }
    return networkMagic; // no match: refuse EXACTLY as today
  }

  /**
   * #131: advertise PeerSharing + serve the responder, sharing up to {@code n} of {@code
   * peerSource}'s peers. The caller is responsible for the PS-1 public-only filter on what it
   * shares.
   */
  public void servePeerSharing(IntFunction<List<PeerAddress>> peerSource) {
    this.peerSource = peerSource;
  }

  /**
   * Route inbound peer protocol violations through {@code violations} (handshake refusals,
   * malformed / out-of-protocol messages from the served responders). The default is {@link
   * ProtocolViolationLog#shared()}; the node passes its own log so all violation counts aggregate.
   */
  public void violationLog(ProtocolViolationLog violations) {
    this.violations = violations;
  }

  /**
   * Route each served TxSubmission2 session through {@code ingest} instead of {@link
   * TxIngestActivity#shared()}. The default is {@code shared()}; the node passes its own registry
   * so tx-ingest liveness aggregates across every server.
   */
  public void ingestActivity(TxIngestActivity ingest) {
    this.ingest = ingest;
  }

  /** Shorten the handshake read timeout (ms) — package-private, for tests. */
  void handshakeTimeoutMillis(int ms) {
    this.handshakeTimeoutMillis = ms;
  }

  /** Shorten the total handshake deadline (ms) — package-private, for tests. */
  void handshakeDeadlineMillis(int ms) {
    this.handshakeDeadlineMillis = ms;
  }

  /** Shorten the steady-state (post-handshake) read timeout (ms) — package-private, for tests. */
  void steadyStateReadTimeoutMillis(int ms) {
    this.steadyStateReadTimeoutMillis = ms;
  }

  /**
   * Also serve the <b>Leios relay</b> responders ({@code DemoLeiosNotify} mux 18 + {@code
   * DemoLeiosFetch} mux 19) from {@code store} to each inbound peer — bean as a dial-able Leios
   * relay (participation Level 1). Returns {@code this} for chaining. Off until set.
   */
  public RelayServer leiosRelay(LeiosServable store) {
    return leiosRelay(store, WireGeneration.W36);
  }

  /**
   * As {@link #leiosRelay(LeiosServable)}, speaking {@code wire}'s LeiosNotify and LeiosFetch. The
   * no-argument form speaks {@link WireGeneration#W36}, which is what a caller that has not learned
   * the armed generation already did.
   */
  public RelayServer leiosRelay(LeiosServable store, WireGeneration wire) {
    // The wire is published first. A connection that observes the new store then observes this
    // wire: the two volatile writes are ordered, so it cannot serve the new store on the old
    // generation's tags.
    this.leiosWire = java.util.Objects.requireNonNull(wire, "wire");
    this.leiosStore = store;
    return this;
  }

  /** The generation {@link #leiosRelay(LeiosServable, WireGeneration)} last set. */
  public WireGeneration leiosWire() {
    return leiosWire;
  }

  /**
   * Whether {@link #leiosRelay} has wired a store — observability for a heartbeat/status line, and
   * a test seam. A blocking, no-data LeiosNotify/LeiosFetch hold (an <b>empty</b> store; task #26,
   * {@code lode/plan/relay-leios-notify-fetch-serving.md}) is deliberately wire-indistinguishable
   * from an unserviced protocol — {@code waitForever} sanctions "reply when ready, never otherwise"
   * as the legal steady state — so a caller that needs to confirm the wiring itself (rather than
   * infer it from peer behavior) reads this instead.
   */
  public boolean leiosRelayConfigured() {
    return this.leiosStore != null;
  }

  public RelayServer(int port, long networkMagic, ChainReader reader) throws IOException {
    this(port, networkMagic, reader, null);
  }

  /**
   * As {@link #RelayServer(int, long, ChainReader)}, but also runs the TxSubmission2 consumer on
   * each peer — pulling the peer's mempool transactions into {@code txConsumer}.
   */
  public RelayServer(int port, long networkMagic, ChainReader reader, TxConsumer txConsumer)
      throws IOException {
    this(port, networkMagic, reader, txConsumer, (base, peer) -> base);
  }

  /**
   * As above, plus a per-peer reader decorator {@code (base, peer) -> reader}: the caller wraps the
   * served {@link ChainReader} per connection (e.g. node-app's diffusion logging/timing). The
   * default is identity — a passive observer, which serves an empty chain, passes it.
   */
  public RelayServer(
      int port,
      long networkMagic,
      ChainReader reader,
      TxConsumer txConsumer,
      BiFunction<ChainReader, String, ChainReader> perPeerReader)
      throws IOException {
    this(port, networkMagic, reader, txConsumer, perPeerReader, peer -> {}, peer -> {});
  }

  /**
   * As above, plus the connection-lifecycle callbacks {@code onPeerConnected} / {@code
   * onPeerDisconnected}, each passed the peer label. node-app uses them to register/unregister a
   * chain consumer keyed by the connection id (consumer observability, #48); the default no-op
   * leaves every other caller unchanged.
   */
  public RelayServer(
      int port,
      long networkMagic,
      ChainReader reader,
      TxConsumer txConsumer,
      BiFunction<ChainReader, String, ChainReader> perPeerReader,
      Consumer<String> onPeerConnected,
      Consumer<String> onPeerDisconnected)
      throws IOException {
    this(
        port,
        networkMagic,
        reader,
        txConsumer,
        perPeerReader,
        onPeerConnected,
        onPeerDisconnected,
        MAX_CONNECTIONS,
        false);
  }

  /**
   * As the 7-arg overload, plus #96 {@code expectProxyHeader}: expect a PROXY protocol header on
   * the accept path (this listener sits behind a load balancer configured to prepend one) so a
   * forwarded peer's real client IP becomes its label. Because every proxied external peer shares
   * the one balancer socket source at accept time, the socket-level per-IP cap is waived for the
   * balancer source (the same waiver a WG/SSH forwarder gets), while the real client IP recovered
   * from a {@code Proxied} header is tracked against {@link #MAX_CONNECTIONS_PER_IP} (counted via
   * {@link #proxiedPerIpOverCapCount()} and refused when {@link #enforceProxiedPerIpCap(boolean)}
   * is enabled). {@code false} is identical to the 7-arg overload.
   */
  public RelayServer(
      int port,
      long networkMagic,
      ChainReader reader,
      TxConsumer txConsumer,
      BiFunction<ChainReader, String, ChainReader> perPeerReader,
      Consumer<String> onPeerConnected,
      Consumer<String> onPeerDisconnected,
      boolean expectProxyHeader)
      throws IOException {
    this(
        port,
        networkMagic,
        reader,
        txConsumer,
        perPeerReader,
        onPeerConnected,
        onPeerDisconnected,
        MAX_CONNECTIONS,
        expectProxyHeader,
        expectProxyHeader);
  }

  /**
   * As the canonical constructor below, but with {@code expectProxyHeader = false} (the socket
   * address is the peer identity). Every pre-#96 caller routes here, so their behaviour is
   * unchanged.
   */
  public RelayServer(
      int port,
      long networkMagic,
      ChainReader reader,
      TxConsumer txConsumer,
      BiFunction<ChainReader, String, ChainReader> perPeerReader,
      Consumer<String> onPeerConnected,
      Consumer<String> onPeerDisconnected,
      int maxConnections,
      boolean forwardedInbound)
      throws IOException {
    this(
        port,
        networkMagic,
        reader,
        txConsumer,
        perPeerReader,
        onPeerConnected,
        onPeerDisconnected,
        maxConnections,
        forwardedInbound,
        false);
  }

  /**
   * The canonical constructor. {@code maxConnections} (#63) is the global inbound cap — a
   * multi-pool producer passes {@code max(256, poolCount × MAX_CONNECTIONS_PER_IP)} so its many
   * registered relays are not squeezed out; {@code forwardedInbound} (#63) waives the per-IP
   * eclipse cap when the inbound surface arrives behind a WG/SSH forwarder that collapses every
   * peer to one source IP (the same waiver loopback already gets). {@code expectProxyHeader} (#96)
   * turns on PROXY-protocol parsing at accept, so a balancer-proxied external peer's real client IP
   * becomes its peer label. All default ({@code 256}, {@code false}, {@code false}) via the
   * back-compat overloads above, so every existing caller is unchanged.
   */
  public RelayServer(
      int port,
      long networkMagic,
      ChainReader reader,
      TxConsumer txConsumer,
      BiFunction<ChainReader, String, ChainReader> perPeerReader,
      Consumer<String> onPeerConnected,
      Consumer<String> onPeerDisconnected,
      int maxConnections,
      boolean forwardedInbound,
      boolean expectProxyHeader)
      throws IOException {
    this(
        port,
        networkMagic,
        reader,
        txConsumer,
        perPeerReader,
        onPeerConnected,
        onPeerDisconnected,
        maxConnections,
        forwardedInbound,
        expectProxyHeader,
        null);
  }

  /**
   * As the canonical constructor, listening on {@code bindAddress} instead of every interface
   * ({@code null} keeps the wildcard bind, the historical behaviour). A loopback address keeps the
   * port off the network and, on platforms where a specific-address bind can take a port from a
   * wildcard listener, out of reach of another process's bind to it (L3).
   */
  public RelayServer(
      int port,
      long networkMagic,
      ChainReader reader,
      TxConsumer txConsumer,
      BiFunction<ChainReader, String, ChainReader> perPeerReader,
      Consumer<String> onPeerConnected,
      Consumer<String> onPeerDisconnected,
      int maxConnections,
      boolean forwardedInbound,
      boolean expectProxyHeader,
      java.net.InetAddress bindAddress)
      throws IOException {
    this(
        bindAddress == null ? new ServerSocket(port) : new ServerSocket(port, 50, bindAddress),
        networkMagic,
        reader,
        txConsumer,
        perPeerReader,
        onPeerConnected,
        onPeerDisconnected,
        maxConnections,
        forwardedInbound,
        expectProxyHeader);
  }

  /**
   * Canonical constructor — package-private {@link ServerSocket}-injecting overload. A test
   * supplies a ServerSocket whose {@code accept()} (or the accepted socket) can be made to throw a
   * {@link RuntimeException} in the per-iteration cap path ({@code
   * Regression_101_server_accept_runtime_exception}) to prove {@link #acceptLoop} treats it as
   * recoverable — log + brief back-off + keep listening — rather than letting it kill this net's
   * public fan-out accept thread. In the unified preview+preprod+leios JVM one net's accept-path
   * hiccup must never drop another net's peers (#101 A3).
   */
  RelayServer(
      ServerSocket serverSocket,
      long networkMagic,
      ChainReader reader,
      TxConsumer txConsumer,
      BiFunction<ChainReader, String, ChainReader> perPeerReader,
      Consumer<String> onPeerConnected,
      Consumer<String> onPeerDisconnected,
      int maxConnections,
      boolean forwardedInbound,
      boolean expectProxyHeader) {
    this.serverSocket = serverSocket;
    this.networkMagic = networkMagic;
    this.reader = reader;
    this.txConsumer = txConsumer;
    this.perPeerReader = perPeerReader;
    this.onPeerConnected = onPeerConnected;
    this.onPeerDisconnected = onPeerDisconnected;
    this.maxConnections = Math.max(1, maxConnections);
    this.forwardedInbound = forwardedInbound;
    this.expectProxyHeader = expectProxyHeader;
    this.connectionSlots = new Semaphore(this.maxConnections);
    this.ingressBudget =
        new MuxIngressBudget(MuxIngressBudget.defaultForConnections(this.maxConnections));
    this.effectiveMaxConnections =
        this.maxConnections; // no shedding until the governor drives it down
    // Plan B (dispatch): register the primary network so `bindings` always names every magic this
    // listener owns. Reads still go through effectiveBinding(networkMagic), which rebuilds this
    // entry fresh (overlaying the live volatiles) rather than returning this stored copy — see its
    // javadoc.
    this.bindings.put(
        networkMagic,
        new NetworkBinding(
            networkMagic,
            reader,
            txConsumer,
            perPeerReader,
            onPeerConnected,
            onPeerDisconnected,
            this.violations,
            this.ingest,
            this.leiosStore,
            this.peerSource,
            this.maxConnections)); // B4: no-op budget for the primary — see effectiveBinding
  }

  /** The bound port (useful when constructed with port 0 for an ephemeral port). */
  public int port() {
    return serverSocket.getLocalPort();
  }

  /** Inbound connections currently being served (for observability/heartbeats). */
  public int activeConnections() {
    return maxConnections - connectionSlots.availablePermits();
  }

  /** The hard global inbound ceiling (#63) — {@link #MAX_CONNECTIONS} unless scaled up. */
  @Override
  public int maxConnections() {
    return maxConnections;
  }

  /** The memory governor's current soft cap on future accepts (defaults to the hard ceiling). */
  public int effectiveMaxConnections() {
    return effectiveMaxConnections;
  }

  /**
   * NET-1: the listener-wide inbound backlog budget every accepted connection reports to. Sized
   * from the connection cap, so a scaled producer scales its budget with it.
   */
  public MuxIngressBudget ingressBudget() {
    return ingressBudget;
  }

  /**
   * Set the soft cap on future accepts (memory governor). Clamped to {@code [1, maxConnections]} —
   * it can throttle inbound but never admit past the hard ceiling.
   */
  @Override
  public void setEffectiveMaxConnections(int n) {
    this.effectiveMaxConnections = Math.max(1, Math.min(n, maxConnections));
  }

  /**
   * NET-3: wrap one connection's served reader so a peer parked at our tip is visible to the
   * listener. The ChainSync responder brackets the park with {@code onAwaitTip} / {@code
   * onTipAvailable}; those mark and unmark the connection's mux label in {@link #parkedAtTip}.
   * Keyed by the mux label (not the raw peer string) so eviction resolves the live connection.
   */
  private ChainReader trackParkedAtTip(ChainReader delegate, String peer) {
    String label = muxInboundLabel(peer);
    return new ParkedAtTipReader(
        delegate, () -> parkedAtTip.put(label, System.nanoTime()), () -> parkedAtTip.remove(label));
  }

  /**
   * NET-3: close the longest tip-parked connection, oldest park first. Entries whose connection is
   * already gone are pruned, never closed. Returns 1 when a live connection was closed, else 0.
   * Called when the connection semaphore is full and a newcomer arrives: without it, a handful of
   * synced peers answering KeepAlive hold every inbound slot forever.
   */
  int evictLongestParkedAtTip() {
    // Single allocation-free pass: prune entries whose connection is already gone, and remember
    // the oldest live one. Ties keep the first encountered, as the old sort did.
    String oldestKey = null;
    long oldestTime = Long.MAX_VALUE;
    for (Map.Entry<String, Long> entry : parkedAtTip.entrySet()) {
      if (activeMuxesByLabel.get(entry.getKey()) == null) {
        parkedAtTip.remove(entry.getKey(), entry.getValue());
      } else if (entry.getValue() < oldestTime) {
        oldestTime = entry.getValue();
        oldestKey = entry.getKey();
      }
    }
    if (oldestKey == null) {
      return 0;
    }
    return closeIfStillParked(oldestKey, oldestTime) ? 1 : 0;
  }

  /**
   * AD118: close {@code key}'s connection only if it is STILL parked at the same park instant the
   * scan saw. A peer that unparked (or re-parked) since the scan is active, so it is spared. The
   * residual window between this re-check and {@code close()} cannot vanish without a lock, but it
   * no longer spans the whole scan. Returns whether a connection was closed.
   */
  boolean closeIfStillParked(String key, long parkedAt) {
    Mux victim = activeMuxesByLabel.get(key);
    Long current = parkedAtTip.get(key);
    if (victim == null || current == null || current != parkedAt) {
      parkedAtTip.remove(key, parkedAt);
      return false;
    }
    victim.close();
    parkedAtTip.remove(key, parkedAt);
    parkedEvictions.incrementAndGet();
    return true;
  }

  /** AD118 test seam: a snapshot of the parked-at-tip map (mux label to park-start nanos). */
  Map<String, Long> parkedAtTipSnapshot() {
    return Map.copyOf(parkedAtTip);
  }

  /** NET-3: how many tip-parked connections were evicted to admit newcomers. */
  public long parkedEvictions() {
    return parkedEvictions.get();
  }

  /** NET-3: current tip-parked connection count (observability / test seam). */
  int parkedAtTipCount() {
    return parkedAtTip.size();
  }

  /**
   * Close live connections until at most {@code target} remain, so their per-connection native
   * socket + mux buffers are reclaimed immediately (the memory governor's active shed under RSS
   * pressure). A no-op at/below {@code target}. Closing a mux makes every responder on it observe
   * {@code channel.isOpen()==false} and exit, and serve()'s finally unregisters it + releases its
   * slot — so the drop is asynchronous; {@link #activeConnections()} settles to the target shortly
   * after. Returns the number of connections closed.
   */
  @Override
  public int shedExcess(int target) {
    int toClose = activeConnections() - Math.max(0, target);
    if (toClose <= 0) {
      return 0;
    }
    int closed = 0;
    for (Mux mux : activeMuxes) { // weakly-consistent iteration; mux.close() is idempotent
      if (closed >= toClose) {
        break;
      }
      mux.close();
      closed++;
    }
    // Connections that hold a slot but have not registered a mux yet: closing the socket ends
    // serve(), whose finally releases the slot.
    for (Socket socket : preMuxSockets) {
      if (closed >= toClose) {
        break;
      }
      closeQuietly(socket);
      closed++;
    }
    return closed;
  }

  /** Begin accepting connections on a virtual thread. */
  public void start() {
    synchronized (lifecycleLock) {
      if (!running) {
        throw new IllegalStateException("relay server is closed");
      }
      if (acceptTask != null) {
        return;
      }
      Thread task =
          Thread.ofVirtual()
              .name("relay-accept")
              // WS78: node-wide. The loop keeps listening through an IOException or a
              // RuntimeException (A3, #101); anything else halts the node (NodeFatal).
              .uncaughtExceptionHandler(NodeFatal.HANDLER)
              .unstarted(
                  () -> {
                    try {
                      acceptLoop();
                    } finally {
                      synchronized (lifecycleLock) {
                        if (acceptTask == Thread.currentThread()) {
                          acceptTask = null;
                        }
                      }
                    }
                  });
      acceptTask = task;
      task.start();
    }
  }

  private void acceptLoop() {
    while (running) {
      // ZD51: what this iteration holds, so the recovery path below can give it back. A permit,
      // a per-IP count and the socket are owned by the iteration until startConnectionTask returns.
      Socket socket = null;
      boolean slotHeld = false;
      boolean ipHeld = false;
      try {
        socket = serverSocket.accept();
        // MUX-7: bound concurrent connections. Beyond the cap, refuse (close) the socket rather
        // than
        // spawning unbounded per-connection threads/buffers.
        if (!connectionSlots.tryAcquire()) {
          evictLongestParkedAtTip(); // NET-3: a newcomer arrived; retire the longest-idle parked
          // peer first
          refusedAtCap.incrementAndGet();
          recordRefusal("at connection cap " + maxConnections, socket.getInetAddress());
          closeQuietly(socket);
          continue;
        }
        slotHeld = true;
        // Memory-governor soft cap: even with a free hard slot, refuse if serving this peer would
        // push
        // us past the governor's current effective cap (lowered under RSS pressure to hold the
        // fan-out
        // under the kill line). activeConnections() already counts the slot just acquired.
        if (activeConnections() > effectiveMaxConnections) {
          slotHeld = false;
          connectionSlots.release();
          closeQuietly(socket);
          continue;
        }
        // Per-IP cap: one source must not monopolise the inbound surface (eclipse / flood).
        if (!tryAcquireIp(socket.getInetAddress())) {
          refusedPerIp.incrementAndGet();
          recordRefusal("per-IP cap " + MAX_CONNECTIONS_PER_IP, socket.getInetAddress());
          slotHeld = false;
          connectionSlots.release();
          closeQuietly(socket);
          continue;
        }
        ipHeld = true;
        startConnectionTask(socket);
      } catch (IOException | RuntimeException e) {
        releaseAbandonedAccept(socket, slotHeld, ipHeld);
        if (!running || serverSocket.isClosed()) {
          return; // intentional shutdown (close() set running=false and closed the socket)
        }
        // A3 (#101): a transient accept() error OR a RuntimeException in the per-iteration cap
        // bookkeeping (per-IP map ops, an unexpected socket-address failure) must never silently
        // kill this net's public fan-out accept thread — in the unified preview+preprod+leios JVM
        // that would drop one net's peers entirely. Log, back off briefly (bound a hot-spin on a
        // persistent accept error such as EMFILE from a sibling net's churn), and keep listening;
        // only the close flag exits the loop.
        LOG.log(System.Logger.Level.WARNING, "relay: accept failed, continuing to listen: " + e);
        try {
          Thread.sleep(100);
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          return; // interrupted while backing off — treat as shutdown
        }
      }
    }
  }

  /**
   * Give back what an accept iteration took before it failed (ZD51): the connection permit, the
   * per-IP count and the socket. Without this each such fault shrank the inbound surface by one
   * slot for the life of the process. Safe on a half-built socket: a throwing address getter only
   * skips the per-IP release.
   */
  private void releaseAbandonedAccept(Socket socket, boolean slotHeld, boolean ipHeld) {
    if (socket == null) {
      return;
    }
    if (ipHeld) {
      try {
        releaseIp(socket.getInetAddress());
      } catch (RuntimeException unreadable) {
        // the address was readable when the count was taken; nothing more can be done
      }
    }
    if (slotHeld) {
      connectionSlots.release();
    }
    closeQuietly(socket);
  }

  private void startConnectionTask(Socket socket) {
    Thread task =
        Thread.ofVirtual()
            .name("relay-connection")
            // WS78: per-connection. serve() handles IOException/RuntimeException and its finally
            // closes the mux and the socket; an Error is counted and logged with the peer.
            .uncaughtExceptionHandler(
                PeerThreadFailures.endsConnection(
                    "relay-connection", "inbound:" + socket.getRemoteSocketAddress(), socket))
            .unstarted(
                () -> {
                  try {
                    serve(socket);
                  } finally {
                    activeSockets.remove(socket);
                    preMuxSockets.remove(socket);
                    connectionTasks.remove(Thread.currentThread());
                  }
                });
    synchronized (lifecycleLock) {
      if (!running) {
        releaseIp(socket.getInetAddress());
        connectionSlots.release();
        closeQuietly(socket);
        return;
      }
      activeSockets.add(socket);
      preMuxSockets.add(socket);
      connectionTasks.add(task);
      task.start();
    }
  }

  /**
   * Start a responder on a virtual thread that closes {@code mux} on ANY exit (MUX-W2). {@code
   * mux.close()} is idempotent and unblocks every sibling responder parked in {@code receive()}, so
   * the first protocol to end (peer disconnect, a violation that ends its loop, or the egress write
   * watchdog) collapses the whole connection — no half-alive connection, no unbounded join().
   */
  /**
   * HC58 follow-up: a responder body that restarts the responder after the peer ends its
   * mini-protocol cleanly, as upstream's inbound governor does ({@link
   * Responders#runRestartingOnCleanExit}). Every other exit returns, so the surrounding exit policy
   * — {@link #startResponder}'s MUX-W2 collapse, {@link #startNonFatalResponder}'s retired channel
   * — still applies to violations, timeouts, our own faults and disconnects.
   */
  private static Runnable restarting(
      MuxChannel channel,
      String peer,
      String protocol,
      java.util.function.Supplier<? extends Responders.Restartable> factory) {
    return () -> Responders.runRestartingOnCleanExit(channel, peer, protocol, factory);
  }

  /**
   * The Leios responders' body (LeiosNotify 18, LeiosFetch 19): run one protocol instance after
   * another for as long as the link is up, each built fresh by {@code instance}.
   *
   * <p>Upstream restarts every hot mini-protocol on each warm→hot promotion (ouroboros-network
   * {@code 7732e7ec}, {@code PeerStateActions.hs}): the inbound governor restarts a responder that
   * ended cleanly, on demand ({@code InboundGovernor.hs:456-470}, {@code StartOnDemand} at {@code
   * :884}), and each start builds a new server with its own state (ouroboros-consensus {@code
   * d6856cd1}, {@code NodeToNode.hs:1489-1500} calls {@code hLeiosNotifyServer} per start, and
   * {@code NodeToNode/LeiosNotify.hs:197-199} makes a fresh request count and log cursor). A
   * responder that served one hot period and then returned left the channel unanswered for the next
   * one: the peer's {@code RequestNext} and its {@code MsgQuit} got no reply, and after its 300 s
   * {@code deactivateTimeout} the peer dropped the whole connection.
   *
   * <p>Unlike {@link #restarting}, a violation also restarts: the instance still ends and the
   * violation is still recorded ({@code Responders.endOnViolation}), but the peer's next period
   * gets a fresh instance instead of a retired channel. A violation is not fatal to the bearer here
   * (BEAN-ADR-20260817-01, {@link #startNonFatalResponder}), so a retired Leios channel would only
   * turn it into the same 300 s hang. The loop ends when the link ends (the channel closed) or the
   * connection's teardown interrupts this thread. It cannot spin: an instance returns only after
   * the peer sent it a message, the channel closed, or the thread was interrupted.
   */
  private static Runnable restartingLeios(
      MuxChannel channel, String peer, String protocol, Runnable instance) {
    return () -> {
      while (true) {
        instance.run();
        if (!channel.isOpen() || Thread.currentThread().isInterrupted()) {
          return;
        }
        LOG.log(
            System.Logger.Level.DEBUG,
            protocol + ": " + peer + " ended the mini-protocol; responder restarted");
      }
    };
  }

  /**
   * One LeiosNotify protocol instance's subscription: a fresh {@code notificationSource} per
   * instance, closed when the instance ends ({@code DemoLeiosNotifyServer.serve} closes an {@link
   * AutoCloseable} source in its {@code finally}). Per-instance state in the store (vote
   * discipline, announced set, the subscriber's slot in the log and the offer book) therefore
   * starts clean for every hot period, as upstream's does: its client keeps per-instance state too
   * and treats a repeated announcement, offer or vote within one instance as a violation
   * (ouroboros-consensus {@code d6856cd1}, {@code NodeToNode.hs:1474}, {@code
   * LeiosNotify/Client/State.hs:479}).
   *
   * <p>The subscription opens when the instance starts, that is when the previous period ended, so
   * a long warm period can leave it dropped for lag before the peer's first request. A drop before
   * this instance served anything is therefore renewed once: nothing went out yet, so the new
   * subscription cannot repeat anything to the peer. A drop after something went out ends the
   * instance as before; renewing then could repeat a vote or an offer within the instance.
   */
  private static final class PerInstanceNotifySource
      implements DemoLeiosNotifyServer.Source, AutoCloseable {
    private final java.util.function.Supplier<DemoLeiosNotifyServer.Source> subscribe;
    private DemoLeiosNotifyServer.Source current;
    private boolean served;

    PerInstanceNotifySource(java.util.function.Supplier<DemoLeiosNotifyServer.Source> subscribe) {
      this.subscribe = subscribe;
      this.current = subscribe.get();
    }

    @Override
    public DemoLeiosNotify next() throws InterruptedException {
      DemoLeiosNotify next;
      try {
        next = current.next();
      } catch (DemoLeiosNotifyServer.SubscriptionDroppedException dropped) {
        if (served) {
          throw dropped;
        }
        closeSource(current);
        current = subscribe.get();
        next = current.next(); // a second drop before any reply ends the instance
      }
      served = true;
      return next;
    }

    @Override
    public void close() {
      closeSource(current);
    }

    private static void closeSource(DemoLeiosNotifyServer.Source source) {
      if (source instanceof AutoCloseable closeable) {
        try {
          closeable.close();
        } catch (Exception ignored) {
          // best-effort, as DemoLeiosNotifyServer.serve's own release
        }
      }
    }
  }

  private static Thread startResponder(Mux mux, String role, Runnable body) {
    return Thread.ofVirtual()
        // WS78: the finally below already collapses the bearer; the handler also counts and logs a
        // Throwable the responder did not handle (bean_peer_thread_failures_total).
        .uncaughtExceptionHandler(PeerThreadFailures.endsConnection(role, mux))
        .start(
            () -> {
              RESPONDER_TASK.set(true);
              try {
                body.run();
              } finally {
                try {
                  mux.close();
                } finally {
                  RESPONDER_TASK.remove();
                }
              }
            });
  }

  /**
   * Start an <b>additive</b> responder whose exit does NOT tear the bearer down — the deliberate
   * exception to {@link #startResponder}'s MUX-W2 collapse. Used for the non-essential layers on
   * the bearer that also carries block diffusion (ChainSync/BlockFetch): <b>TxSubmission2</b> (a
   * mempool-pull) and the <b>Leios relay</b> responders (LeiosNotify 18 / LeiosFetch 19). A bad
   * message from an untrusted peer ends that loop, but it must cost us at most that mini-protocol
   * on this connection — NEVER block diffusion (on a live Leios-testnet producer this bearer is the
   * egress path forged blocks travel out on). So this responder simply stops, leaving the bearer
   * and its essential responders serving. The bearer still collapses as a unit when an ESSENTIAL
   * responder or the peer ends it (MUX-W2 via {@link #startResponder}).
   *
   * <p>TxSubmission2 is pull-driven by us (the consumer), so a peer whose txs we stop requesting
   * simply idles that mini-protocol. The Leios responders are peer-driven, so a hostile peer CAN
   * keep pushing into the abandoned channel; that is bounded by the per-channel reassembly cap
   * ({@code MuxChannel.MAX_MESSAGE_BYTES}), whose overrun is a framing-integrity violation that
   * tears the connection down (MUX-5) — the same treatment any channel flood gets. The property
   * this buys is the one that matters: a single malformed message no longer kills diffusion.
   *
   * <p><b>A deliberate difference from upstream</b>, which closes the whole bearer on any
   * mini-protocol exception ({@code ouroboros-network-1.2.0.0} {@code
   * framework/lib/Ouroboros/Network/RethrowPolicy.hs:14-18}): BEAN-ADR-20260817-01 ({@code
   * lode/reports/2026-08-17-adversarial-review-post-e39230ff2.md}, "a tx-ingest verdict collapses
   * the whole bearer, including the producer's block-egress path"). Kept by the owner on 2026-10-01
   * (WS81 item 2).
   */
  private static Thread startNonFatalResponder(
      Mux mux, String role, MuxChannel channel, Runnable body) {
    return Thread.ofVirtual()
        // WS78: a RuntimeException ends only this mini-protocol (the documented exception above,
        // BEAN-ADR-20260817-01); an Error ends the connection, as upstream does for any
        // mini-protocol exception.
        .uncaughtExceptionHandler(PeerThreadFailures.endsConnectionOnError(role, mux))
        .start(
            () -> {
              RESPONDER_TASK.set(true);
              try {
                body.run();
              } finally {
                RESPONDER_TASK.remove();
                // HC58: the mini-protocol is over on this connection but the bearer stays up.
                // Retire its channel so what the peer still sends is dropped (and counted against
                // the cap) instead of parked until the cap tears the whole bearer down.
                channel.retire();
              }
            });
  }

  /**
   * N-SINK — the mini-protocol ids this listener will actually start a responder for, resolved from
   * the live wiring.
   *
   * <p>{@link Mux#N2N_PROTOCOLS} is the set an N2N bearer may <em>carry</em>; this is the set we
   * <em>answer</em>. The difference is what a peer could fill and leave: LeiosAnnounce(16) and
   * LeiosBlockNotify(17) are admitted by the N2N set but have no responder on the inbound path at
   * all — bean speaks them only as an outbound client — so each was a 16 MiB buffer a peer could
   * park bytes in and never be read from.
   *
   * <p>Resolved fresh per connection, before the mux is built, and then fixed: the optional
   * responders (tx-submission2, peer-sharing, the Leios pair) depend on wiring an operator may set
   * between construction and {@link #start()}, and on which network answers the handshake, so the
   * set is the UNION over every binding this listener owns. Fixing it up front rather than
   * promoting it after the handshake is deliberate — a promoted allowlist is exactly the N-PROMO
   * race, where a peer pipelines its first mini-protocol SDU behind the handshake and is torn down
   * for it.
   *
   * <p>Handshake, ChainSync, BlockFetch and KeepAlive are unconditional: every accepted connection
   * starts those four.
   */
  private Set<Integer> servedInboundProtocols() {
    Set<Integer> served = new java.util.HashSet<>();
    served.add(MiniProtocolId.HANDSHAKE.number());
    served.add(MiniProtocolId.CHAIN_SYNC.number());
    served.add(MiniProtocolId.BLOCK_FETCH.number());
    served.add(MiniProtocolId.KEEP_ALIVE.number());
    List<NetworkBinding> candidates = new java.util.ArrayList<>(bindings.values());
    candidates.add(effectiveBinding(networkMagic)); // the primary, with its live volatiles overlaid
    for (NetworkBinding binding : candidates) {
      if (binding == null) {
        continue;
      }
      if (binding.txConsumer() != null) {
        served.add(MiniProtocolId.TX_SUBMISSION2.number());
      }
      if (binding.peerSource() != null) {
        served.add(MiniProtocolId.PEER_SHARING.number());
      }
      if (binding.leiosStore() != null) {
        served.add(DemoLeiosNotify.MINI_PROTOCOL_ID);
        served.add(DemoLeiosFetch.MINI_PROTOCOL_ID);
      }
    }
    return Set.copyOf(served);
  }

  private void serve(Socket socket) {
    // The socket IP is the per-IP flow-control key: it is what acceptLoop reserved a slot against
    // (tryAcquireIp) and what the finally releases, so it MUST stay the socket address even when a
    // PROXY header later reveals a different real client IP (releasing a different key would leak /
    // underflow the per-IP table). When a PROXY header reveals a distinct real client IP, a second
    // per-IP slot is acquired for that real client IP and released alongside peerIp in the finally.
    InetAddress peerIp = socket.getInetAddress(); // captured before close (for the per-IP release)
    InetAddress proxiedIp = null;
    // The address egress scheduling ranks this peer by: the socket's, or the real client a trusted
    // PROXY header names.
    InetAddress egressIp = peerIp;
    String peer = "inbound:" + socket.getRemoteSocketAddress();
    // #48: track this connection as a chain consumer only once it has actually handshaked and is
    // serving (set below). Paired with onPeerDisconnected in the finally so it fires exactly once.
    boolean connected = false;
    Mux mux = null;
    // Plan B (dispatch): the binding this connection was served under, so the finally below can
    // call the RIGHT network's onPeerDisconnected. Assigned before the accepted branch can ever
    // set connected=true, so connected==true implies b!=null.
    NetworkBinding b = null;
    try {
      socket.setTcpNoDelay(true);
      socket.setKeepAlive(true); // OS-level dead-peer detection (MUX-3, partial)
      // Slow-loris: bound the time a peer can hold a slot without completing the handshake. Cleared
      // below once a version is agreed, so steady-state idle (ChainSync at tip) is not torn down.
      socket.setSoTimeout(handshakeTimeoutMillis);
      // BEAN-AR2-20260818-16: ONE total budget covers everything this connection does before it is
      // serving — the optional PROXY header AND the handshake. Arming it only at the handshake left
      // the header outside every bound but the (restartable) per-read SO_TIMEOUT, so a dribbled
      // header held a pre-auth slot for days. A non-positive handshakeDeadlineMillis still means
      // "no
      // deadline" on both legs, as it always did for the handshake.
      long connectBudgetNanos = handshakeDeadlineMillis * 1_000_000L;
      long connectStartNanos = System.nanoTime();
      InputStream muxInput = socket.getInputStream();
      // #96: on a load-balanced fan-out, read the PROXY protocol header (v1/v2) before the mux
      // handshake and recover the real client IP for the peer label — otherwise every external peer
      // arrives from the balancer's private-network address, indistinguishable from a sibling (the
      // #89 gauge blind spot). A direct private-network sibling / loopback peer reaches the same
      // listener with no header ⇒ Absent (bytes pushed back) ⇒ keep the socket address; a
      // malformed/truncated/over-long/too-slow header ⇒ reject this connection, logged.
      // N-PXSPOOF: only a TRUSTED FORWARDER may prepend a PROXY header. Parsing it on every inbound
      // socket let any direct peer choose its own identity — and that identity keys the consumer
      // registry (putIfAbsent/remove, so a collision evicts a legitimate peer's entry) and all
      // telemetry attribution. This is the set_real_ip_from rule: from anyone else the header is
      // not
      // read at all and the socket address stays the identity, exactly as on a listener with no
      // PROXY parsing. The peer is not refused — the trust decision is about the header, not the
      // peer — so its header bytes simply reach the mux, where they are an ordinary framing
      // violation, attributable and torn down like any other.
      if (expectProxyHeader && acceptsProxyHeaderFrom(peerIp)) {
        PushbackInputStream pin = new PushbackInputStream(muxInput, ProxyProtocolHeader.PEEK_BYTES);
        muxInput = pin;
        try {
          if (parseProxyHeaderWithin(socket, pin, connectBudgetNanos)
              instanceof ProxyProtocolHeader.Proxied proxied) {
            // The real client endpoint becomes the peer identity for the registry/gauge/logs. Match
            // the `/ip:port` rendering RelayPeerRegistry.hostKey parses (no hostname component).
            peer = "inbound:/" + proxied.source().getHostAddress() + ":" + proxied.sourcePort();
            InetAddress candidateIp = proxied.source();
            egressIp = candidateIp; // the real client ranks for egress, not the forwarder
            if (candidateIp != null && !ipCapKey(candidateIp).equals(ipCapKey(peerIp))) {
              if (tryAcquireIp(candidateIp, false)) {
                proxiedIp = candidateIp;
              } else {
                proxiedPerIpOverCap.incrementAndGet();
                if (enforceProxiedPerIpCap) {
                  refusedPerIp.incrementAndGet();
                  recordRefusal("proxied per-IP cap " + MAX_CONNECTIONS_PER_IP, candidateIp);
                  return;
                }
              }
            }
          }
          // Local (UNKNOWN/LOCAL health check) or Absent (un-proxied sibling / loopback): keep
          // the socket address as the identity, exactly as an un-proxied listener does.
        } catch (ProxyProtocolException e) {
          // SEC-E-3: a malformed PROXY header is a refusal like any cap refusal — counted and
          // summarised, not one WARNING per spoofed connection.
          recordRefusal(
              "malformed PROXY protocol header: " + e.getMessage(),
              socket.getRemoteSocketAddress());
          return; // the finally closes the socket + releases the per-IP/global slots
        }
      }
      // MUX-A2: an inbound N2N peer may only address N2N mini-protocols — an SDU for an N2C
      // protocol (or any other id) is rejected at the framing layer, not buffered into a channel.
      //
      // N-SINK: and only the N2N ids this listener actually RESPONDS to. Mux.N2N_PROTOCOLS admits
      // LeiosAnnounce(16) and LeiosBlockNotify(17), which have no responder anywhere on the inbound
      // path (they exist only as outbound clients), so a peer could fill a 16 MiB reassembly buffer
      // on each and leave it there. The set is resolved per connection from the responders this
      // listener will start, and fixed for the connection's whole life — no promotion, so no
      // N-PROMO-shaped race with a peer that pipelines behind the handshake.
      mux =
          new Mux(
              new StreamBearer(muxInput, socket.getOutputStream()),
              Mux.DEFAULT_WRITE_TIMEOUT_MILLIS,
              servedInboundProtocols());
      mux.sharedIngressBudget(ingressBudget);
      // N-SINK: every mini-protocol here is served through responderChannel — we answer the peer's
      // M=0 requests with M=1 — so an inbound SDU carrying M=1 addresses an initiator channel this
      // bearer never reads. Refuse it at the framing layer instead of buffering into a sink.
      mux.servedRole(Mux.ServedRole.RESPONDER);
      // Egress: meter and, when scheduled, rank this peer by the node-wide policy (no-op without).
      mux.attachEgress(egressIp, null);
      // Register before serving so close() can find and tear down this connection. The `!running`
      // re-check closes the race with a concurrent close(): close() sets running=false then closes
      // every tracked mux, so either it sees ours (and closes it) or we see running==false here
      // (and the finally closes it) — the connection is never left serving after shutdown.
      activeMuxes.add(mux);
      preMuxSockets.remove(socket); // add first: a concurrent shed sees the connection in one set
      if (!running) {
        return; // close() raced us; serve()'s finally unregisters + closes this mux
      }
      mux.peerLabel(muxInboundLabel(peer));
      activeMuxesByLabel.put(mux.peerLabel(), mux);
      mux.start();
      // We are the responder (server) on every mini-protocol: send M=1, receive the peer's M=0.
      // BEAN-AR-20260818-03: bound the handshake by a TOTAL deadline, not only the per-read
      // SO_TIMEOUT set above — a peer that dribbles one byte per read window restarts that timeout
      // forever and parks a global + per-IP slot for hours. See handshakeDeadlineMillis. The
      // handshake gets what the PROXY header above did not already spend of the connection budget
      // (BEAN-AR2-20260818-16); at least one nanosecond, so an exhausted budget fails the handshake
      // immediately rather than silently reverting it to "no deadline".
      MuxChannel handshakeChannel = mux.responderChannel(MiniProtocolId.HANDSHAKE);
      long proposalTimeoutNanos =
          connectBudgetNanos <= 0
              ? 0L
              : Math.max(1L, connectBudgetNanos - (System.nanoTime() - connectStartNanos));
      // Plan B (dispatch): receive the proposal FIRST — the magic it names is only knowable now —
      // then resolve which network answers it. DO NOT dispatch on the port or reorder acceptLoop:
      // the pre-proposal per-connection/per-IP budgets (MUX-7, HS-3) above already applied before
      // this read, exactly as for a single-network listener; only the DECIDE step below differs.
      NavigableMap<Integer, VersionData> proposal =
          HandshakeServer.receiveProposal(handshakeChannel, proposalTimeoutNanos);
      long dispatchMagic = dispatchMagic(proposal);
      b = effectiveBinding(dispatchMagic);
      // B4: the per-network POST-handshake serving sub-budget. The global connectionSlots
      // semaphore and per-IP cap (already spent above, before the magic was even known) are the
      // memory-safety bound for the WHOLE listener and stay the outer gate; this nests strictly
      // inside them and bounds only how many of THIS network's peers we serve concurrently, so an
      // overloaded/misbehaving network on a shared listener cannot starve a sibling's own capacity.
      // Acquired BEFORE decide() — acquiring only after an Accepted would let a peer complete a
      // real handshake for a network we then have no room to serve.
      final int maxServing = b.maxServing(); // local copy: b is reassigned, not lambda-capturable
      Semaphore serving = servingSlots.computeIfAbsent(b.magic(), m -> new Semaphore(maxServing));
      if (!serving.tryAcquire()) {
        // SEC-E-3: a serving-cap refusal is a refusal like any cap refusal — counted and
        // summarised, not one WARNING per refused connection.
        recordRefusal(
            "network magic " + b.magic() + " at its serving cap (" + b.maxServing() + ")", peer);
        // A bare socket close would leave the peer to guess why; refusing with
        // MsgRefuse(VersionMismatch) (wire code 0) is protocol-imperfect for "merely full" — a
        // MsgRefuse(Refused(version, reason)) (wire code 2, via Handshake.refuseRefused) could say
        // so precisely — but the capacity refusal keeps the VersionMismatch shape and a
        // deterministic answer beats silence. This is NOT a peer-attributable violation (it is our
        // own capacity), so unlike the Refused branch below it is only counted, never recorded
        // against the peer.
        List<Integer> supported = new ArrayList<>();
        for (int v = Handshake.MIN_VERSION; v <= HandshakeClient.maxNegotiableVersion(); v++) {
          supported.add(v);
        }
        handshakeChannel.send(Handshake.refuseVersionMismatch(supported));
        return; // the finally below still releases the global + per-IP slots, as today
      }
      try {
        // #131: advertise our PeerSharing willingness (1 when a peerSource is configured, else
        // 0) — captured once here so the advertise and the responder agree for this connection.
        final IntFunction<List<PeerAddress>> sharing = b.peerSource();
        // HS-MAGIC-FALLBACK: the lower-matching-magic tolerance is scoped to a GENUINE
        // multi-network listener (bindings holds more than just the primary, i.e. addNetwork was
        // actually called). A plain node/producer/single-network relay — every listener today,
        // since addNetwork is DARK — gets upstream-exact behaviour: Refused on a magic mismatch,
        // no retry at a lower version. See HandshakeServer#decide's javadoc.
        boolean multiNetwork = bindings.size() > 1;
        // HS-2: the steady timeout must already be in force when the accept hits the wire — the
        // peer's first post-handshake SDU can arrive before we return from decide(), and the
        // ingress read that follows it must not carry the (shorter) handshake timeout. decide()
        // only writes (the proposal was received above), so this does not loosen the handshake
        // read; a refusal restores the handshake timeout below so it still closes promptly.
        socket.setSoTimeout(steadyStateReadTimeoutMillis);
        HandshakeResult handshake =
            HandshakeServer.decide(
                handshakeChannel,
                proposal,
                b.magic(),
                Handshake.MIN_VERSION,
                HandshakeClient.maxNegotiableVersion(),
                sharing != null ? 1 : 0,
                multiNetwork);
        if (!(handshake instanceof HandshakeResult.Accepted)) {
          socket.setSoTimeout(handshakeTimeoutMillis); // refused: the handshake window governs
        }
        if (handshake instanceof HandshakeResult.Accepted accepted) {
          // HS-2: bound how long a now-silent peer may hold this slot (was 0 = infinite). A
          // protocol-compliant peer sends periodic KeepAlives, so a healthy idle peer is not torn
          // down; only one that goes wholly silent is reaped. The steady timeout was applied
          // before the accept was written. See steadyStateReadTimeoutMillis.
          // SEC-E-3: a scanner sweeping the port drives one line per connect — rate-limited.
          logChurn(
              "handshake-ok",
              System.Logger.Level.INFO,
              String.format(
                  "🤝 [diffuse] %s handshake OK (v%d, magic %d) — serving our chain",
                  peer, accepted.version(), b.magic()));
          // Per-peer reader decorator (default identity): lets a caller wrap the served reader per
          // connection — node-app logs/times diffusion here; a passive observer passes identity.
          ChainReader decorated = b.reader();
          try {
            decorated = b.perPeerReader().apply(b.reader(), peer);
          } catch (RuntimeException decoratorFault) {
            // AD119: the node's own decorator misbehaving is not the peer's protocol violation;
            // serve the undecorated reader and carry on.
            LOG.log(
                System.Logger.Level.WARNING,
                "perPeerReader decorator failed for " + peer + "; serving the plain reader",
                decoratorFault);
          }
          ChainReader peerReader = trackParkedAtTip(decorated, peer);
          // #48: now a tracked chain consumer (handshake done, about to serve). Keyed by the peer
          // label (the connection/session id) — never the IP, which is 127.0.0.1 for every
          // tunnelled
          // peer. Best-effort: a callback fault must never break serving.
          connected = true;
          try {
            b.onPeerConnected().accept(peer);
          } catch (RuntimeException ignored) {
            // observability callback misbehaved — ignore, never break diffusion
          }
          // MUX-W2: each responder runs on a virtual thread that closes the mux on ANY exit, so a
          // single responder ending (clean disconnect, a peer protocol violation that ends its
          // loop,
          // or the egress write watchdog closing the bearer) tears the whole connection down and
          // unblocks every sibling parked in receive() — rather than leaving a half-alive
          // connection
          // with the serving thread stuck in an unbounded join() and the slot held.
          final Mux liveMux = mux;
          // Captured once per connection so every served responder attributes a peer violation to
          // this
          // peer through the same sink (the owner directive: adversary actions attributable).
          final ProtocolViolationLog vlog = b.violations();
          // HC58 follow-up: the restartable responders' factories capture these (peer and b are
          // reassigned during the handshake, so they are not effectively final).
          final String servedPeer = peer;
          final NetworkBinding servedBinding = b;
          Thread chainSync =
              startResponder(
                  liveMux,
                  "chainsync-server",
                  restarting(
                      liveMux.responderChannel(MiniProtocolId.CHAIN_SYNC),
                      servedPeer,
                      "chain-sync",
                      () ->
                          new ChainSyncServer(
                              liveMux.responderChannel(MiniProtocolId.CHAIN_SYNC),
                              peerReader,
                              servedPeer,
                              vlog)));
          Thread blockFetch =
              startResponder(
                  liveMux,
                  "blockfetch-server",
                  () ->
                      new BlockFetchServer(
                              liveMux.responderChannel(MiniProtocolId.BLOCK_FETCH),
                              peerReader,
                              servedPeer,
                              vlog,
                              BlockFetchSendObservers.forPeer(servedPeer))
                          .runRestartingOnCleanExit());
          // Always answer KeepAlive so peers' liveness probes are echoed and they do not drop us.
          Thread keepAlive =
              startResponder(
                  liveMux,
                  "keepalive-server",
                  restarting(
                      liveMux.responderChannel(MiniProtocolId.KEEP_ALIVE),
                      servedPeer,
                      "keep-alive",
                      () ->
                          new KeepAliveServer(
                              liveMux.responderChannel(MiniProtocolId.KEEP_ALIVE),
                              servedPeer,
                              vlog)));
          // When a tx sink is configured, also run the TxSubmission2 consumer (responder): pull the
          // peer's mempool transactions into it. The peer's provider (initiator) drives the supply.
          // NON-FATAL (startNonFatalResponder): tx-submission2 is additive — a bad tx from a peer
          // (or
          // a genuine tx-sub protocol violation) must drop only this mini-protocol, never the block
          // diffusion (ChainSync/BlockFetch) multiplexed on the same bearer. Contrast the essential
          // responders above, which collapse the whole connection on exit (MUX-W2).
          Thread txSubmission =
              b.txConsumer() == null
                  ? null
                  : startNonFatalResponder(
                      liveMux,
                      "txsub2-server",
                      liveMux.responderChannel(MiniProtocolId.TX_SUBMISSION2),
                      restarting(
                          liveMux.responderChannel(MiniProtocolId.TX_SUBMISSION2),
                          servedPeer,
                          "tx-submission2",
                          () ->
                              new TxSubmission2Server(
                                  liveMux.responderChannel(MiniProtocolId.TX_SUBMISSION2),
                                  servedBinding.txConsumer(),
                                  servedPeer,
                                  vlog,
                                  servedBinding.ingest(),
                                  TxSubmission2Server.IdlePolicy.defaults(),
                                  // BEAN-AR-20260818-17: the class documents onDead as the owner's
                                  // decision point, and this site left it unwired — so a conviction
                                  // removed an ingest source with no trace but a stderr line. This
                                  // is an INBOUND link: the peer owns the redial, so we
                                  // deliberately do not restart a session judged dead (that is how
                                  // a conviction loop starts). We record it, so the loss is
                                  // attributable instead of looking like ordinary churn. Only a
                                  // CLEAN end — the peer's MsgDone — restarts the responder (HC58
                                  // follow-up).
                                  servedBinding.ingest()::recordConviction)));
          // #131: honour the PeerSharingEnabled advertisement — serve the responder so a peer can
          // query our public peers (and we stay a valid peer-sharing source, not a dead protocol).
          // NON-FATAL (ZD7): like tx-submission2, peer sharing is additive. One violation from an
          // inbound peer must end only this mini-protocol, never the ChainSync/BlockFetch/KeepAlive
          // diffusion multiplexed on the same bearer; a legal MsgDone restarts the responder (HC58
          // follow-up, upstream's inbound governor).
          Thread peerSharing =
              sharing == null
                  ? null
                  : startNonFatalResponder(
                      liveMux,
                      "peersharing-server",
                      liveMux.responderChannel(MiniProtocolId.PEER_SHARING),
                      restarting(
                          liveMux.responderChannel(MiniProtocolId.PEER_SHARING),
                          servedPeer,
                          "peer-sharing",
                          () ->
                              new PeerSharingServer(
                                  liveMux.responderChannel(MiniProtocolId.PEER_SHARING),
                                  sharing,
                                  servedPeer,
                                  vlog)));
          // Leios relay (participation Level 1): when a store is configured, also serve the EB
          // layer —
          // LeiosNotify (offers/votes) + LeiosFetch (EB bodies + txs) — so this peer can pull what
          // we
          // followed.
          // NON-FATAL (startNonFatalResponder), for the same reason as tx-submission2 above: the
          // Leios
          // layer is best-effort and is multiplexed onto the bearer that carries block diffusion.
          // Its
          // demo codecs refuse ANY unknown key (DemoLeios{Fetch,Notify}.decode) and the servers
          // refuse
          // a server-only message, so with the MUX-W2 supervisor a SINGLE malformed Leios message
          // from
          // an untrusted peer collapsed the whole connection — dropping the consensus-critical
          // ChainSync/BlockFetch on the same bearer. A Leios violation must cost us at most the
          // Leios
          // mini-protocols on this connection. The servers attribute the violation to the peer
          // (Responders.endOnViolation) and return, so the drop is logged + counted, not silent.
          // The
          // bearer still collapses as a unit when an ESSENTIAL responder or the peer ends it.
          // Both restart per protocol instance, like the hot responders above (restartingLeios):
          // each instance is a new server, and each LeiosNotify instance a new subscription.
          final LeiosServable relayStore = b.leiosStore();
          final WireGeneration servedWire = leiosWire; // fixed for this connection
          final MuxChannel leiosFetchChannel =
              liveMux.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID);
          final MuxChannel leiosNotifyChannel =
              liveMux.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID);
          Thread leiosFetch =
              relayStore == null
                  ? null
                  : startNonFatalResponder(
                      liveMux,
                      "leios-fetch-server",
                      leiosFetchChannel,
                      restartingLeios(
                          leiosFetchChannel,
                          servedPeer,
                          "leios-fetch",
                          () ->
                              new DemoLeiosFetchServer(
                                      leiosFetchChannel, relayStore, servedPeer, vlog, servedWire)
                                  .serve(() -> true)));
          Thread leiosNotify =
              relayStore == null
                  ? null
                  : startNonFatalResponder(
                      liveMux,
                      "leios-notify-server",
                      leiosNotifyChannel,
                      restartingLeios(
                          leiosNotifyChannel,
                          servedPeer,
                          "leios-notify",
                          () ->
                              new DemoLeiosNotifyServer(
                                      leiosNotifyChannel,
                                      new PerInstanceNotifySource(
                                          () -> relayStore.notificationSource(servedWire)),
                                      servedPeer,
                                      vlog,
                                      servedWire)
                                  .serve(() -> true)));
          chainSync.join(); // all return once any responder closes the mux (MUX-W2)
          blockFetch.join();
          keepAlive.join();
          if (txSubmission != null) {
            txSubmission.join();
          }
          if (peerSharing != null) {
            peerSharing.join();
          }
          if (leiosFetch != null) {
            leiosFetch.join(); // parked in channel.receiveItem() — mux.close() already released it
          }
          if (leiosNotify != null) {
            // Task #26: the notify responder can be parked in Source.next() (LeiosRelayStore's
            // queue.take()) — OFF the mux channel entirely — so mux.close() does NOT unblock it.
            // Interrupt before joining: DemoLeiosNotifyServer.serve() catches InterruptedException
            // and closes its subscription in a finally, so this is a clean exit. Without this, an
            // empty-store relay (every peer parks here) would leak a connection slot on EVERY
            // disconnect-mid-await and exhaust MAX_CONNECTIONS under ordinary churn.
            leiosNotify.interrupt();
            leiosNotify.join();
          }
          // SEC-E-3: churning peers drive one line per disconnect — rate-limited.
          logChurn(
              "disconnect",
              System.Logger.Level.INFO,
              String.format("📥 %s disconnected (was syncing magic %d)", peer, b.magic()));
        } else if (handshake instanceof HandshakeResult.Refused refused && refused.queryReply()) {
          // HC82: a legal N2N-11 version-QUERY probe, answered with MsgQueryReply. Upstream ends
          // that exchange with a query result, not an error (Handshake/Server.hs:38-40 at
          // ouroboros-network 1.2.0.0) — the peer did nothing wrong, so record no violation.
          logChurn(
              "handshake-query",
              System.Logger.Level.INFO,
              String.format("🔎 %s probed our handshake versions (query reply sent)", peer));
        } else if (handshake instanceof HandshakeResult.Refused refused) {
          // The peer's handshake was refused (wrong network magic / no common version / a probe).
          // Attribute it to the peer so it is logged + counted (HE — adversary attributable). B5:
          // magic attribution already flows through here unchanged — decide()'s Refused.reason()
          // names the magic it was asked to match (b.magic(), i.e. the dispatched network, or the
          // primary when dispatchMagic found no owned match) alongside what the peer offered; no
          // separate dispatch-aware refusal path was added.
          this.violations.record(
              new ProtocolViolation(
                  peer, ProtocolViolationType.HANDSHAKE_REFUSED, refused.reason()));
        }
      } finally {
        serving.release();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt(); // shutdown signal: preserve the interrupt status
    } catch (IOException e) {
      // A peer connection error (typically the peer disconnecting) — drop just this connection;
      // the finally closes the mux + socket. Do not interrupt this serving thread. A one-line trace
      // distinguishes a genuine I/O fault (e.g. a malformed message) from a clean disconnect.
      // SEC-E-3: a flapping peer drives one line per drop — rate-limited.
      logChurn(
          "connection-dropped",
          System.Logger.Level.WARNING,
          "relay peer connection dropped: "
              + (e.getMessage() != null ? e.getMessage() : e.toString()));
    } catch (RuntimeException e) {
      // The handshake/serve threw unchecked — almost always the peer closing channel 0 before it
      // sent a proposal: a port probe / HTTP scanner on the public relay endpoint (the mux already
      // classified + quietly dropped its non-protocol SDU). Stay silent for that expected junk
      // symptom; surface anything else as a structured, peer-attributable violation (a malformed
      // handshake / oversized SDU / out-of-protocol message that surfaced before a server's own
      // catch) so it is logged + counted. This catch also stops an uncaught MuxException spamming
      // the virtual thread.
      // L-08: classify by the typed marker, not a message substring. A clean close of the
      // handshake channel (protocol id 0) is the ordinary teardown symptom, not a violation.
      boolean handshakeChannelClosed =
          e instanceof com.zw3rk.bean.network.mux.MuxException me
              && me.closedChannelId() == MiniProtocolId.HANDSHAKE.number();
      if (!handshakeChannelClosed) {
        Responders.endOnViolation(this.violations, peer, "handshake/serve", e);
      }
    } finally {
      try {
        if (mux != null) {
          activeMuxes.remove(mux);
          activeMuxesByLabel.remove(mux.peerLabel(), mux);
          mux.close();
        }
        closeQuietly(socket);
        // #48: drop the consumer (only if it was registered, i.e. handshake succeeded), paired with
        // the connect above so it fires exactly once. Best-effort, before the slot release.
        if (connected) {
          try {
            b.onPeerDisconnected().accept(peer);
          } catch (RuntimeException ignored) {
            // observability callback misbehaved — ignore, never break teardown
          }
        }
      } finally {
        parkedAtTip.remove(muxInboundLabel(peer)); // NET-3: never evict a dead connection
        // WS81 item 4: the slots are shared by every inbound connection. Release them even when
        // the teardown above ends in an Error (it reaches this thread's handler after this), or the
        // slot is lost for good and the listener ends up refusing every peer.
        if (proxiedIp != null) {
          releaseIp(proxiedIp);
        }
        releaseIp(peerIp); // free the per-IP slot
        connectionSlots.release(); // free the connection slot (MUX-7)
      }
    }
  }

  /**
   * PROXY-HEADER-INTERRUPTIBLE — {@link ProxyProtocolHeader#parse(PushbackInputStream, long)} under
   * a watchdog that closes {@code socket} when {@code budgetNanos} expires. The parse checks the
   * budget only before each read, so without the watchdog a sender that stops mid-header holds the
   * read until the per-read {@code SO_TIMEOUT}, and a dribbler is cut up to one read window late.
   * The watchdog ends the blocked read at the budget, as N-SDU's does for an SDU
   * (ouroboros-network's {@code readSocket} runs the SDU under a {@code timeout} for the same
   * reason; it has no PROXY protocol reader of its own). A non-positive budget means no deadline,
   * as before.
   *
   * <p>Whichever of the parse and the watchdog settles first wins (the {@link
   * java.util.concurrent.atomic.AtomicBoolean}), so a header that completes at the deadline is not
   * closed under the handshake that follows. A read ended by the watchdog is reported as the same
   * deadline {@link ProxyProtocolException} the parse's own check throws.
   */
  static ProxyProtocolHeader parseProxyHeaderWithin(
      Socket socket, PushbackInputStream in, long budgetNanos) throws IOException {
    if (budgetNanos <= 0) {
      return ProxyProtocolHeader.parse(in, budgetNanos);
    }
    java.util.concurrent.atomic.AtomicBoolean settled =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    java.util.concurrent.ScheduledFuture<?> watchdog =
        PROXY_HEADER_WATCHDOG.schedule(
            () -> {
              if (settled.compareAndSet(false, true)) {
                closeQuietly(socket); // budget spent mid-header: end the blocked read
              }
            },
            budgetNanos,
            java.util.concurrent.TimeUnit.NANOSECONDS);
    try {
      return ProxyProtocolHeader.parse(in, budgetNanos);
    } catch (IOException e) {
      if (settled.get() && !(e instanceof ProxyProtocolException)) {
        throw new ProxyProtocolException(
            "PROXY header not complete within the connection deadline (socket closed at the"
                + " budget)");
      }
      throw e;
    } finally {
      if (settled.compareAndSet(false, true)) {
        watchdog.cancel(false); // the parse settled first — the watchdog never fires
      }
    }
  }

  /**
   * Mux drop-log identity. Uses the (possibly PROXY-rewritten) {@code peer} label, not the socket
   * address — otherwise teardown stays {@code 127.0.0.1} behind a reverse forward.
   */
  static String muxInboundLabel(String peer) {
    if (peer != null && peer.startsWith("inbound:")) {
      return "in " + peer.substring("inbound:".length());
    }
    return "in " + peer;
  }

  /** Live mux peer labels (drop-log identity) — for tests and {@code /peers}. */
  public List<String> muxPeerLabels() {
    java.util.ArrayList<String> out = new java.util.ArrayList<>();
    for (Mux m : activeMuxes) {
      out.add(m.peerLabel());
    }
    return List.copyOf(out);
  }

  /**
   * Atomically reserve a per-IP slot; {@code false} (no reservation made) when the IP is at cap.
   *
   * <p>The cap is <b>loopback-aware</b>: the inbound tunnel (an {@code ssh -R} reverse forward)
   * terminates <em>every</em> remote peer on {@code 127.0.0.1}, so loopback carries the whole
   * legitimate inbound surface — our ~10 registered relays plus churn — collapsed to a single IP.
   * The per-IP eclipse cap would wrongly throttle that, so loopback is bounded only by the global
   * {@link #maxConnections}. A genuine <em>external</em> IP keeps {@link #MAX_CONNECTIONS_PER_IP}:
   * there, many connections from one source IS the eclipse/flood signal the cap defends against.
   *
   * <p>#63: {@code forwardedInbound} extends the same waiver to a NON-loopback forwarder on the
   * socket-level accept path. The producer's inbound arrives through a WG/SSH forwarder that, like
   * the reverse-SSH tunnel, collapses every remote peer to a single socket source IP — so the
   * socket-level per-IP cap would throttle the whole legitimate surface (the symptom: inbound stuck
   * at ~MAX_CONNECTIONS_PER_IP). When set, the socket source in {@link #acceptLoop()} is bounded
   * only by {@link #maxConnections}; a real client IP later recovered from a PROXY header uses
   * {@code allowForwardedWaiver = false} so external sources still respect {@link
   * #MAX_CONNECTIONS_PER_IP}.
   */
  boolean tryAcquireIp(InetAddress ip) {
    return tryAcquireIp(ip, forwardedInbound);
  }

  private boolean tryAcquireIp(InetAddress ip, boolean allowForwardedWaiver) {
    int cap =
        (allowForwardedWaiver || ip.isLoopbackAddress()) ? maxConnections : MAX_CONNECTIONS_PER_IP;
    boolean[] acquired = {false};
    connectionsPerIp.compute(
        ipCapKey(ip),
        (k, cur) -> {
          int c = cur == null ? 0 : cur;
          if (c < cap) {
            acquired[0] = true;
            return c + 1;
          }
          return c;
        });
    return acquired[0];
  }

  /** Release a per-IP slot, dropping the map entry at zero so the table does not grow unbounded. */
  void releaseIp(InetAddress ip) {
    connectionsPerIp.computeIfPresent(ipCapKey(ip), (k, cur) -> cur <= 1 ? null : cur - 1);
  }

  /** HS-3/RELAY-10 shared cap key: IPv4 exact; IPv6 collapsed to its routed /64 prefix. */
  public static InetAddress ipCapKey(InetAddress ip) {
    byte[] addr = ip.getAddress();
    if (addr.length != 16) {
      return ip; // IPv4 (or any non-16-byte address): key by the exact address
    }
    byte[] prefix = addr.clone();
    java.util.Arrays.fill(prefix, 8, 16, (byte) 0); // zero the 64-bit interface id → the /64 prefix
    try {
      return InetAddress.getByAddress(prefix);
    } catch (java.net.UnknownHostException impossible) {
      return ip; // a 16-byte array is always a valid address; fall back defensively
    }
  }

  private static void closeQuietly(Socket socket) {
    try {
      socket.close();
    } catch (IOException ignored) {
      // best-effort
    }
  }

  @Override
  public void close() {
    Thread accept;
    List<Thread> connections;
    synchronized (lifecycleLock) {
      running = false;
      accept = acceptTask;
      connections = List.copyOf(connectionTasks);
    }
    try {
      serverSocket.close();
    } catch (IOException ignored) {
      // already closed
    }
    // A connection accepted but not yet registered as a mux must also be unblocked.
    activeSockets.forEach(RelayServer::closeQuietly);
    // MUX-W2 shutdown: close every live mux so all responders unblock before their owners join.
    activeMuxes.forEach(Mux::close);
    RuntimeException failure = joinOwned(accept, "accept");
    for (Thread connection : connections) {
      failure = Suppressing.accumulate(failure, joinOwned(connection, "connection"));
    }
    if (ownedTaskCount() != 0) {
      failure =
          Suppressing.accumulate(
              failure, new IllegalStateException("relay server tasks survived close"));
    }
    if (failure != null) {
      throw failure;
    }
  }

  /** Package-private lifecycle assertion for deterministic tests; not a supported API surface. */
  int ownedTaskCount() {
    Thread accept = acceptTask;
    long connections = connectionTasks.stream().filter(Thread::isAlive).count();
    return Math.toIntExact(connections + (accept != null && accept.isAlive() ? 1 : 0));
  }

  /**
   * Whether the caller is one of this server's owned tasks. Provider facades use this to hand
   * callback-triggered shutdown to a separate coordinator instead of self-joining.
   */
  public boolean ownsCurrentTask() {
    Thread current = Thread.currentThread();
    return RESPONDER_TASK.get() || current == acceptTask || connectionTasks.contains(current);
  }

  private static RuntimeException joinOwned(Thread task, String description) {
    if (task == null || task == Thread.currentThread()) {
      return null;
    }
    try {
      task.join(SHUTDOWN_JOIN_MILLIS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return new IllegalStateException("interrupted awaiting relay " + description, interrupted);
    }
    return task.isAlive()
        ? new IllegalStateException("relay " + description + " task survived close")
        : null;
  }
}
