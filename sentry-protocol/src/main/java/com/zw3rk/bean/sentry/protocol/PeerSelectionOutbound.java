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
package com.zw3rk.bean.sentry.protocol;

import com.zw3rk.bean.network.protocols.api.OutboundN2nCaptureTransport;
import com.zw3rk.bean.network.protocols.api.PeerDeliveryObserver;
import com.zw3rk.bean.network.protocols.api.PeerSelectionRuntime;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One network's outbound capture behind the immutable network-provider boundary.
 *
 * <p>The provider owns peer selection, every mux and mini-protocol client/server, retry/demotion,
 * discovery, task lifetime, and close. The sentry owns only copied capture/lifecycle events,
 * privacy-safe peer contexts, capture policy, and publication into its event sink.
 *
 * <p>Targets keep {@code active == established == targetPeers}: a sentry captures from every
 * connected peer, with a wider known discovery pool. Configured seeds are permanent local roots so
 * the pool cannot drain to zero.
 */
public final class PeerSelectionOutbound implements AutoCloseable {

  private static final Duration IDLE = Duration.ofSeconds(2);
  private static final Duration HANDSHAKE_TIMEOUT = Duration.ofSeconds(5);
  private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(5);
  private static final Duration KEEP_ALIVE_INTERVAL =
      Duration.ofMillis(CaptureFollow.KEEP_ALIVE_INTERVAL_MILLIS);
  private static final Duration MAX_KEEP_ALIVE_DEADLINE = Duration.ofSeconds(60);
  private static final Duration TELEMETRY_POLL = Duration.ofMillis(250);
  private static final Duration ROOT_REFRESH_INTERVAL = Duration.ofMinutes(5);
  private static final int EVENT_CAPACITY = 4_096;
  private static final long REFUSE_LOG_THROTTLE_NANOS = TimeUnit.SECONDS.toNanos(30);

  private final Network network;
  private final byte[] hmacSecret;
  private final String hmacKeyId;
  private final SentryEventSink sink;
  private final GeoResolver geoResolver;
  private final String sensorRegion;
  private final CaptureState state;
  private final CaptureConfig config;
  private final KnownSet knownSet;
  private final BodyCaptureCoordinator bodyCoordinator;
  private final CaptureFollow capture;
  private final PeerDeliveryObserver observer;
  private final OutboundN2nCaptureTransport transport;
  private final PeerSelectionRuntime runtime;
  private final List<PeerAddress> configuredSeeds;
  private final HostResolver hostResolver;
  private final Duration rootRefreshInterval;
  private final Object rootResolutionLock = new Object();
  private final Map<PeerAddress, Set<PeerDeliveryObserver.Peer>> lastResolvedRoots =
      new LinkedHashMap<>();
  private final ConcurrentHashMap<PeerDeliveryObserver.Peer, PeerContext> contexts =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<PeerDeliveryObserver.Peer, CapturingTxConsumer> txConsumers =
      new ConcurrentHashMap<>();
  private final AtomicLong lastRefuseLogNanos = new AtomicLong();
  private final AtomicBoolean started = new AtomicBoolean();
  private final AtomicBoolean closed = new AtomicBoolean();
  private final int maxActive;
  private final int knownTarget;
  private volatile Thread telemetry;
  private volatile Thread rootRefresher;

  /** Deterministic DNS seam used by the root-refresh tests. */
  @FunctionalInterface
  interface HostResolver {
    InetAddress[] resolve(String host) throws UnknownHostException;
  }

  public PeerSelectionOutbound(
      Network network,
      List<PeerAddress> seeds,
      int targetPeers,
      int connectTimeoutMillis,
      int readTimeoutMillis,
      boolean peerSharing,
      byte[] hmacSecret,
      String hmacKeyId,
      SentryEventSink sink,
      CaptureState state,
      CaptureConfig config,
      KnownSet knownSet,
      BodyCaptureCoordinator bodyCoordinator,
      List<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> advertisedSelf) {
    this(
        network,
        seeds,
        targetPeers,
        connectTimeoutMillis,
        readTimeoutMillis,
        peerSharing,
        hmacSecret,
        hmacKeyId,
        sink,
        state,
        config,
        knownSet,
        bodyCoordinator,
        advertisedSelf,
        BundledGeoResolver.load(),
        "",
        InetAddress::getAllByName,
        ROOT_REFRESH_INTERVAL);
  }

