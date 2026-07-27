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
package com.zw3rk.bean.network.protocols.api;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Opens the zw3rk-owned inbound N2N responder bundle behind an owner-neutral, session-owned facade.
 *
 * <p>The supplied {@link ChainView} is strictly read-only: every method returns an immutable value
 * or owned byte snapshot. Inbound transactions and lifecycle/violation observations are copied into
 * a bounded queue for the consumer to drain; the networking implementation never calls back into
 * consumer mutation.
 */
public final class InboundN2nListener {

  private InboundN2nListener() {}

  /**
   * Open and start a real inbound listener. No socket or protocol implementation object escapes.
   */
  public static N2nResponderSession open(Settings settings, ChainView chain) throws IOException {
    Objects.requireNonNull(settings, "settings");
    Objects.requireNonNull(chain, "chain");
    return fromController(new RelayController(settings, chain));
  }

  /** Listener limits and fixed peer-sharing advertisement. */
  public record Settings(
      int port,
      long networkMagic,
      int maxConnections,
      boolean forwardedInbound,
      boolean expectProxyHeader,
      boolean captureTransactions,
      boolean enforceReturnedTransactionBinding,
      int eventBufferCapacity,
      List<PeerDeliveryObserver.Peer> advertisedPeers) {
    public Settings {
      if (port < 0 || port > 65_535) {
        throw new IllegalArgumentException("port must be in [0,65535]");
      }
      if (networkMagic < 0 || networkMagic > 0xFFFF_FFFFL) {
        throw new IllegalArgumentException("networkMagic must be an unsigned word32");
      }
      if (maxConnections < 1) {
        throw new IllegalArgumentException("maxConnections must be positive");
      }
      if (eventBufferCapacity < 1) {
        throw new IllegalArgumentException("eventBufferCapacity must be positive");
      }
      advertisedPeers = List.copyOf(Objects.requireNonNull(advertisedPeers, "advertisedPeers"));
    }

    /** Settings with peer sharing disabled. */
    public Settings(
        int port,
        long networkMagic,
        int maxConnections,
        boolean forwardedInbound,
        boolean expectProxyHeader,
        boolean captureTransactions,
        boolean enforceReturnedTransactionBinding,
        int eventBufferCapacity) {
      this(
          port,
          networkMagic,
          maxConnections,
          forwardedInbound,
          expectProxyHeader,
          captureTransactions,
          enforceReturnedTransactionBinding,
          eventBufferCapacity,
          List.of());
    }
  }

  /**
   * The only consumer-supplied capability: a thread-safe, strictly read-only chain snapshot view.
   *
   * <p>Implementations must return owned byte arrays. The facade clones them again at the provider
   * boundary, so neither side lends mutable buffers to the other.
   */
  public interface ChainView {
    N2nResponderSession.Tip tip();

    Optional<N2nResponderSession.Point> findIntersect(List<N2nResponderSession.Point> points);

    Optional<N2nResponderSession.Header> nextHeader(N2nResponderSession.Point cursor);

    Optional<byte[]> block(N2nResponderSession.Point point);

    default Optional<byte[]> peekBlock(N2nResponderSession.Point point) {
      return block(point);
    }

    default Optional<N2nResponderSession.Point> rollbackPoint(N2nResponderSession.Point cursor) {
      return Optional.empty();
    }

    default boolean servesCursor(N2nResponderSession.Point cursor) {
      return true;
    }
  }

  /**
   * Package-private deterministic controller seam. It exists only so unit tests can prove lifecycle
   * delegation without binding a port; it is not part of the owner-facing API.
   */
  interface Controller extends AutoCloseable {
    void start();

    int port();

    N2nResponderSession.Snapshot snapshot();

    void setConnectionLimit(int limit);

    int shedTo(int target);

    Optional<N2nResponderSession.Event> poll(Duration timeout) throws InterruptedException;

    @Override
    void close();
  }

  static N2nResponderSession fromController(Controller controller) {
    Objects.requireNonNull(controller, "controller");
    controller.start();
    return new Session(controller);
  }

