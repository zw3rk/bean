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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveRunner;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * The light relay's <b>topology-(i)</b> upstream side (the M58 NAT answer): instead of dialing the
 * producer, the relay <b>listens</b> and the NAT'd producer <b>dials out</b> to it (NAT-clean) and
 * serves its chain back over that one connection. Per accepted connection the relay is the
 * <em>accepter</em> but runs the chain <b>initiators</b> (it follows) — the serve-on-outbound
 * inversion (ADR-0017): handshake responder, then the {@link RelayAuth} challenge (it must
 * authenticate the dialer as our genuine producer before trusting a byte — option (1): the dialer
 * presents a {@link RelayAuthCert} cold-signed by the pool the relay is configured for), then
 * {@link RelayFollower#syncInto} over the accepted mux into the shared window, plus the inbound-tx
 * provider.
 *
 * <p>An impostor that dials this port but cannot answer the challenge for the configured pool cold
 * vkey is dropped — so a hijack (which would DoS the producer's diffusion) is refused. The relay
 * has no fork choice, so it can never <em>adopt</em> a foreign chain regardless (#52-immune).
 */
final class RelayUpstreamListener implements AutoCloseable {

  /**
   * N2N protocols + the bean-custom relay-auth id — what an upstream connection may address. Both
   * ends must enable the custom id: the relay's accept mux (here) and the producer's dial mux (via
   * {@code Mux.connectTcp(.., UPSTREAM_PROTOCOLS)}); the permissive default rejects ids above
   * {@code MAX_KNOWN_PROTOCOL}.
   */
  static final Set<Integer> UPSTREAM_PROTOCOLS =
      Set.of(
          MiniProtocolId.HANDSHAKE.number(),
          MiniProtocolId.CHAIN_SYNC.number(),
          MiniProtocolId.BLOCK_FETCH.number(),
          MiniProtocolId.TX_SUBMISSION2.number(),
          MiniProtocolId.KEEP_ALIVE.number(),
          MiniProtocolId.RELAY_UPSTREAM_AUTH.number(),
          // SW-2 (#172): the trusted forge-time block PUSH id is always ADMISSIBLE on the
          // authenticated duplex (both ends are bean, upgraded in lockstep), but a handler is only
          // started when the push is enabled (below). Allowing the id when off is inert — nothing
          // is
          // ever sent on it — so it never changes the wire on the default pull path.
          MiniProtocolId.RELAY_BLOCK_PUSH.number());

  /** Pre-auth, the dialer may only negotiate N2N and answer the relay-auth challenge. */
  static final Set<Integer> UPSTREAM_PRE_AUTH_PROTOCOLS =
      Set.of(MiniProtocolId.HANDSHAKE.number(), MiniProtocolId.RELAY_UPSTREAM_AUTH.number());

  private static final int DEFAULT_MAX_ACTIVE_UPSTREAM_CONNECTIONS = 1;
  private static final int DEFAULT_MAX_ACTIVE_UPSTREAM_CONNECTIONS_PER_SOURCE = 1;
  private static final int DEFAULT_HANDSHAKE_AUTH_TIMEOUT_MILLIS = 10_000;
  // RELAY-7: how long a newly-authenticated challenger waits for the preempted incumbent to yield
  // the single serve slot after its mux is closed. The incumbent's parked follow unblocks and its
  // finally releases the permit sub-second once the mux closes, so this is only a safety bound
  // against a wedged teardown — generous, but never unbounded (that would hang the challenger).
  private static final long PREEMPTION_ADMISSION_ACQUIRE_TIMEOUT_MILLIS = 10_000;
  private static final int KEEP_ALIVE_COOKIE = 0x1234;
  // #90: sub-second stall detection on the producer backhaul. The nearest relay answers a KeepAlive
  // in <100ms, so a 1s response deadline is a 10x margin; a 1s probe interval detects a silently
  // stalled / half-open backhaul (the fly edge-proxy deploy race) in ~1-2s — the keepalive prober
  // then closes the mux (below), collapsing the stalled follow far inside the 135s read backstop.
  private static final long BACKHAUL_KEEPALIVE_DEADLINE_MILLIS = 1_000;
  private static final long BACKHAUL_KEEPALIVE_INTERVAL_MILLIS = 1_000;
  // #155 carry-progress watchdog: how long the followed window tip may stay frozen — while the
  // keepalive backhaul stays ALIVE — before the producer follow is torn down to re-establish carry.
  // The #90 keepalive prober only detects a TCP/app-DEAD backhaul; a keepalive-alive-but-chain-
  // frozen link (the producer's serve stalls, or a half-open fly-proxy path trickles keepalives but
  // no blocks) is invisible to it AND to the steady-state socket read timeout (keepalive traffic
  // keeps the shared socket busy, so its per-read idle timeout never fires). Generous by design: a
  // false teardown on a genuinely quiet chain only costs a cheap reconnect that re-anchors to the
  // same tip, whereas a missed stall costs unbounded carry loss (the observed :4003 outage that
  // only
  // a manual `fly machine restart` cleared). This 180 s is the FAST-CHAIN base; RELAY-6 scales it
  // per network via RelayFollowDeadlines in the constructor, because on leios (~100-600 s gaps)
  // even 180 s can false-fire on the quietest stretches (cheap — a re-anchor to the same tip, no
  // window wipe — but still wasteful churn), so leios lifts the deadline generously above its worst
  // gap. Fast Praos nets keep this 180 s unchanged.
  private static final long DEFAULT_PRODUCER_FOLLOW_STALL_DEADLINE_MILLIS = 180_000;
  private static final long DEFAULT_CARRY_WATCHDOG_INTERVAL_MILLIS = 15_000;

  /**
   * Steady-state read backstop applied to the accepted socket <em>after</em> auth (the follow then
   * parks at the tip). A silently-dead backhaul — the fly edge proxy leaves the connection
   * ESTABLISHED-but-dead (no FIN/RST) — must still trip a teardown: a bounded read timeout makes
   * the stalled mux-ingress read throw, which closes every channel, so the parked follow's {@code
   * receive()} unblocks, {@link #serve}'s {@code finally} frees the mux, and the accept loop is
   * ready for the producer's re-dial (topology-(i) can only wait for the producer to re-dial).
   *
   * <p>135 s matches {@link RelayUpstreamClient#READ_TIMEOUT_MILLIS} / {@link
   * com.zw3rk.bean.network.mux.Mux#DEFAULT_READ_TIMEOUT_MILLIS} — generously above the 20 s
   * KeepAlive cadence, so a HEALTHY idle-at-tip follow (the producer answers a keep-alive every 20
   * s and blocks serving) never trips it; only a wholly-silent backhaul is reaped. The prior value
   * was 0 (infinite), which pinned a stalled follow — and its mux + threads — forever.
   */
  private volatile int steadyStateReadTimeoutMillis = 135_000;

  private final ServerSocket serverSocket;
  private final long networkMagic;
  private final byte[] coldVKey; // the pool cold vkey this relay accepts a producer for
  private final WindowedChainReader window;
  private final RelayTxForwarder txForwarder; // nullable ⇒ chain follow only
  private final BooleanSupplier running;
  private final Semaphore admission;
  // RELAY-7 newest-wins: at most ONE challenger authenticates-then-preempts at a time. Bounds
  // pre-auth concurrency to the incumbent + one challenger; a further dial-in while a challenger is
  // in flight is dropped at accept. Distinct from `admission` (the serve slot the winner holds).
  private final Semaphore preemption = new Semaphore(1);
  private final int maxActiveUpstreamConnectionsPerSource;
  private final RelayAuth.Policy authPolicy;
  private final ConcurrentHashMap<InetAddress, Integer> connectionsPerSource =
      new ConcurrentHashMap<>();
  private volatile boolean accepting = true;
  private volatile int handshakeAuthTimeoutMillis = DEFAULT_HANDSHAKE_AUTH_TIMEOUT_MILLIS;
  // SW-2 (#172): whether to run the trusted block-push responder on an authenticated producer
  // dial-in — the fast-path ingest that lets the producer PUSH a forged block straight into this
  // relay's served window (extend-only), instead of the relay having to RollForward-announce +
  // BlockFetch-pull it. Default from the bean.relay.blockPush flag (OFF ⇒ pure pull, byte-for-byte
  // as before). Volatile: set on the main thread, read by the accept/serve threads; package-private
  // setter lets tests drive it without the process flag.
  private volatile boolean blockPushEnabled = RelayBlockPush.enabled();
  // #155 carry-progress watchdog knobs (volatile: set on the main thread, read by the watchdog
  // thread). Package-private setters let tests drive the reap fast without a real-time wait.
  private volatile long producerFollowStallDeadlineMillis =
      DEFAULT_PRODUCER_FOLLOW_STALL_DEADLINE_MILLIS;
  private volatile long carryWatchdogIntervalMillis = DEFAULT_CARRY_WATCHDOG_INTERVAL_MILLIS;
  // Active producer-dial-in muxes, tracked so close() tears them down deterministically. The follow
  // parked at the tip and the TxSubmission2 inbound-tx push then observe channel.isOpen()==false
  // and
  // exit — instead of the tx push busy-spinning once the tx forwarder is closed but its channel
  // lingers open.
  private final Set<Mux> activeMuxes = ConcurrentHashMap.newKeySet();

  RelayUpstreamListener(
      int port,
      long networkMagic,
      byte[] coldVKey,
      WindowedChainReader window,
      RelayTxForwarder txForwarder,
      BooleanSupplier running)
      throws IOException {
    this(
        port,
        networkMagic,
        coldVKey,
        window,
        txForwarder,
        running,
        DEFAULT_MAX_ACTIVE_UPSTREAM_CONNECTIONS);
  }

  RelayUpstreamListener(
      int port,
      long networkMagic,
      byte[] coldVKey,
      WindowedChainReader window,
      RelayTxForwarder txForwarder,
      BooleanSupplier running,
      int maxActiveUpstreamConnections)
      throws IOException {
    this(
        port,
        networkMagic,
        coldVKey,
        window,
        txForwarder,
        running,
        maxActiveUpstreamConnections,
        RelayAuth.Policy.defaults(),
        DEFAULT_MAX_ACTIVE_UPSTREAM_CONNECTIONS_PER_SOURCE);
  }

  RelayUpstreamListener(
      int port,
      long networkMagic,
      byte[] coldVKey,
      WindowedChainReader window,
      RelayTxForwarder txForwarder,
      BooleanSupplier running,
      int maxActiveUpstreamConnections,
      RelayAuth.Policy authPolicy)
      throws IOException {
    this(
        port,
        networkMagic,
        coldVKey,
        window,
        txForwarder,
        running,
        maxActiveUpstreamConnections,
        authPolicy,
        DEFAULT_MAX_ACTIVE_UPSTREAM_CONNECTIONS_PER_SOURCE);
  }

  RelayUpstreamListener(
      int port,
      long networkMagic,
      byte[] coldVKey,
      WindowedChainReader window,
      RelayTxForwarder txForwarder,
      BooleanSupplier running,
      int maxActiveUpstreamConnections,
      RelayAuth.Policy authPolicy,
      int maxActiveUpstreamConnectionsPerSource)
      throws IOException {
    this(
        new ServerSocket(port),
        networkMagic,
        coldVKey,
        window,
        txForwarder,
        running,
        maxActiveUpstreamConnections,
        authPolicy,
        maxActiveUpstreamConnectionsPerSource);
  }

  /**
   * Canonical constructor — package-private {@link ServerSocket}-injecting overload. A test
   * supplies a ServerSocket whose {@code accept()} can be made to throw a transient {@link
   * IOException} ({@code Regression_101_upstream_accept_transient_ioe}) to prove {@link
   * #acceptLoop} treats a transient accept error as recoverable — log + brief back-off + keep
   * listening — rather than as shutdown. A sibling network's FD exhaustion (EMFILE) in the same
   * multi-net JVM must never permanently kill this net's producer dial-in (#101 A1).
   */
  RelayUpstreamListener(
      ServerSocket serverSocket,
      long networkMagic,
      byte[] coldVKey,
      WindowedChainReader window,
      RelayTxForwarder txForwarder,
      BooleanSupplier running,
      int maxActiveUpstreamConnections,
      RelayAuth.Policy authPolicy,
      int maxActiveUpstreamConnectionsPerSource) {
    if (coldVKey == null || coldVKey.length != 32) {
      throw new IllegalArgumentException("pool cold vkey must be 32 bytes");
    }
    if (maxActiveUpstreamConnections < 1) {
      throw new IllegalArgumentException("max active upstream connections must be >= 1");
    }
    if (maxActiveUpstreamConnectionsPerSource < 1) {
      throw new IllegalArgumentException("max active upstream connections per source must be >= 1");
    }
    this.serverSocket = serverSocket;
    this.networkMagic = networkMagic;
    this.coldVKey = coldVKey.clone();
    this.window = window;
    this.txForwarder = txForwarder;
    this.running = running;
    this.admission = new Semaphore(maxActiveUpstreamConnections);
    this.maxActiveUpstreamConnectionsPerSource = maxActiveUpstreamConnectionsPerSource;
    this.authPolicy = authPolicy;
    // RELAY-6: scale the ingress carry-stall deadline for THIS network — leios lifts it above its
    // ~600 s gap so a routine quiet stretch does not false-fire the carry watchdog. A test setter
    // (producerFollowStallDeadlineMillis) still overrides this for deterministic reaping tests.
    this.producerFollowStallDeadlineMillis =
        RelayFollowDeadlines.followStallDeadlineMillis(
            networkMagic, DEFAULT_PRODUCER_FOLLOW_STALL_DEADLINE_MILLIS);
  }

  /** The bound port (useful when constructed with port 0). */
  int port() {
    return serverSocket.getLocalPort();
  }

  /** Producer dial-in connections currently being followed (observability + tests). */
  int activeUpstreamConnections() {
    return activeMuxes.size();
  }

  /**
   * Free steady-state admission permits (a re-dial is admissible when {@code > 0}). Observed AFTER
   * a reaped session's {@code finally} releases its permit, so a test can await a fully-freed slot
   * without racing the {@code activeMuxes} removal that precedes the release.
   */
  int availableAdmissionPermits() {
    return admission.availablePermits();
  }

  /** Shorten the steady-state (post-auth) read timeout (ms) — package-private, for tests. */
  void steadyStateReadTimeoutMillis(int ms) {
    this.steadyStateReadTimeoutMillis = ms;
  }

  /** Shorten the handshake/auth read timeout (ms) — package-private, for tests. */
  void handshakeAuthTimeoutMillis(int ms) {
    this.handshakeAuthTimeoutMillis = ms;
  }

  /** SW-2 (#172): enable/disable the trusted block-push responder — package-private, for tests. */
  void blockPushEnabled(boolean enabled) {
    this.blockPushEnabled = enabled;
  }

  /** #155: shorten the carry-stall deadline (ms) — package-private, for tests. */
  void producerFollowStallDeadlineMillis(long ms) {
    this.producerFollowStallDeadlineMillis = ms;
  }

  /** #155: shorten the carry-watchdog sample interval (ms) — package-private, for tests. */
  void carryWatchdogIntervalMillis(long ms) {
    this.carryWatchdogIntervalMillis = ms;
  }

  /** Begin accepting producer dial-ins on a virtual thread. */
  void start() {
    Thread.ofVirtual().name("relay-upstream-accept").start(this::acceptLoop);
  }

  @Override
  public void close() {
    accepting = false;
    try {
      serverSocket.close();
    } catch (IOException ignored) {
      // best-effort
    }
    // Tear down every live producer connection so its follow + inbound-tx threads exit at once
    // (only ever on shutdown, so a live producer link is never disturbed). Idempotent with serve().
    activeMuxes.forEach(Mux::close);
  }

  private void acceptLoop() {
    while (accepting && running.getAsBoolean()) {
      try {
        Socket socket = serverSocket.accept();
        if (admission.tryAcquire()) {
          // The single serve slot was free — the normal path (it enters holding admission + a
          // source slot).
          if (!tryAcquireSource(socket.getInetAddress())) {
            admission.release();
            closeQuietly(socket); // over the per-source cap
            continue;
          }
          Thread.ofVirtual().name("relay-upstream-serve").start(() -> serve(socket, false));
        } else if (preemption.tryAcquire()) {
          // RELAY-7 newest-wins: the serve slot is held by an existing session, but this dial-in
          // may
          // be the genuine producer re-dialing after its prior session froze keepalive-alive (which
          // held the permit, locking out re-dials until the slow watchdog fired). Let it
          // AUTHENTICATE
          // first — holding only the single preemption slot, not the admission permit — and on auth
          // success it preempts the incumbent and claims the freed slot. An impostor that cannot
          // authenticate is dropped WITHOUT displacing the incumbent, so preemption is never a
          // hijack lever. At most one challenger runs at a time, bounding pre-auth concurrency to
          // the
          // incumbent + one challenger.
          Thread.ofVirtual().name("relay-upstream-challenger").start(() -> serve(socket, true));
        } else {
          // Serve slot AND the single preemption slot both taken — a challenger is already racing
          // to
          // preempt. Drop the rest rather than pile up unauthenticated dial-ins.
          closeQuietly(socket);
        }
      } catch (IOException e) {
        if (!accepting || serverSocket.isClosed()) {
          return; // intentional shutdown — close() set accepting=false and closed the socket
        }
        // A1 (#101): a transient accept() error — most plausibly FD exhaustion (EMFILE) caused by a
        // SIBLING net's connection churn in the same multi-net JVM — must NOT be treated as
        // shutdown. Returning here permanently kills THIS net's producer dial-in (the socket stays
        // bound) — a real cross-net take-down vector. Mirror RelayServer.acceptLoop: log, back off
        // briefly so a persistent EMFILE cannot hot-spin the 1-vCPU box, and keep listening. Only
        // the closed flag ends the loop.
        System.err.printf(
            "relay: upstream accept failed on :%d (magic %d), continuing to listen: %s%n",
            serverSocket.getLocalPort(), networkMagic, e);
        try {
          Thread.sleep(100);
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          return; // interrupted while backing off — treat as shutdown
        }
      }
    }
  }

  private void serve(Socket socket, boolean challenger) {
    Mux mux = null;
    // RELAY-7: which admission resources THIS invocation currently holds, so the finally releases
    // exactly what was acquired. The normal path enters holding the admission + source slots; a
    // challenger holds only the preemption slot until it authenticates and preempts (below).
    boolean admissionHeld = !challenger;
    boolean sourceHeld = !challenger;
    boolean preemptionHeld = challenger;
    try {
      socket.setTcpNoDelay(true);
      socket.setKeepAlive(true);
      socket.setSoTimeout(handshakeAuthTimeoutMillis); // slow-loris bound for handshake + auth
      mux =
          new Mux(
              new StreamBearer(socket.getInputStream(), socket.getOutputStream()),
              Mux.DEFAULT_WRITE_TIMEOUT_MILLIS,
              UPSTREAM_PRE_AUTH_PROTOCOLS);
      // Register before serving so close() can find this connection; re-check accepting to close
      // the
      // race with a concurrent close() (it sets accepting=false then closes every tracked mux).
      activeMuxes.add(mux);
      if (!accepting) {
        return; // close() raced us; the finally unregisters + closes this mux
      }
      mux.peerLabel("upstream " + socket.getRemoteSocketAddress());
      mux.start();

      // We are the handshake RESPONDER (the producer dialed us).
      HandshakeResult handshake =
          HandshakeServer.respond(mux.responderChannel(MiniProtocolId.HANDSHAKE), networkMagic);
      if (!(handshake instanceof HandshakeResult.Accepted)) {
        return;
      }
      // Authenticate the dialer as our genuine producer BEFORE trusting any chain bytes (the relay
      // is the auth initiator: it sends the fresh challenge). An impostor is dropped here.
      if (!RelayAuth.challengeAndVerify(
          mux.channel(MiniProtocolId.RELAY_UPSTREAM_AUTH), coldVKey, networkMagic, authPolicy)) {
        System.err.printf(
            "🛑 relay: upstream %s failed auth (not our pool's producer) — dropped%n",
            socket.getRemoteSocketAddress());
        return;
      }
      // RELAY-7 newest-wins: an authenticated challenger preempts the frozen incumbent and claims
      // the single serve slot. The dialer just re-proved it is our genuine producer (an impostor
      // never reaches here), so a prior session — keepalive-alive but carry-frozen, holding the
      // permit — must yield to this fresher one instead of locking it out until the slow watchdog.
      if (challenger) {
        final Mux self = mux;
        // Tear down every OTHER live producer session (serve slot = 1 ⇒ the one incumbent). Closing
        // its mux unblocks its parked follow so its own finally releases the admission + source
        // slots — the same self-recovery teardown the carry watchdog uses.
        activeMuxes.forEach(
            other -> {
              if (other != self) {
                other.close();
              }
            });
        // Claim the freed serve slot. Bounded: the incumbent releases promptly once its mux closes,
        // so never wait unbounded — if it does not yield in time, keep the incumbent and drop this
        // dial-in rather than end up serving neither.
        boolean claimed;
        try {
          claimed =
              admission.tryAcquire(
                  PREEMPTION_ADMISSION_ACQUIRE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return;
        }
        if (!claimed) {
          return; // incumbent did not yield in time — the finally frees only the preemption slot
        }
        admissionHeld = true;
        // The incumbent releases its source slot before its admission permit (finally order below),
        // so by the time we hold admission the slot for this dialer's /64 is already free.
        if (!tryAcquireSource(socket.getInetAddress())) {
          return; // finally releases the admission permit we just took
        }
        sourceHeld = true;
        // This newest authenticated session now owns the slot; hand back the preemption slot so a
        // LATER re-dial can in turn preempt THIS session — newest-wins is transitive.
        preemption.release();
        preemptionHeld = false;
        System.out.printf(
            "♻️ relay: newer authenticated producer (%s) preempted the prior dial-in%n",
            socket.getRemoteSocketAddress());
      }
      mux.allowedProtocols(UPSTREAM_PROTOCOLS);
      // Steady-state: the follow parks at the tip. A bounded read timeout (not the prior 0 =
      // infinite) is the backstop for a silently-dead backhaul — the fly edge proxy leaves the
      // connection ESTABLISHED-but-dead (no FIN/RST). When it stalls, the mux-ingress read throws,
      // which closes every channel, so the parked follow's receive() unblocks, the finally frees
      // the
      // mux, and the accept loop is ready for the producer's re-dial. A healthy idle-at-tip follow
      // (the producer answers a keep-alive every 20 s and blocks serving) refreshes this read well
      // within the window, so it is never falsely reaped. See steadyStateReadTimeoutMillis.
      socket.setSoTimeout(steadyStateReadTimeoutMillis);
      System.out.printf(
          "🔗 relay: authenticated producer dialed in (%s) — following%n",
          socket.getRemoteSocketAddress());

      final Mux liveMux = mux; // effectively-final capture for the responder threads
      // SW-2 (#172): when the trusted block-push is enabled, run its responder so the producer can
      // PUSH each forged block straight into our served window (extend-only ingest), the instant it
      // forges — instead of us having to RollForward-announce + BlockFetch-pull it. It rides this
      // SAME authenticated duplex (the dialer already passed the RelayAuth challenge above), so it
      // adds no trust root; the RelayFollower pull below stays the correctness backstop for every
      // block the push missed / that arrived before we linked its parent. OFF ⇒ never started, so
      // the duplex behaves byte-for-byte as the pure pull path.
      if (blockPushEnabled) {
        Thread.ofVirtual()
            .name("relay-upstream-block-push")
            .start(
                () ->
                    new RelayBlockPushServer(
                            liveMux.responderChannel(MiniProtocolId.RELAY_BLOCK_PUSH),
                            window,
                            "upstream " + socket.getRemoteSocketAddress(),
                            com.zw3rk.bean.network.protocols.ProtocolViolationLog.shared())
                        .run());
      }
      // Keep the connection alive while we park at the tip (the producer answers KeepAlive).
      // MUX-W2:
      // the keepalive prober CLOSES the mux on ANY exit — a probe that throws (the backhaul
      // stalled,
      // the peer stopped answering) collapses the whole connection so the parked follow read
      // unblocks
      // AT ONCE, rather than waiting out the steady-state read timeout. Belt-and-suspenders with
      // that
      // timeout, and the same responder-ends-closes-the-mux discipline as
      // RelayServer#startResponder.
      KeepAliveClient keepAlive =
          new KeepAliveClient(
              liveMux.channel(MiniProtocolId.KEEP_ALIVE),
              java.time.Duration.ofMillis(BACKHAUL_KEEPALIVE_DEADLINE_MILLIS));
      Thread.ofVirtual()
          .name("relay-upstream-keepalive")
          .start(
              () -> {
                try {
                  KeepAliveRunner.runPeriodic(
                      keepAlive,
                      KEEP_ALIVE_COOKIE,
                      BACKHAUL_KEEPALIVE_INTERVAL_MILLIS,
                      () -> running.getAsBoolean() && accepting);
                } finally {
                  liveMux.close();
                }
              });
      // #92: ANSWER the producer's own KeepAlive probes (its reverse initiator), so its sub-second
      // prober sees a healthy backhaul and does not needlessly re-dial. This is the KeepAlive
      // responder on the id-8 responder sub-flow (distinct from the initiator prober above — the
      // mux
      // keys the two directions apart), and it leaks no topology (a generic liveness echo). It ends
      // when the mux closes.
      Thread.ofVirtual()
          .name("relay-upstream-keepalive-serve")
          .start(
              new KeepAliveServer(
                      liveMux.responderChannel(MiniProtocolId.KEEP_ALIVE),
                      "upstream " + socket.getRemoteSocketAddress(),
                      com.zw3rk.bean.network.protocols.ProtocolViolationLog.shared())
                  ::run);
      // #155 carry-progress watchdog: the #90 keepalive prober above reaps a TCP/app-DEAD backhaul,
      // but NOT a backhaul that stays keepalive-ALIVE while the followed chain FREEZES (the
      // producer's ChainSync serve stalls, or a half-open fly-proxy path trickles keepalives but no
      // blocks). That state is also invisible to the steady-state socket read timeout, because the
      // ~1 s keepalive traffic keeps the shared TCP socket busy so its per-read idle timeout is
      // continually refreshed even though the ChainSync sub-stream is starved. Carry then freezes
      // with both sides believing the link is healthy — the observed :4003 outage that only a
      // manual
      // `fly machine restart` cleared. This watchdog samples the followed window tip and, if it has
      // not advanced for producerFollowStallDeadlineMillis, CLOSES the mux — the SAME self-recovery
      // teardown the #90 prober uses (the finally below is belt-and-suspenders on any exit).
      // Tearing
      // the mux down unblocks the parked follow, frees the single admission slot for a re-dial, and
      // collapses the egress so the producer's own #92 backhaul prober re-dials, re-establishing a
      // fresh follow that resumes carry WITHOUT a manual restart.
      //
      // RELAY-3 residual — DEFERRED (do not add a per-session LANDED count here). The 2026-07-13
      // triage flagged that this watchdog samples the SHARED window tip rather than THIS session's
      // own landed count. On analysis a landed-count signal is either redundant or a
      // live-carry-path
      // regression, so it is deliberately not added:
      //   * The attempted-appends-don't-land zombie is ALREADY ended by the RELAY-3 follow bail
      //     (N2nFollowEngine.MAX_CONSECUTIVE_NON_LANDING): a session whose fetched appends never
      //     link RETURNS, freeing this slot.
      //   * A starved session (no RollForwards) with NO other writer already trips THIS tip-frozen
      //     watchdog (the pull follow is then the sole writer, so the shared tip freezes).
      //   * The only residual gap — a starved session while ANOTHER writer advances the shared
      //     window (the SW-2 block-push on its own thread, or a swarm sibling; both write this same
      //     `window`) — cannot be closed by a pull-follow landed-count WITHOUT falsely reaping a
      //     healthy session that carries entirely via push (it legitimately lands 0 on the pull
      //     follow). Reaping only the genuinely-idle case needs per-session write attribution the
      //     shared WindowedChainReader does not expose — a non-trivial change to the live accept
      //     path. And in that gap the relay is STILL carrying (the other writer advances the served
      //     window); RELAY-7 newest-wins lets the next genuine producer re-dial preempt the stale
      //     permit-holder. Disproportionate live risk for a low-severity, largely-covered edge.
      // See lode/reports/2026-07-16-relay-backlog-closure.md (Deferred, with rationale).
      final CarryStallDetector carryStall =
          new CarryStallDetector(producerFollowStallDeadlineMillis * 1_000_000L, System.nanoTime());
      final long watchdogIntervalMillis = carryWatchdogIntervalMillis;
      Thread.ofVirtual()
          .name("relay-upstream-carry-watchdog")
          .start(
              () -> {
                boolean stalled = false;
                try {
                  while (running.getAsBoolean() && accepting && !liveMux.isClosed()) {
                    Thread.sleep(watchdogIntervalMillis);
                    if (carryStall.stalled(window.tip().blockNo(), System.nanoTime())) {
                      stalled = true;
                      System.err.printf(
                          "🛑 relay: producer follow carry-stalled (%s tip frozen > %d ms, backhaul"
                              + " still alive) — tearing down to re-establish%n",
                          socket.getRemoteSocketAddress(), producerFollowStallDeadlineMillis);
                      return;
                    }
                  }
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                } finally {
                  // On a detected stall this is the recovery teardown; on any other exit (shutdown
                  // /
                  // the session already ended) it is an idempotent no-op on an already-closing mux.
                  if (stalled) {
                    liveMux.close();
                  }
                }
              });
      // Push inbound peer txs up to the producer over this same connection (initiator/provider).
      if (txForwarder != null) {
        Thread.ofVirtual()
            .name("relay-upstream-tx")
            .start(
                () -> {
                  try {
                    new TxSubmission2Client(
                            liveMux.channel(MiniProtocolId.TX_SUBMISSION2), txForwarder)
                        .run();
                  } catch (RuntimeException ended) {
                    // connection dropped — the accept loop handles the next dial-in
                  }
                });
      }
      // Follow the producer's chain into the shared window (relay = chain initiator) with the
      // EGRESS policy: fetch EVERY recent block's body (hotWindow=MAX_VALUE) AND re-anchor to the
      // producer's LEADING TIP on reconnect rather than following deep history from genesis. This
      // is
      // the win-rate path — against a from-genesis producer the plain resume re-synced :4003 from
      // block 0 on every reconnect (relay_n_pulls=0). See FollowPolicy.egress.
      RelayFollower.syncIntoEgress(
          new ChainSyncClient(liveMux.channel(MiniProtocolId.CHAIN_SYNC)),
          new BlockFetchClient(liveMux.channel(MiniProtocolId.BLOCK_FETCH)),
          window,
          running);
    } catch (IOException | RuntimeException ended) {
      // connection setup/serve failed or dropped — quiet; the accept loop continues
    } finally {
      if (mux != null) {
        activeMuxes.remove(mux);
        mux.close();
      }
      closeQuietly(socket);
      // RELAY-7: release exactly the admission resources this invocation still holds. A challenger
      // that failed auth / lost the race never took the admission or source permits, and one that
      // became the session already handed its preemption slot back above.
      if (sourceHeld) {
        releaseSource(socket.getInetAddress());
      }
      if (admissionHeld) {
        admission.release();
      }
      if (preemptionHeld) {
        preemption.release();
      }
    }
  }

  private static void closeQuietly(Socket socket) {
    try {
      socket.close();
    } catch (IOException ignored) {
      // best-effort
    }
  }

  boolean tryAcquireSource(InetAddress source) {
    boolean[] acquired = {false};
    connectionsPerSource.compute(
        sourceCapKey(source),
        (k, cur) -> {
          int c = cur == null ? 0 : cur;
          if (c < maxActiveUpstreamConnectionsPerSource) {
            acquired[0] = true;
            return c + 1;
          }
          return c;
        });
    return acquired[0];
  }

  void releaseSource(InetAddress source) {
    connectionsPerSource.computeIfPresent(
        sourceCapKey(source), (k, cur) -> cur <= 1 ? null : cur - 1);
  }

  /**
   * The per-source cap key: IPv4 by exact address, IPv6 collapsed to its /64 routing prefix, so one
   * allocation cannot defeat the cap by spreading across its 2⁶⁴ addresses. Delegates to the shared
   * {@link RelayServer#ipCapKey} derivation (RELAY-10) — the same key the inbound relay accept loop
   * uses; only the cap <em>count/limit</em> (here {@code maxActiveUpstreamConnectionsPerSource})
   * differs, and that stays this caller's concern.
   */
  static InetAddress sourceCapKey(InetAddress source) {
    return RelayServer.ipCapKey(source);
  }
}