  /**
   * As above, plus the offline coarse geo resolver and this sensor's region label. The raw address
   * is used only while constructing a privacy-safe {@link PeerContext}; it is never published.
   */
  public PeerSelectionOutbound(
      Network network,
      List<PeerAddress> seeds,
      int targetPeers,
      int connectTimeoutMillis,
      int readTimeoutMillis,
      boolean peerSharing,
      byte[] hmacSecret,
      String hmacKeyId,
      SentryEventSink sink,
      CaptureState state,
      CaptureConfig config,
      KnownSet knownSet,
      BodyCaptureCoordinator bodyCoordinator,
      List<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> advertisedSelf,
      GeoResolver geoResolver,
      String sensorRegion) {
    this(
        network,
        seeds,
        targetPeers,
        connectTimeoutMillis,
        readTimeoutMillis,
        peerSharing,
        hmacSecret,
        hmacKeyId,
        sink,
        state,
        config,
        knownSet,
        bodyCoordinator,
        advertisedSelf,
        geoResolver,
        sensorRegion,
        InetAddress::getAllByName,
        ROOT_REFRESH_INTERVAL);
  }

  PeerSelectionOutbound(
      Network network,
      List<PeerAddress> seeds,
      int targetPeers,
      int connectTimeoutMillis,
      int readTimeoutMillis,
      boolean peerSharing,
      byte[] hmacSecret,
      String hmacKeyId,
      SentryEventSink sink,
      CaptureState state,
      CaptureConfig config,
      KnownSet knownSet,
      BodyCaptureCoordinator bodyCoordinator,
      List<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> advertisedSelf,
      GeoResolver geoResolver,
      String sensorRegion,
      HostResolver hostResolver,
      Duration rootRefreshInterval) {
    this.network = network;
    this.hmacSecret = hmacSecret.clone();
    this.hmacKeyId = hmacKeyId;
    this.sink = sink;
    this.geoResolver = geoResolver == null ? GeoResolver.NONE : geoResolver;
    this.sensorRegion = sensorRegion == null ? "" : sensorRegion;
    this.state = Objects.requireNonNull(state, "state");
    this.config = Objects.requireNonNull(config, "config");
    this.knownSet = knownSet;
    this.bodyCoordinator = bodyCoordinator;
    this.capture = new CaptureFollow(network, sink, state, config, bodyCoordinator);
    this.observer = new PeerDeliveryObserver();
    this.configuredSeeds = List.copyOf(Objects.requireNonNull(seeds, "seeds"));
    this.hostResolver = Objects.requireNonNull(hostResolver, "hostResolver");
    this.rootRefreshInterval = Objects.requireNonNull(rootRefreshInterval, "rootRefreshInterval");
    if (rootRefreshInterval.isNegative() || rootRefreshInterval.isZero()) {
      throw new IllegalArgumentException("rootRefreshInterval must be positive");
    }
    this.maxActive = Math.min(100, Math.max(1, targetPeers));
    this.knownTarget = Math.min(10_000, Math.max(64, maxActive * 8));

    Duration readTimeout = Duration.ofMillis(readTimeoutMillis);
    Duration keepAliveDeadline =
        readTimeout.compareTo(MAX_KEEP_ALIVE_DEADLINE) < 0 ? readTimeout : MAX_KEEP_ALIVE_DEADLINE;
    OutboundN2nCaptureTransport.Settings transportSettings =
        new OutboundN2nCaptureTransport.Settings(
            network.magic(),
            Duration.ofMillis(connectTimeoutMillis),
            HANDSHAKE_TIMEOUT,
            readTimeout,
            SHUTDOWN_TIMEOUT,
            EVENT_CAPACITY,
            maxActive,
            peerSharing,
            advertisedSelf.stream()
                .map(peer -> new PeerDeliveryObserver.Peer(peer.addressBytes(), peer.port()))
                .toList());

    OutboundN2nCaptureTransport[] holder = new OutboundN2nCaptureTransport[1];
    this.transport =
        OutboundN2nCaptureTransport.open(
            transportSettings,
            new OutboundN2nCaptureTransport.KeepAlivePolicy(KEEP_ALIVE_INTERVAL, keepAliveDeadline),
            new OutboundN2nCaptureTransport.CaptureDelivery() {
              @Override
              public void deliver(OutboundN2nCaptureTransport.CaptureEvent event) {
                switch (event) {
                  case OutboundN2nCaptureTransport.CaptureEvent.RollForward ignored ->
                      capture.deliver(event, contextFor(event.peer()), holder[0], observer);
                  case OutboundN2nCaptureTransport.CaptureEvent.Rollback ignored ->
                      capture.deliver(event, contextFor(event.peer()), holder[0], observer);
                  case OutboundN2nCaptureTransport.CaptureEvent.TransactionId announcement ->
                      txConsumerFor(announcement.peer()).hasTx(announcement.txId());
                  case OutboundN2nCaptureTransport.CaptureEvent.TransactionBody body ->
                      txConsumerFor(body.peer()).receive(body.rawTransaction());
                }
              }

              @Override
              public boolean hasTransaction(
                  OutboundN2nCaptureTransport.CaptureEvent.TransactionId announcement) {
                return txConsumerFor(announcement.peer()).hasTx(announcement.txId());
              }
            });
    holder[0] = transport;

    PeerSelectionRuntime.Targets targets =
        new PeerSelectionRuntime.Targets(0, knownTarget, maxActive, maxActive);
    this.runtime =
        PeerSelectionRuntime.open(
            new PeerSelectionRuntime.Settings(targets, Set.of(), resolveSeedRoots(), IDLE),
            this::connectWithContext,
            observer);
  }

