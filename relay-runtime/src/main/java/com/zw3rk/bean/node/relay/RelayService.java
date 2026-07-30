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

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.api.InboundN2nListener;
import com.zw3rk.bean.network.protocols.api.N2nResponderSession;
import com.zw3rk.bean.network.protocols.api.PeerDeliveryObserver;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.relay.LoadSheddable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The composed light relay (the M58 light-relay): a single-upstream {@link RelayFollower} filling a
 * {@link WindowedChainReader}, and a public N2N responder session fanning that window out to N
 * peers — plus an optional inbound-tx conduit ({@link RelayTxForwarder}) that the relay pushes up
 * to its upstream. <b>No ledger, no validation, no fork choice, no block production</b>: bean
 * uploads each block once to the relay, the relay serves it to all public peers from its datacenter
 * uplink, and public peers terminate at the relay (so the relay's listener logs <b>real source
 * IPs</b>, unlike the loopback splice of the socat/SSH forwarder it replaces).
 *
 * <p>Wiring is split out of {@link RelayMain} so it is testable without a process: construct it
 * against a fake upstream and a downstream peer, {@link #start()} it, and assert the peer syncs
 * from the relay.
 */
public final class RelayService implements AutoCloseable {

  /**
   * Resolved relay configuration.
   *
   * @param networkMagic the network magic (Preview 2 / Preprod 1 / Mainnet 764824073)
   * @param upstreamHost the single upstream (bean) host to follow — e.g. its WireGuard IP
   * @param upstreamPort the upstream port
   * @param listenPort the public fan-out listen port (0 ⇒ an ephemeral port, for tests)
   * @param windowHeaders header-window cap (≥ k + margin)
   * @param bodyCacheBlocks RAM body-cache cap when {@code bodyStore=mem} (default {@code
   *     windowHeaders} ⇒ a full-window cache, so no upstream refetch is needed)
   * @param txBuffer inbound-tx forward buffer size (0 ⇒ chain fan-out only, no tx forwarding)
   * @param reconnectBackoffMillis backoff before re-dialing the upstream after a drop
   * @param bodyStore {@code "mem"} (RAM, default — keeps the relay disk-free) or {@code "disk"}
   *     (off-heap bodies in segment files under {@code bodyDir}; for mainnet / constrained hosts)
   * @param bodyDir directory for the disk body store (used only when {@code bodyStore=disk})
   * @param upstreamListenPort topology-(i) (#58): when {@code > 0}, instead of dialing the upstream
   *     the relay LISTENS on this port for the NAT'd producer to dial in (and {@code upstreamHost}/
   *     {@code upstreamPort} are unused); {@code 0} ⇒ the dial mode
   * @param poolColdVKeyHex the pool cold vkey (hex) the relay authenticates a dialing producer
   *     against — required (32 bytes) when {@code upstreamListenPort > 0}, else ignored
   * @param advertise the PUBLIC {@code host:port} this relay advertises about ITSELF via
   *     PeerSharing (so public peers gossip it and dial in) — typically the fly anycast IPv4 + this
   *     network's fan-out port; {@code null}/blank ⇒ PeerSharing self-advertisement OFF
   *     (willingness 0)
   */
  public record Config(
      long networkMagic,
      String upstreamHost,
      int upstreamPort,
      int listenPort,
      int windowHeaders,
      int bodyCacheBlocks,
      int txBuffer,
      long txBufferMaxBytes,
      long reconnectBackoffMillis,
      String bodyStore,
      String bodyDir,
      int upstreamListenPort,
      String poolColdVKeyHex,
      // #58 W8: join the fly diffusion swarm — header-follow the app's other machines (via
      // <FLY_APP_NAME>.internal) and pull bodies on demand. Orthogonal to the upstream mode.
      boolean swarm,
      String advertise,
      // #89: OUTBOUND peering — a pipe/comma-separated {@code host:port|…} of public bootstrap
      // relays this relay DIALS (serving its chain + PeerSharing, advertising its reachable public
      // address) so real pools discover + dial it and pull our forged blocks. null/blank ⇒ off
      // (serve + swarm only). Useful only with an {@code advertise} address set.
      String bootstrap,
      // #96: expect a PROXY protocol header on the public fan-out listener — set only when this
      // relay sits behind the fly edge proxy with `handlers = ["proxy_proto"]` on that service, so
      // a
      // forwarded external peer's real client IP is recovered for the external-vs-6PN gauge. Direct
      // 6PN swarm siblings + loopback peers on the same listener arrive without a header and fall
      // back to the socket address unchanged. false ⇒ the socket address is the identity (the
      // WG/socat/test paths).
      boolean expectProxyHeader) {

    /** Dial-mode config (topology (ii): the relay dials the upstream; no upstream listener). */
    public Config(
        long networkMagic,
        String upstreamHost,
        int upstreamPort,
        int listenPort,
        int windowHeaders,
        int bodyCacheBlocks,
        int txBuffer,
        long reconnectBackoffMillis,
        String bodyStore,
        String bodyDir) {
      this(
          networkMagic,
          upstreamHost,
          upstreamPort,
          listenPort,
          windowHeaders,
          bodyCacheBlocks,
          txBuffer,
          RelayTxForwarder.DEFAULT_MAX_BUFFERED_BYTES,
          reconnectBackoffMillis,
          bodyStore,
          bodyDir,
          0,
          null,
          false,
          null,
          null,
          false);
    }

    /**
     * The pre-#96 full config (no {@code expectProxyHeader}) — delegates with the flag off. Keeps
     * every existing caller (and every {@code deriveConfig}/test that built the 15-field config)
     * source-compatible.
     */
    public Config(
        long networkMagic,
        String upstreamHost,
        int upstreamPort,
        int listenPort,
        int windowHeaders,
        int bodyCacheBlocks,
        int txBuffer,
        long reconnectBackoffMillis,
        String bodyStore,
        String bodyDir,
        int upstreamListenPort,
        String poolColdVKeyHex,
        boolean swarm,
        String advertise,
        String bootstrap) {
      this(
          networkMagic,
          upstreamHost,
          upstreamPort,
          listenPort,
          windowHeaders,
          bodyCacheBlocks,
          txBuffer,
          RelayTxForwarder.DEFAULT_MAX_BUFFERED_BYTES,
          reconnectBackoffMillis,
          bodyStore,
          bodyDir,
          upstreamListenPort,
          poolColdVKeyHex,
          swarm,
          advertise,
          bootstrap,
          false);
    }

    /**
     * The pre-FAD-14 full config (no {@code txBufferMaxBytes}) — delegates with the production
     * relay default byte budget. Keeps existing tests and callers source-compatible while new
     * CLI/config parsing can set a tighter or looser cap explicitly.
     */
    public Config(
        long networkMagic,
        String upstreamHost,
        int upstreamPort,
        int listenPort,
        int windowHeaders,
        int bodyCacheBlocks,
        int txBuffer,
        long reconnectBackoffMillis,
        String bodyStore,
        String bodyDir,
        int upstreamListenPort,
        String poolColdVKeyHex,
        boolean swarm,
        String advertise,
        String bootstrap,
        boolean expectProxyHeader) {
      this(
          networkMagic,
          upstreamHost,
          upstreamPort,
          listenPort,
          windowHeaders,
          bodyCacheBlocks,
          txBuffer,
          RelayTxForwarder.DEFAULT_MAX_BUFFERED_BYTES,
          reconnectBackoffMillis,
          bodyStore,
          bodyDir,
          upstreamListenPort,
          poolColdVKeyHex,
          swarm,
          advertise,
          bootstrap,
          expectProxyHeader);
    }
  }

  /**
   * Default relay-fleet heartbeat interval (ms). One line every 30 s is cheap on the 256 MB box and
   * frequent enough that a parked (backhaul-stalled) tip is caught within a slot-group on a ~1 s /
   * ~20 s-block network, while a healthy following relay shows the tip advancing.
   */
  static final long HEARTBEAT_INTERVAL_MILLIS = 30_000L;

  private final Config config;
  private final WindowedChainReader window;
  private final RelayTxForwarder txForwarder; // nullable ⇒ chain fan-out only
  private final N2nResponderSession relay;
  // #89 / package B: classify inbound peers external (real pools) vs internal fdaa: (fly-6PN swarm)
  // and count DISTINCT real external peers pulling on the fan-out port — the direct retire-socat
  // readiness measurement. Fed by the responder session's connect/disconnect events (below).
  private final RelayPeerRegistry peerRegistry = new RelayPeerRegistry();
  // #99: per-peer fan-out diffusion TIMING — when the relay announces each block's header and when
  // external vs swarm peers pull it, flushed to relay-diffusion-<net>.csv. Fed by the per-peer
  // LoggingChainReader → DiffusionObserver below (the same machinery the producer uses for
  // forge→diffusion), so a churning external peer that connects but never fetches is visible.
  private final RelayDiffusionRecorder relayDiffusion;
  // The periodic relay-fleet health line (peer counts + served tip + parked/backhaul-stall signal).
  private final RelayHeartbeat heartbeat;
  private final RelayUpstreamListener upstreamListener; // non-null ⇒ topology (i) listen mode
  private final SwarmPeers swarmPeers; // non-null ⇒ swarm discovery in use (shareable — MN3)
  private final RelaySwarm swarm; // non-null ⇒ joined the fly diffusion swarm (#58 W8)
  // non-null ⇒ the swarm on-demand body fetcher (owns the pooled peer muxes, closed on shutdown)
  private final SwarmBodyFetcher swarmBodyFetcher;
  // #89: the PeerSharing self-advertise source (built from `advertise`), reused by the outbound
  // bootstrap dialer's PeerSharing responder so a dialled peer learns our reachable address; null
  // when advertise is off. Non-null bootstrapDialer ⇒ outbound peering active.
  private java.util.function.IntFunction<java.util.List<PeerAddress>> advertisePeerSource;
  // volatile: set on the start() thread, but READ by the PeerSharing responder threads (both the
  // inbound listener's and the outbound dialer's) via advertisePeerSource — the write must be
  // visible to them.
  private volatile RelayBootstrapDialer bootstrapDialer;
  private final AtomicBoolean running = new AtomicBoolean(true);
  private volatile Thread follower;
  private volatile Thread relayEvents;
  // 2026-07-17 freshness: optional network-follow of the bootstrap(s) into the served window (keeps
  // it fresh between the producer's block-pushes). A FANOUT of follows (one per resolved upstream
  // IP)
  // co-write the shared window so it tracks the FRESHEST peer's tip — a tighter tip than a single
  // follow. Gated via -Dbean.relay.networkFollow=true.
  private volatile List<Thread> networkFollowers = List.of();

  /**
   * The per-served-connection {@link ChainReader} decorator the relay fan-out wraps around its
   * shared window (#99). It composes two transparent decorators, outer→inner:
   *
   * <ol>
   *   <li>{@link ParkTrackingChainReader} (outer) — feeds the #96 park-at-tip gauge and forwards
   *       every method (including the swallowed-by-{@code LoggingChainReader} observability hooks)
   *       to the inner reader;
   *   <li>{@link LoggingChainReader} (inner) — feeds the {@link RelayDiffusionRecorder} an announce
   *       on each header roll ({@code onServedForward}) and a pull on each {@code block}, and
   *       passes the data methods through to {@code base}.
   * </ol>
   *
   * Park-tracking must be the OUTER wrapper: {@code LoggingChainReader} does not forward {@code
   * onAwaitTip}/{@code onTipAvailable} to its delegate, so nesting it inside preserves the park
   * gauge while still timing diffusion. The base window ignores the swallowed hooks (they are
   * default no-ops on {@code WindowedChainReader}), and both decorators forward {@code
   * awaitNextHeader}/{@code rollbackPoint} verbatim, so the event-driven tip-follow and reorg
   * handling are untouched. Package-private so the wiring is exercised directly by tests.
   */
  static ChainReader perPeerDiffusionReader(
      ChainReader base,
      String peer,
      RelayPeerRegistry registry,
      com.zw3rk.bean.node.DiffusionObserver diffusion) {
    return new ParkTrackingChainReader(
        new LoggingChainReader(base, peer, diffusion), peer, registry);
  }

  private static InboundN2nListener.ChainView chainView(ChainReader reader) {
    return new InboundN2nListener.ChainView() {
      @Override
      public N2nResponderSession.Tip tip() {
        com.zw3rk.bean.network.protocols.Tip tip = reader.tip();
        return new N2nResponderSession.Tip(toExternal(tip.point()), tip.blockNo());
      }

      @Override
      public Optional<N2nResponderSession.Point> findIntersect(
          List<N2nResponderSession.Point> points) {
        return reader
            .findIntersect(points.stream().map(RelayService::toInternal).toList())
            .map(RelayService::toExternal);
      }

      @Override
      public Optional<N2nResponderSession.Header> nextHeader(N2nResponderSession.Point cursor) {
        return reader
            .nextHeader(toInternal(cursor))
            .map(
                header ->
                    new N2nResponderSession.Header(toExternal(header.point()), header.header()));
      }

      @Override
      public Optional<byte[]> block(N2nResponderSession.Point point) {
        return reader.block(toInternal(point));
      }

      @Override
      public Optional<byte[]> peekBlock(N2nResponderSession.Point point) {
        return reader.peekBlock(toInternal(point));
      }

      @Override
      public Optional<N2nResponderSession.Point> rollbackPoint(N2nResponderSession.Point cursor) {
        return reader.rollbackPoint(toInternal(cursor)).map(RelayService::toExternal);
      }

      @Override
      public boolean servesCursor(N2nResponderSession.Point cursor) {
        return reader.servesCursor(toInternal(cursor));
      }

      @Override
      public void onUnserveableCursor(N2nResponderSession.Point cursor) {
        reader.onUnserveableCursor(toInternal(cursor));
      }

      @Override
      public void onServedForward(N2nResponderSession.Point point) {
        reader.onServedForward(toInternal(point));
      }

      @Override
      public void onRequestNext() {
        reader.onRequestNext();
      }

      @Override
      public void onAwaitTip() {
        reader.onAwaitTip();
      }

      @Override
      public void onTipAvailable() {
        reader.onTipAvailable();
      }

      @Override
      public Optional<N2nResponderSession.Header> awaitNextHeader(
          N2nResponderSession.Point cursor, Duration timeout) {
        return reader
            .awaitNextHeader(toInternal(cursor), timeout)
            .map(
                header ->
                    new N2nResponderSession.Header(toExternal(header.point()), header.header()));
      }

      @Override
      public List<byte[]> blockRange(N2nResponderSession.Point from, N2nResponderSession.Point to) {
        return reader.blockRange(toInternal(from), toInternal(to));
      }
    };
  }

  private static N2nResponderSession.Point toExternal(Point point) {
    return point.isOrigin()
        ? N2nResponderSession.Point.origin()
        : N2nResponderSession.Point.at(point.slotNo(), point.hash());
  }

  private static Point toInternal(N2nResponderSession.Point point) {
    return point.isOrigin() ? Point.ORIGIN : Point.at(point.slot(), point.hash());
  }

  public RelayService(Config config) throws IOException {
    this(config, null);
  }

  /**
   * As {@link #RelayService(Config)} but with an OPTIONAL pre-built {@link SwarmPeers} shared
   * across the co-resident networks of a {@link MultiNetworkRelay} (MN3): when {@code
   * sharedSwarmPeers} is non-null and this config opted into the swarm, this relay reuses it — so
   * all the networks on the same fly machines share ONE {@code <app>.internal} AAAA discovery
   * rather than each running its own. {@code null} (the single-network path) falls back to {@link
   * SwarmPeers#forFlyApp()}, fully back-compat. A config with {@code swarm=false} never joins the
   * swarm, even if one is supplied.
   */
  RelayService(Config config, SwarmPeers sharedSwarmPeers) throws IOException {
    this.config = config;
    // Bodies live in RAM by default (disk-free relay); "disk" spills them to segment files under
    // bodyDir so a mainnet / memory-constrained relay keeps only the header ring + offset index
    // resident (the OS page cache keeps the hot tip fast).
    BodyStore bodyStore =
        "disk".equalsIgnoreCase(config.bodyStore())
            ? new DiskBodyStore(java.nio.file.Path.of(config.bodyDir()))
            : new InMemoryBodyStore(config.bodyCacheBlocks());
    // #58 W8: in swarm mode, discover the app's other machines and make the window's
    // body-cache-miss
    // refetch pull bodies on demand from a peer (traffic-min: headers gossip; bodies pulled
    // lazily).
    // When a MultiNetworkRelay supplies a SHARED SwarmPeers (one AAAA discovery for every
    // co-resident network — MN3), reuse it; otherwise the single-network path builds its own via
    // forFlyApp() (null off a fly env). swarm=false ⇒ no discovery regardless of what is supplied.
    this.swarmPeers =
        config.swarm()
            ? (sharedSwarmPeers != null ? sharedSwarmPeers : SwarmPeers.forFlyApp())
            : null;
    SwarmPeers swarmPeers = this.swarmPeers; // local alias for the wiring below
    if (config.swarm() && swarmPeers == null) {
      System.err.println(
          "⚠️  --swarm requested but FLY_APP_NAME is unset (not a fly env) — running without a"
              + " swarm");
    }
    this.swarmBodyFetcher =
        swarmPeers == null
            ? null
            : new SwarmBodyFetcher(swarmPeers::peers, config.listenPort(), config.networkMagic());
    // TW-1 (#173): emit one 📥 [tip-arrival] line per NEW block adopted into the served window (any
    // ingest path — pull-follow, SW-2 push, swarm header-gossip, re-anchor). The wavefront tooling
    // (relay-tip-wavefront) scrapes these from the fly logs and aligns them by hash across the
    // fleet
    // to measure block diffusion. One cheap line per block; off unless a network name is wired
    // here.
    String arrivalNet = RelayHeartbeat.networkName(config.networkMagic());
    this.window =
        new WindowedChainReader(
            config.windowHeaders(),
            bodyStore,
            swarmBodyFetcher,
            arrivalNet,
            arrival -> System.out.println(arrival.logLine()));
    this.swarm =
        swarmPeers == null
            ? null
            // RELAY-14: on a sibling departing discovery, evict its pooled body-fetch connection
            // (swarmBodyFetcher is non-null here — both are gated on the same swarmPeers != null).
            : new RelaySwarm(
                swarmPeers,
                config.listenPort(),
                config.networkMagic(),
                window,
                running::get,
                swarmBodyFetcher::forgetHost);
    this.txForwarder =
        config.txBuffer() > 0
            ? new RelayTxForwarder(config.txBuffer(), config.txBufferMaxBytes())
            : null;
    // #99: the fan-out diffusion timer, network-scoped like the heartbeat/forge CSVs. Wired into
    // the
    // per-peer reader below so each served block's announce (header roll) + pulls (BlockFetch) are
    // timed and split external vs swarm.
    this.relayDiffusion =
        new RelayDiffusionRecorder(RelayHeartbeat.networkName(config.networkMagic()));
    // The public fan-out listener. Each served connection gets a per-peer reader that BOTH times
    // diffusion (#99, via a LoggingChainReader → the recorder) AND feeds the #96 park-at-tip gauge
    // (ParkTrackingChainReader); the connect/disconnect callbacks log + classify the peer — the
    // observability the socat forwarder could not give.
    boolean peerSharingWilling = config.advertise() != null && !config.advertise().isBlank();
    Optional<InboundN2nListener.TransactionDelivery> transactionDelivery =
        txForwarder == null
            ? Optional.empty()
            : Optional.of(
                new InboundN2nListener.TransactionDelivery() {
                  @Override
                  public boolean hasTransaction(byte[] transactionId) {
                    return txForwarder.hasTx(transactionId);
                  }

                  @Override
                  public void deliver(byte[] rawCbor) {
                    txForwarder.receive(rawCbor);
                  }
                });
    InboundN2nListener.Settings listenerSettings =
        new InboundN2nListener.Settings(
            config.listenPort(),
            config.networkMagic(),
            256,
            config.expectProxyHeader(),
            config.expectProxyHeader(),
            txForwarder != null,
            false,
            4_096,
            peerSharingWilling,
            List.of(),
            true,
            transactionDelivery);
    InboundN2nListener.ChainView sharedView = chainView(window);
    this.relay =
        InboundN2nListener.open(
            listenerSettings,
            sharedView,
            peer -> {
              peerRegistry.onConnect(peer);
              System.out.printf("📡 relay peer connected: %s%n", peer);
              return chainView(perPeerDiffusionReader(window, peer, peerRegistry, relayDiffusion));
            },
            limit -> {
              java.util.function.IntFunction<List<PeerAddress>> source = advertisePeerSource;
              return source == null
                  ? List.of()
                  : source.apply(limit).stream()
                      .map(peer -> new PeerDeliveryObserver.Peer(peer.addressBytes(), peer.port()))
                      .toList();
            });
    // The relay-fleet heartbeat reads the peer registry + the served window tip (no new upstream
    // plumbing) and emits one scrapable line per interval; started/stopped with the service. When
    // the swarm is joined, it also reads the swarm's fleet-max leading-tip gossip so the stall
    // signal is SW-1a absolute-lag (a machine at the leading tip is not falsely flagged, one frozen
    // behind a known-higher tip is); without a swarm it falls back to coarse forward-progress.
    this.heartbeat =
        new RelayHeartbeat(
            peerRegistry,
            window::tip,
            config.networkMagic(),
            HEARTBEAT_INTERVAL_MILLIS,
            System.out::println,
            swarm != null ? swarm.fleetMaxBlockSupplier() : java.util.OptionalLong::empty);
    // PeerSharing self-advertisement (#131 pattern): when an advertise address is configured, the
    // relay advertises PeerSharingEnabled (willingness 1) and serves the responder, returning ITS
    // OWN public address — typically the fly anycast IPv4 + this network's fan-out port. Peers then
    // gossip the relay and dial in, so a light relay becomes discoverable (not just reachable).
    // null/blank ⇒ off (willingness 0), the prior behaviour.
    String advertise = config.advertise();
    if (advertise != null && !advertise.isBlank()) {
      HostPort self = parseAdvertise(advertise.strip());
      String host = self.host();
      int port = self.port();
      // Built once + stored so the outbound bootstrap dialer (#89) reuses the SAME
      // reachable-address
      // PeerSharing source it serves inbound.
      //
      // #98/#100: a real relay does NOT answer PeerSharing with only itself — it seeds the gossip
      // graph with the peers it actually knows, and it must share DIALABLE addresses. We return our
      // own advertised public address FIRST, then — with priority — the peers WE DIALLED (the #89
      // bootstrap relays + the #97 PeerSharing-discovered peers): each is a real, dialable
      // host:LISTENING-port. Only to fill the remaining count do we fall back to the inbound
      // registry's connected-public peers, which are keyed by an ephemeral OBSERVED SOURCE port a
      // remote peer can never dial back on (#98's mild-gossip-waste). Every non-self candidate
      // passes the PS-1 PUBLIC-ONLY PublicPeerFilter (private / loopback / RFC1918 / fly-6PN
      // fdaa::/16 are NEVER shared); the requested count `n` is a hard cap. With no dialer
      // (outbound
      // peering off) or nothing dialled yet, this degrades to today's behaviour (self + registry).
      this.advertisePeerSource =
          count -> {
            PeerAddress selfAddress = null;
            try {
              selfAddress = PeerAddress.of(InetAddress.getByName(host), port);
            } catch (UnknownHostException e) {
              // advertise host not resolvable right now — share the dialled/known peers only
            }
            List<PeerAddress> registry = peerRegistry.knownPublicPeers(count);
            RelayBootstrapDialer dialer = this.bootstrapDialer;
            List<PeerAddress> dialed = dialer == null ? List.of() : dialer.dialledPeers();
            if (dialed.isEmpty()) {
              // No outbound peering configured, or nothing dialled yet — today's behaviour.
              return sharePeers(selfAddress, registry, count);
            }
            return sharePeersPreferringDialed(selfAddress, dialed, registry, count);
          };
      System.out.printf("📣 relay: advertising %s via PeerSharing%n", advertise.strip());
    } else {
      this.advertisePeerSource = null;
    }
    // Topology (i): when an upstream-listen port is set, the NAT'd producer dials US — bind the
    // accept-and-follow listener (authenticated against the configured pool cold vkey). Else the
    // relay dials the upstream (topology (ii), the WireGuard/tunnel path) via the follow thread.
    if (config.upstreamListenPort() > 0) {
      byte[] coldVKey = java.util.HexFormat.of().parseHex(config.poolColdVKeyHex());
      this.upstreamListener =
          new RelayUpstreamListener(
              config.upstreamListenPort(),
              config.networkMagic(),
              coldVKey,
              window,
              txForwarder,
              running::get);
    } else {
      this.upstreamListener = null;
    }
  }

  /** The memory governor's owner-local actuator for the inbound responder session. */
  public LoadSheddable loadSheddable() {
    return new LoadSheddable() {
      @Override
      public int maxConnections() {
        return relay.snapshot().maxConnections();
      }

      @Override
      public int activeConnections() {
        return relay.snapshot().activeConnections();
      }

      @Override
      public void setEffectiveMaxConnections(int n) {
        relay.setConnectionLimit(Math.max(1, Math.min(n, maxConnections())));
      }

      @Override
      public int shedExcess(int target) {
        return relay.shedTo(target);
      }
    };
  }

  /** Start following the upstream (on a virtual thread) and accepting public peers. */
  public void start() {
    if (swarm != null) {
      swarm.start(); // #58 W8: discover + header-follow the app's other machines
    }
    if (upstreamListener != null) {
      upstreamListener.start(); // topology (i): accept the producer's dial-in and follow it
    } else if (!config.upstreamHost().isEmpty()) {
      follower =
          Thread.ofVirtual()
              .name("relay-follow")
              .start(
                  () ->
                      RelayFollower.follow(
                          config.upstreamHost(),
                          config.upstreamPort(),
                          config.networkMagic(),
                          window,
                          running::get,
                          config.reconnectBackoffMillis(),
                          txForwarder));
    }
    // else: no direct upstream — a pure-swarm fan-out machine gets its chain from peer machines
    // only.
    relay.start();
    relayEvents = Thread.ofVirtual().name("relay-inbound-events").start(this::observeRelayEvents);
    heartbeat.start(); // begin emitting the relay-fleet health line (peer counts + tip + parked)
    // #89: outbound peering — dial the configured public bootstrap relays so real pools discover +
    // dial us and pull our chain. Requires an advertise address (the reachable PeerSharing answer);
    // without it the outbound serve is pointless (nobody would learn a dialable address).
    List<RelayBootstrapDialer.Peer> bootstrap = RelayBootstrapDialer.parse(config.bootstrap());
    if (!bootstrap.isEmpty() && advertisePeerSource != null) {
      this.bootstrapDialer =
          new RelayBootstrapDialer(
              bootstrap, config.networkMagic(), window, advertisePeerSource, running::get);
      this.bootstrapDialer.start();
      System.out.printf(
          "🌐 relay: outbound-peering %d bootstrap relay(s) (PeerSharing discovery)%n",
          bootstrap.size());
    } else if (!bootstrap.isEmpty()) {
      System.err.println(
          "⚠️  bootstrap peers configured but no --advertise address — outbound peering skipped");
    }
    // 2026-07-17 freshness (canary): ALSO network-follow the first bootstrap peer INTO the window,
    // using the shared-window swarm policy (re-anchor forward, never wipe — coexists with the
    // egress
    // block-push exactly as RelaySwarm does). This keeps the served window on the canonical tip
    // between the producer's forge-triggered pushes, so a network leader can intersect it and adopt
    // bean's freshly-forged block (RCA: without it the window froze at bean's last forge →
    // LATER-SLOT
    // orphans). Gated on -Dbean.relay.networkFollow=true for a one-machine canary before the fleet.
    if (Boolean.getBoolean("bean.relay.networkFollow") && !bootstrap.isEmpty()) {
      // FANOUT: the configured bootstrap is a TRUSTED, official operator whose hostname
      // load-balances
      // over several relay IPs (play.dev.cardano.org → 8 IPs across regions). Follow up to `fanout`
      // of them CONCURRENTLY — each co-writes the shared window (networkFollow policy: re-anchor to
      // the leading tip, SKIP not wipe), so the window tracks whichever peer delivers each block
      // FIRST → a tighter tip than one follow. We fan out only over the TRUSTED bootstrap set (not
      // the PeerSharing-discovered peers) so a hostile peer can't re-anchor the served window onto
      // a
      // fake-ahead chain (#52: the relay validates nothing).
      int fanout = Integer.getInteger("bean.relay.networkFollow.fanout", 3);
      List<RelayBootstrapDialer.Peer> upstreams = resolveUpstreams(bootstrap, fanout);
      List<Thread> followers = new ArrayList<>(upstreams.size());
      for (RelayBootstrapDialer.Peer up : upstreams) {
        followers.add(
            Thread.ofVirtual()
                .name("relay-network-follow-" + up.host())
                .start(
                    () ->
                        RelayFollower.followNetwork(
                            up.host(),
                            up.port(),
                            config.networkMagic(),
                            window,
                            running::get,
                            config.reconnectBackoffMillis())));
      }
      this.networkFollowers = followers;
      System.out.printf(
          "🌐 relay: network-follow %d upstream(s) of %s into the window%n",
          followers.size(), bootstrap.get(0).host());
    }
  }

  private void observeRelayEvents() {
    while (running.get() && !relay.isClosed()) {
      try {
        Optional<N2nResponderSession.Event> next = relay.poll(Duration.ofSeconds(1));
        if (next.isEmpty()) {
          continue;
        }
        switch (next.orElseThrow()) {
          case N2nResponderSession.Event.Connected ignored -> {}
          case N2nResponderSession.Event.Disconnected disconnected -> {
            peerRegistry.onDisconnect(disconnected.peer());
            System.out.printf("📴 relay peer disconnected: %s%n", disconnected.peer());
          }
          case N2nResponderSession.Event.Closed ignored -> {
            return;
          }
          default -> {
            // Per-peer readers own diffusion telemetry; other session events need no relay action.
          }
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  /** The config this relay was built from (for per-net startup logging + tests). */
  public Config config() {
    return config;
  }

  /** The bound upstream-listen port in topology (i) (0 when dialing, topology (ii)). */
  public int upstreamListenPort() {
    return upstreamListener == null ? 0 : upstreamListener.port();
  }

  /** The bound public listen port (useful when constructed with port 0). */
  public int listenPort() {
    return relay.port();
  }

  /** The window the relay serves from (for observability/tests). */
  public WindowedChainReader window() {
    return window;
  }

  /**
   * The inbound-peer registry (#89): distinct real external peers vs fly-6PN swarm siblings pulling
   * on the fan-out port. For observability / the relay-health probe / tests.
   */
  public RelayPeerRegistry peerRegistry() {
    return peerRegistry;
  }

  /**
   * Emit one heartbeat sample synchronously (for a health probe / tests) — the same computation the
   * background loop runs. Reads the peer registry + the served window tip.
   */
  public RelayHeartbeat.Sample heartbeatTick() {
    return heartbeat.tick();
  }

  /**
   * The swarm discovery this relay is using, if any (MN3) — a {@link MultiNetworkRelay} threads ONE
   * shared instance into every co-resident network, so this returns that same instance for each.
   * Empty when not in swarm mode (or off a fly env). Package-visible for tests/observability.
   */
  Optional<SwarmPeers> swarmPeers() {
    return Optional.ofNullable(swarmPeers);
  }

  /**
   * Compose a PeerSharing response (#98): our own advertised public address FIRST (when
   * resolvable), then a bounded subset of the peers we know — capped at the requested {@code
   * count}. The {@code knownPublic} peers are expected to be ALREADY public-filtered (see {@link
   * RelayPeerRegistry#knownPublicPeers}); this only enforces ordering (self first), de-duplication,
   * and the hard {@code count} cap. Pure + side-effect-free so it is unit-tested without a live
   * relay.
   */
  static List<PeerAddress> sharePeers(PeerAddress self, List<PeerAddress> knownPublic, int count) {
    if (count <= 0) {
      return List.of();
    }
    java.util.List<PeerAddress> out = new java.util.ArrayList<>(count);
    if (self != null) {
      out.add(self); // always advertise ourselves first — the reachable address peers dial in on
    }
    for (PeerAddress peer : knownPublic) {
      if (out.size() >= count) {
        break; // respect the requested count as a hard cap
      }
      if (!out.contains(peer)) {
        out.add(peer); // de-dup (a known peer must not collide with our own address)
      }
    }
    return List.copyOf(out);
  }

  /**
   * Compose a PeerSharing response (#100) that PREFERS dialable peers. Order: our own advertised
   * address FIRST (when resolvable), then the peers WE DIALLED ({@code dialed} — the bootstrap
   * relays + PeerSharing-discovered peers, each a real host:LISTENING-port), then — only to fill
   * the requested {@code count} — the inbound registry's connected-public peers ({@code
   * knownPublic}, keyed by an ephemeral OBSERVED SOURCE port, a lower-priority fallback). Every
   * non-self candidate must pass the PS-1 public-only {@link PublicPeerFilter} (private / loopback
   * / RFC1918 / fly-6PN {@code fdaa::/16} are never shared); the result is de-duplicated and
   * hard-capped at {@code count}. Self is added unconditionally — it is our own configured public
   * advertise address, exactly as {@link #sharePeers} treats it. Pure + side-effect-free so the
   * priority + filter + cap policy is unit-tested without a live relay.
   */
  static List<PeerAddress> sharePeersPreferringDialed(
      PeerAddress self, List<PeerAddress> dialed, List<PeerAddress> knownPublic, int count) {
    if (count <= 0) {
      return List.of();
    }
    java.util.List<PeerAddress> out = new java.util.ArrayList<>(count);
    if (self != null) {
      out.add(self); // always advertise ourselves first — the reachable address peers dial in on
    }
    for (PeerAddress peer : dialed) {
      addPublicDialable(out, peer, count); // dialable listening addresses — highest priority
    }
    for (PeerAddress peer : knownPublic) {
      addPublicDialable(out, peer, count); // ephemeral-source-port peers — only to fill the count
    }
    return List.copyOf(out);
  }

  /**
   * Append {@code peer} to {@code out} iff there is room under {@code cap}, it is genuinely
   * public-dialable ({@link PublicPeerFilter}), and it is not already present (de-dup). A {@code
   * null} peer is ignored. Helper for {@link #sharePeersPreferringDialed}.
   */
  private static void addPublicDialable(List<PeerAddress> out, PeerAddress peer, int cap) {
    if (peer == null || out.size() >= cap) {
      return;
    }
    if (PublicPeerFilter.isPublicDialable(peer) && !out.contains(peer)) {
      out.add(peer);
    }
  }

  /**
   * Resolve the TRUSTED bootstrap peers to up to {@code fanout} distinct upstream endpoints for the
   * multi-follow. The official bootstrap hostname load-balances over several relay IPs (e.g. {@code
   * preview-node.play.dev.cardano.org} → 8 regional relays), so following a bounded, diverse subset
   * of the resolved IPs concurrently lets the window track whichever peer delivers each block first
   * — a tighter tip than one follow. We resolve only the operator-configured bootstrap set (not
   * PeerSharing-discovered peers) so a hostile peer can't re-anchor the served window onto a
   * fake-ahead chain (#52: the crypto-free relay validates nothing it serves).
   *
   * <p>Falls back to the configured host verbatim when it is already an IP literal or DNS
   * resolution fails (the follow's own per-reconnect dial re-resolves it). De-dups by {@code
   * ip:port} and preserves discovery order, so the cap keeps the first (typically nearest) resolved
   * addresses.
   */
  static List<RelayBootstrapDialer.Peer> resolveUpstreams(
      List<RelayBootstrapDialer.Peer> bootstrap, int fanout) {
    int cap = Math.max(1, fanout);
    List<RelayBootstrapDialer.Peer> out = new ArrayList<>();
    LinkedHashSet<String> seen = new LinkedHashSet<>();
    for (RelayBootstrapDialer.Peer peer : bootstrap) {
      try {
        for (InetAddress ip : InetAddress.getAllByName(peer.host())) {
          if (seen.add(ip.getHostAddress() + ":" + peer.port())) {
            out.add(new RelayBootstrapDialer.Peer(ip.getHostAddress(), peer.port()));
          }
        }
      } catch (UnknownHostException unresolvable) {
        // Unresolvable now — follow the host verbatim; its per-reconnect dial resolves it later.
        if (seen.add(peer.host() + ":" + peer.port())) {
          out.add(peer);
        }
      }
    }
    return out.size() > cap ? List.copyOf(out.subList(0, cap)) : List.copyOf(out);
  }

  /** A parsed {@code host:port} advertise target. */
  private record HostPort(String host, int port) {}

  /**
   * Split the advertise {@code host:port} — last-colon split (an IPv4 anycast is the case), with
   * {@code [ipv6]:port} bracket support. A bare host (no colon, or a bracketed IPv6 without a port)
   * defaults to the standard N2N port 3001.
   */
  private static HostPort parseAdvertise(String spec) {
    if (spec.startsWith("[")) { // bracketed IPv6: [::1] or [::1]:3001
      int rb = spec.indexOf(']');
      if (rb < 0) {
        throw new IllegalArgumentException("malformed --advertise (missing ']'): " + spec);
      }
      String host = spec.substring(1, rb);
      boolean hasPort = rb + 1 < spec.length() && spec.charAt(rb + 1) == ':';
      return new HostPort(host, hasPort ? Integer.parseInt(spec.substring(rb + 2)) : 3001);
    }
    int colon = spec.lastIndexOf(':'); // last colon → host:port (IPv4 / DNS)
    if (colon > 0) {
      return new HostPort(spec.substring(0, colon), Integer.parseInt(spec.substring(colon + 1)));
    }
    return new HostPort(spec, 3001); // bare host → default N2N port
  }

  /** The inbound-tx conduit, when tx forwarding is enabled. */
  public Optional<RelayTxForwarder> txForwarder() {
    return Optional.ofNullable(txForwarder);
  }

  @Override
  public void close() {
    running.set(false); // stop the follow loop's reconnect (and the swarm follow loops)
    heartbeat.close(); // stop the relay-fleet health line
    relayDiffusion.close(); // #99: flush any in-flight fan-out diffusion rows
    if (swarm != null) {
      swarm.close();
    }
    if (swarmBodyFetcher != null) {
      swarmBodyFetcher.close(); // release the pooled per-peer body-fetch muxes (#146)
    }
    if (upstreamListener != null) {
      upstreamListener.close(); // topology (i): stop accepting producer dial-ins
    }
    Thread current = follower;
    if (current != null) {
      // Interrupt the follow thread so it does not stay parked on the upstream read until the next
      // upstream message / the socket read-timeout backstop (a virtual thread's blocking socket I/O
      // is interruptible). The follow loop then sees running=false and returns, closing its mux.
      current.interrupt();
    }
    for (Thread netFollow : networkFollowers) {
      netFollow.interrupt(); // stop each freshness network-follow the same way
    }
    relay.close(); // stop accepting + drop the public listener
    window.close(); // release any peer parked at the tip
    if (txForwarder != null) {
      txForwarder.close(); // release a provider parked awaiting a tx
    }
  }
}
