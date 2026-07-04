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
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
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
          MiniProtocolId.RELAY_UPSTREAM_AUTH.number());

  /** Pre-auth, the dialer may only negotiate N2N and answer the relay-auth challenge. */
  static final Set<Integer> UPSTREAM_PRE_AUTH_PROTOCOLS =
      Set.of(MiniProtocolId.HANDSHAKE.number(), MiniProtocolId.RELAY_UPSTREAM_AUTH.number());

  private static final int DEFAULT_MAX_ACTIVE_UPSTREAM_CONNECTIONS = 1;
  private static final int DEFAULT_MAX_ACTIVE_UPSTREAM_CONNECTIONS_PER_SOURCE = 1;
  private static final int DEFAULT_HANDSHAKE_AUTH_TIMEOUT_MILLIS = 10_000;
  private static final int KEEP_ALIVE_COOKIE = 0x1234;
  // #90: sub-second stall detection on the producer backhaul. The nearest relay answers a KeepAlive
  // in <100ms, so a 1s response deadline is a 10x margin; a 1s probe interval detects a silently
  // stalled / half-open backhaul (the fly edge-proxy deploy race) in ~1-2s — the keepalive prober
  // then closes the mux (below), collapsing the stalled follow far inside the 135s read backstop.
  private static final long BACKHAUL_KEEPALIVE_DEADLINE_MILLIS = 1_000;
  private static final long BACKHAUL_KEEPALIVE_INTERVAL_MILLIS = 1_000;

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
  private final int maxActiveUpstreamConnectionsPerSource;
  private final RelayAuth.Policy authPolicy;
  private final ConcurrentHashMap<InetAddress, Integer> connectionsPerSource =
      new ConcurrentHashMap<>();
  private volatile boolean accepting = true;
  private volatile int handshakeAuthTimeoutMillis = DEFAULT_HANDSHAKE_AUTH_TIMEOUT_MILLIS;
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
    if (coldVKey == null || coldVKey.length != 32) {
      throw new IllegalArgumentException("pool cold vkey must be 32 bytes");
    }
    if (maxActiveUpstreamConnections < 1) {
      throw new IllegalArgumentException("max active upstream connections must be >= 1");
    }
    if (maxActiveUpstreamConnectionsPerSource < 1) {
      throw new IllegalArgumentException("max active upstream connections per source must be >= 1");
    }
    this.serverSocket = new ServerSocket(port);
    this.networkMagic = networkMagic;
    this.coldVKey = coldVKey.clone();
    this.window = window;
    this.txForwarder = txForwarder;
    this.running = running;
    this.admission = new Semaphore(maxActiveUpstreamConnections);
    this.maxActiveUpstreamConnectionsPerSource = maxActiveUpstreamConnectionsPerSource;
    this.authPolicy = authPolicy;
  }

  /** The bound port (useful when constructed with port 0). */
  int port() {
    return serverSocket.getLocalPort();
  }

  /** Producer dial-in connections currently being followed (observability + tests). */
  int activeUpstreamConnections() {
    return activeMuxes.size();
  }

  /** Shorten the steady-state (post-auth) read timeout (ms) — package-private, for tests. */
  void steadyStateReadTimeoutMillis(int ms) {
    this.steadyStateReadTimeoutMillis = ms;
  }

  /** Shorten the handshake/auth read timeout (ms) — package-private, for tests. */
  void handshakeAuthTimeoutMillis(int ms) {
    this.handshakeAuthTimeoutMillis = ms;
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
        if (!admission.tryAcquire()) {
          try {
            socket.close();
          } catch (IOException ignored) {
            // best-effort close of an over-cap producer dial-in
          }
          continue;
        }
        if (!tryAcquireSource(socket.getInetAddress())) {
          admission.release();
          try {
            socket.close();
          } catch (IOException ignored) {
            // best-effort close of an over-source-cap producer dial-in
          }
          continue;
        }
        Thread.ofVirtual().name("relay-upstream-serve").start(() -> serve(socket));
      } catch (IOException closed) {
        return; // server socket closed — stop accepting
      }
    }
  }

  private void serve(Socket socket) {
    Mux mux = null;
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
      try {
        socket.close();
      } catch (IOException ignored) {
        // best-effort
      }
      releaseSource(socket.getInetAddress());
      admission.release();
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

  static InetAddress sourceCapKey(InetAddress source) {
    byte[] addr = source.getAddress();
    if (addr.length != 16) {
      return source;
    }
    byte[] prefix = addr.clone();
    Arrays.fill(prefix, 8, 16, (byte) 0);
    try {
      return InetAddress.getByAddress(prefix);
    } catch (java.net.UnknownHostException impossible) {
      return source;
    }
  }
}