  /** Start provider telemetry and peer selection exactly once. */
  public void start() {
    if (closed.get()) {
      throw new IllegalStateException("sentry outbound is closed");
    }
    if (started.compareAndSet(false, true)) {
      telemetry =
          Thread.ofVirtual()
              .name("sentry-outbound-telemetry-" + network.tag())
              .start(this::telemetryLoop);
      try {
        runtime.start();
        rootRefresher =
            Thread.ofVirtual()
                .name("sentry-outbound-roots-" + network.tag())
                .start(this::rootRefreshLoop);
      } catch (RuntimeException failure) {
        close();
        throw failure;
      }
    }
  }

  /** Peers currently being captured (hot) — for the heartbeat. */
  public int activePeers() {
    return runtime.snapshot().active().size();
  }

  /** All discovered candidates — for the heartbeat. */
  public int knownPeers() {
    return runtime.snapshot().known().size();
  }

  /** The configured active ceiling — what {@link #setActiveTarget} restores toward. */
  public int maxActiveTarget() {
    return maxActive;
  }

  /**
   * Set the active/established target, clamped to {@code [1,maxActiveTarget()]}. The discovery pool
   * stays wide so restoring after memory pressure can reuse already-known peers.
   */
  public void setActiveTarget(int activeTarget) {
    int active = Math.max(1, Math.min(maxActive, activeTarget));
    runtime.setTargets(new PeerSelectionRuntime.Targets(0, knownTarget, active, active));
  }

  public Network network() {
    return network;
  }