  private static final class Session implements N2nResponderSession {
    private final Controller controller;
    private final AtomicBoolean closed = new AtomicBoolean();

    private Session(Controller controller) {
      this.controller = controller;
    }

    @Override
    public int port() {
      return controller.port();
    }

    @Override
    public Snapshot snapshot() {
      Snapshot snapshot = controller.snapshot();
      return closed.get()
          ? new Snapshot(
              snapshot.activeConnections(),
              snapshot.maxConnections(),
              snapshot.effectiveConnectionLimit(),
              snapshot.droppedEvents(),
              false)
          : snapshot;
    }

    @Override
    public Optional<Event> poll(Duration timeout) throws InterruptedException {
      requireTimeout(timeout);
      if (closed.get()) {
        return Optional.empty();
      }
      return controller.poll(timeout);
    }

    @Override
    public void setConnectionLimit(int limit) {
      int max = snapshot().maxConnections();
      if (limit < 1 || limit > max) {
        throw new IllegalArgumentException("limit must be in [1," + max + "]");
      }
      if (closed.get()) {
        throw new IllegalStateException("responder session is closed");
      }
      controller.setConnectionLimit(limit);
    }

    @Override
    public int shedTo(int target) {
      if (target < 0 || target > snapshot().maxConnections()) {
        throw new IllegalArgumentException("target must be within the connection limit");
      }
      if (closed.get()) {
        return 0;
      }
      return controller.shedTo(target);
    }

    @Override
    public boolean isClosed() {
      return closed.get();
    }

    @Override
    public void close() {
      if (closed.compareAndSet(false, true)) {
        controller.close();
      }
    }
  }

  private static final class RelayController implements Controller {
    private final RelayServer server;
    private final BlockingQueue<N2nResponderSession.Event> events;
    private final AtomicLong droppedEvents = new AtomicLong();
    private final AtomicBoolean running = new AtomicBoolean();

    private RelayController(Settings settings, ChainView chain) throws IOException {
      events = new ArrayBlockingQueue<>(settings.eventBufferCapacity());
      ChainReader reader = adapt(chain, "?", this::emit);
      TxConsumer txConsumer =
          settings.captureTransactions()
              ? new TxConsumer() {
                @Override
                public boolean hasTx(byte[] txId) {
                  return false;
                }

                @Override
                public void receive(byte[] tx) {
                  emit(new N2nResponderSession.Event.Transaction(tx, Instant.now()));
                }

                @Override
                public boolean enforceReturnedTxBinding() {
                  return settings.enforceReturnedTransactionBinding();
                }
              }
              : null;
      server =
          new RelayServer(
              settings.port(),
              settings.networkMagic(),
              reader,
              txConsumer,
              (ignored, peer) -> adapt(chain, peer, this::emit),
              peer -> emit(new N2nResponderSession.Event.Connected(peer, Instant.now())),
              peer -> emit(new N2nResponderSession.Event.Disconnected(peer, Instant.now())),
              settings.maxConnections(),
              settings.forwardedInbound(),
              settings.expectProxyHeader());
      ProtocolViolationLog violationLog =
          ProtocolViolationLog.counting(
              violation ->
                  emit(
                      new N2nResponderSession.Event.Violation(
                          violation.peer(),
                          N2nResponderSession.ViolationKind.valueOf(violation.type().name()),
                          violation.detail(),
                          violation.at())));
      server.violationLog(violationLog);
      if (!settings.advertisedPeers().isEmpty()) {
        List<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> advertised =
            settings.advertisedPeers().stream().map(InboundN2nListener::toInternalPeer).toList();
        server.servePeerSharing(limit -> advertised.subList(0, Math.min(limit, advertised.size())));
      }
    }

    @Override
    public void start() {
      if (running.compareAndSet(false, true)) {
        server.start();
      }
    }

    @Override
    public int port() {
      return server.port();
    }

    @Override
    public N2nResponderSession.Snapshot snapshot() {
      return new N2nResponderSession.Snapshot(
          server.activeConnections(),
          server.maxConnections(),
          server.effectiveMaxConnections(),
          droppedEvents.get(),
          running.get());
    }