  /** Close and join the complete provider-owned task tree and owner telemetry task. */
  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    Thread refresher = rootRefresher;
    if (refresher != null) {
      refresher.interrupt();
    }
    RuntimeException failure = null;
    try {
      runtime.close();
    } catch (RuntimeException closeFailure) {
      failure = closeFailure;
    }
    try {
      transport.close();
    } catch (RuntimeException closeFailure) {
      failure = accumulate(failure, closeFailure);
    }
    try {
      joinTelemetry();
    } catch (RuntimeException closeFailure) {
      failure = accumulate(failure, closeFailure);
    }
    try {
      joinRootRefresher();
    } catch (RuntimeException closeFailure) {
      failure = accumulate(failure, closeFailure);
    }
    contexts.clear();
    txConsumers.clear();
    if (failure != null) {
      throw failure;
    }
  }

  private Optional<PeerSelectionRuntime.Connection> connectWithContext(
      PeerDeliveryObserver.Peer peer) {
    PeerContext context = newContext(peer);
    contexts.put(peer, context);
    Optional<PeerSelectionRuntime.Connection> connected;
    try {
      connected = transport.connect(peer);
    } catch (RuntimeException failure) {
      contexts.remove(peer, context);
      throw failure;
    }
    if (connected.isEmpty()) {
      contexts.remove(peer, context);
      return Optional.empty();
    }
    return Optional.of(new ContextConnection(connected.orElseThrow(), context));
  }

  private PeerContext contextFor(PeerDeliveryObserver.Peer peer) {
    return contexts.computeIfAbsent(peer, this::newContext);
  }

  private CapturingTxConsumer txConsumerFor(PeerDeliveryObserver.Peer peer) {
    return txConsumers.computeIfAbsent(
        peer,
        ignored ->
            new CapturingTxConsumer(
                sink,
                contextFor(peer),
                config.capturePolicy(),
                state.seenTx(),
                config.computeTxId(),
                network.tag(),
                knownSet,
                bodyCoordinator));
  }

  private PeerContext newContext(PeerDeliveryObserver.Peer peer) {
    try {
      String host = InetAddress.getByAddress(peer.address()).getHostAddress();
      return PeerContext.forPeer(
          network.tag(),
          host,
          peer.port(),
          network.magic(),
          hmacSecret,
          hmacKeyId,
          geoResolver,
          sensorRegion);
    } catch (UnknownHostException impossible) {
      throw new IllegalArgumentException(
          "provider peer address must contain 4 or 16 bytes", impossible);
    }
  }

  private void telemetryLoop() {
    try {
      while (!closed.get()) {
        Optional<OutboundN2nCaptureTransport.Event> event = transport.poll(TELEMETRY_POLL);
        if (event.isEmpty()) {
          continue;
        }
        switch (event.orElseThrow()) {
          case OutboundN2nCaptureTransport.Event.Handshake handshake -> emitHandshake(handshake);
          case OutboundN2nCaptureTransport.Event.HandshakeRefused refused -> logRefused(refused);
          case OutboundN2nCaptureTransport.Event.PeerDiscovery discovery ->
              emitPeerDiscovery(discovery);
          case OutboundN2nCaptureTransport.Event.Closed ignored -> {
            return;
          }
          case OutboundN2nCaptureTransport.Event.RollForward ignored -> {
            // Capture events bypass the telemetry queue in lossless callback mode.
          }
          case OutboundN2nCaptureTransport.Event.Rollback ignored -> {
            // Capture events bypass the telemetry queue in lossless callback mode.
          }
          case OutboundN2nCaptureTransport.Event.Disconnected ignored -> {
            // The provider runtime observes isAlive(), reaps the link, and redials.
          }
          case OutboundN2nCaptureTransport.Event.Violation ignored -> {
            // Diagnostics stay provider-owned; reconnect is driven by the link's liveness.
          }
        }
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private void rootRefreshLoop() {
    while (!closed.get()) {
      try {
        Thread.sleep(rootRefreshInterval);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return;
      }
      if (closed.get()) {
        return;
      }
      try {
        refreshRoots();
      } catch (IllegalStateException closing) {
        if (!closed.get()) {
          throw closing;
        }
        return;
      }
    }
  }

  /** Re-resolve every original configured seed and replace the provider's local roots. */
  void refreshRoots() {
    if (closed.get()) {
      throw new IllegalStateException("sentry outbound is closed");
    }
    runtime.replaceRoots(new PeerSelectionRuntime.Roots(Set.of(), resolveSeedRoots()));
  }

  /** Current provider-local roots, exposed package-private for deterministic refresh tests. */
  Set<PeerDeliveryObserver.Peer> seedRoots() {
    return runtime.roots().local();
  }

  private void emitHandshake(OutboundN2nCaptureTransport.Event.Handshake handshake) {
    PeerContext context = contextFor(handshake.peer());
    sink.publish(
        new SentryPayload.PeerEvent(
            "peer_handshake_complete",
            "outbound",
            String.valueOf(handshake.version()),
            0,
            0,
            handshake.peerSharing() ? "peer-sharing=enabled" : "peer-sharing=disabled",
            context.geo().asn(),
            context.geo().asnOrg(),
            context.geo().countryCode(),
            context.sensorRegion()),
        context);
  }

  private void emitPeerDiscovery(OutboundN2nCaptureTransport.Event.PeerDiscovery discovery) {
    sink.publish(
        new SentryPayload.PeerEvent(
            "peer_sharing", "outbound", String.valueOf(discovery.peers().size()), 0, 0, ""),
        contextFor(discovery.peer()));
  }

  private void logRefused(OutboundN2nCaptureTransport.Event.HandshakeRefused refused) {
    long now = System.nanoTime();
    long last = lastRefuseLogNanos.get();
    if ((last == 0 || now - last >= REFUSE_LOG_THROTTLE_NANOS)
        && lastRefuseLogNanos.compareAndSet(last, now)) {
      System.err.println(
          "bean-sentry: "
              + network.tag()
              + " handshake REFUSED by "
              + peerLabel(refused.peer())
              + ": "
              + refused.reason());
    }
  }

  private void joinTelemetry() {
    Thread task = telemetry;
    if (task == null || task == Thread.currentThread()) {
      return;
    }
    try {
      task.join(SHUTDOWN_TIMEOUT.toMillis());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(
          "interrupted while closing sentry outbound telemetry", interrupted);
    }
    if (task.isAlive()) {
      throw new IllegalStateException("sentry outbound telemetry did not stop");
    }
  }

  private void joinRootRefresher() {
    Thread task = rootRefresher;
    if (task == null || task == Thread.currentThread()) {
      return;
    }
    try {
      task.join(SHUTDOWN_TIMEOUT.toMillis());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(
          "interrupted while closing sentry root refresher", interrupted);
    }
    if (task.isAlive()) {
      throw new IllegalStateException("sentry outbound root refresher did not stop");
    }
  }

  private Set<PeerDeliveryObserver.Peer> resolveSeedRoots() {
    synchronized (rootResolutionLock) {
      for (PeerAddress seed : configuredSeeds) {
        try {
          InetAddress[] addresses = hostResolver.resolve(seed.host());
          if (addresses == null || addresses.length == 0) {
            continue;
          }
          Set<PeerDeliveryObserver.Peer> resolved = new LinkedHashSet<>();
          for (InetAddress address : addresses) {
            resolved.add(PeerDeliveryObserver.Peer.of(address, seed.port()));
          }
          lastResolvedRoots.put(seed, Set.copyOf(resolved));
        } catch (UnknownHostException unresolved) {
          System.err.println(
              "bean-sentry: retaining last roots for unresolvable seed "
                  + seed.host()
                  + ":"
                  + seed.port());
        }
      }
      Set<PeerDeliveryObserver.Peer> combined = new LinkedHashSet<>();
      lastResolvedRoots.values().forEach(combined::addAll);
      return Set.copyOf(combined);
    }
  }

  private static String peerLabel(PeerDeliveryObserver.Peer peer) {
    try {
      return InetAddress.getByAddress(peer.address()).getHostAddress() + ":" + peer.port();
    } catch (UnknownHostException impossible) {
      return "<invalid>:" + peer.port();
    }
  }

  private static RuntimeException accumulate(
      RuntimeException current, RuntimeException additional) {
    if (current == null) {
      return additional;
    }
    current.addSuppressed(additional);
    return current;
  }

  private final class ContextConnection implements PeerSelectionRuntime.Connection {
    private final PeerSelectionRuntime.Connection delegate;
    private final PeerDeliveryObserver.Peer peer;
    private final PeerContext context;

    private ContextConnection(PeerSelectionRuntime.Connection delegate, PeerContext context) {
      this.delegate = delegate;
      this.peer = delegate.peer();
      this.context = context;
    }

    @Override
    public PeerDeliveryObserver.Peer peer() {
      return peer;
    }

    @Override
    public void activate() {
      delegate.activate();
    }

    @Override
    public void deactivate() {
      delegate.deactivate();
    }

    @Override
    public List<PeerDeliveryObserver.Peer> discover(int limit) {
      return delegate.discover(limit);
    }

    @Override
    public boolean isAlive() {
      return delegate.isAlive();
    }

    @Override
    public boolean supportsPeerSharing() {
      return delegate.supportsPeerSharing();
    }

    @Override
    public void close() {
      try {
        delegate.close();
      } finally {
        contexts.remove(peer, context);
        txConsumers.remove(peer);
      }
    }
  }
}