    @Override
    public void setConnectionLimit(int limit) {
      server.setEffectiveMaxConnections(limit);
    }

    @Override
    public int shedTo(int target) {
      return server.shedExcess(target);
    }

    @Override
    public Optional<N2nResponderSession.Event> poll(Duration timeout) throws InterruptedException {
      return Optional.ofNullable(events.poll(timeout.toNanos(), TimeUnit.NANOSECONDS));
    }

    @Override
    public void close() {
      if (running.compareAndSet(true, false)) {
        server.close();
      }
    }

    private void emit(N2nResponderSession.Event event) {
      if (!events.offer(event)) {
        droppedEvents.incrementAndGet();
      }
    }
  }

  private interface EventSink {
    void emit(N2nResponderSession.Event event);
  }

  private static ChainReader adapt(ChainView chain, String peer, EventSink events) {
    return new ChainReader() {
      @Override
      public com.zw3rk.bean.network.protocols.Tip tip() {
        N2nResponderSession.Tip tip = chain.tip();
        return new com.zw3rk.bean.network.protocols.Tip(
            toInternal(tip.point()), tip.blockNumber());
      }

      @Override
      public Optional<com.zw3rk.bean.network.protocols.Point> findIntersect(
          List<com.zw3rk.bean.network.protocols.Point> points) {
        List<N2nResponderSession.Point> external =
            points.stream().map(InboundN2nListener::fromInternal).toList();
        return chain.findIntersect(external).map(InboundN2nListener::toInternal);
      }

      @Override
      public Optional<ServedHeader> nextHeader(
          com.zw3rk.bean.network.protocols.Point cursor) {
        return chain
            .nextHeader(fromInternal(cursor))
            .map(header -> new ServedHeader(toInternal(header.point()), header.rawCbor().clone()));
      }

      @Override
      public Optional<byte[]> block(com.zw3rk.bean.network.protocols.Point point) {
        return chain.block(fromInternal(point)).map(byte[]::clone);
      }

      @Override
      public Optional<byte[]> peekBlock(com.zw3rk.bean.network.protocols.Point point) {
        return chain.peekBlock(fromInternal(point)).map(byte[]::clone);
      }

      @Override
      public Optional<com.zw3rk.bean.network.protocols.Point> rollbackPoint(
          com.zw3rk.bean.network.protocols.Point cursor) {
        return chain.rollbackPoint(fromInternal(cursor)).map(InboundN2nListener::toInternal);
      }

      @Override
      public boolean servesCursor(com.zw3rk.bean.network.protocols.Point cursor) {
        return chain.servesCursor(fromInternal(cursor));
      }

      @Override
      public void onServedForward(com.zw3rk.bean.network.protocols.Point point) {
        events.emit(
            new N2nResponderSession.Event.HeaderServed(peer, fromInternal(point), Instant.now()));
      }
    };
  }

  private static com.zw3rk.bean.network.protocols.Point toInternal(
      N2nResponderSession.Point point) {
    return point.isOrigin()
        ? com.zw3rk.bean.network.protocols.Point.ORIGIN
        : com.zw3rk.bean.network.protocols.Point.at(point.slot(), point.hash());
  }

  private static N2nResponderSession.Point fromInternal(
      com.zw3rk.bean.network.protocols.Point point) {
    return point.isOrigin()
        ? N2nResponderSession.Point.origin()
        : N2nResponderSession.Point.at(point.slotNo(), point.hash());
  }

  private static com.zw3rk.bean.network.protocols.peersharing.PeerAddress toInternalPeer(
      PeerDeliveryObserver.Peer peer) {
    try {
      return com.zw3rk.bean.network.protocols.peersharing.PeerAddress.of(
          InetAddress.getByAddress(peer.address()), peer.port());
    } catch (UnknownHostException impossible) {
      throw new IllegalArgumentException("peer address must be 4 or 16 bytes", impossible);
    }
  }

  private static void requireTimeout(Duration timeout) {
    Objects.requireNonNull(timeout, "timeout");
    if (timeout.isNegative()) {
      throw new IllegalArgumentException("timeout must not be negative");
    }
  }
}
