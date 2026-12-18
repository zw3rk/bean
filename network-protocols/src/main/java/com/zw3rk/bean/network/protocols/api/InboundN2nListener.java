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

import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.ProtocolViolationType;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosServable;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Opens the zw3rk-owned inbound N2N responder bundle behind an owner-neutral, session-owned facade.
 *
 * <p>The supplied {@link ChainView} is strictly read-only: every method returns an immutable value
 * or owned byte snapshot. Optional lifecycle/violation telemetry uses a bounded, loss-accounted
 * queue; owner resource accounting can instead use the direct, lossless {@link ConnectionObserver}.
 * Transactions either apply synchronous backpressure through an explicit copied {@link
 * TransactionDelivery} capability or use the queue's lossless-while-running fallback.
 */
public final class InboundN2nListener {
  /** Hard ceiling for one listener, independent of a caller's memory-governor soft limit. */
  public static final int MAX_CONNECTIONS = 4_096;

  /** Hard ceiling for copied lifecycle/transaction observations. */
  public static final int MAX_EVENT_BUFFER_CAPACITY = 65_536;

  /** PeerSharing is a word8 request and never needs a larger fixed advertisement. */
  public static final int MAX_ADVERTISED_PEERS = 255;

  private InboundN2nListener() {}

  /** Open a bound listener. Call {@link N2nResponderSession#start()} when the owner is ready. */
  public static N2nResponderSession open(Settings settings, ChainView chain) throws IOException {
    Objects.requireNonNull(settings, "settings");
    Objects.requireNonNull(chain, "chain");
    return open(
        settings,
        chain,
        ignored -> chain,
        limit -> settings.advertisedPeers()); // HC15: the whole set; the responder selects
  }

  /**
   * Open a bound listener with a distinct view for each accepted peer and a live peer-sharing
   * advertisement.
   *
   * <p>{@code sharedChain} is the compatibility base retained by the underlying listener; serving
   * uses the view returned by {@code peerChains} after the handshake, so owner-local per-peer
   * telemetry and lifecycle state stay outside the provider. {@code peerAdvertisement} is consulted
   * for every request and is ignored when {@link Settings#peerSharingWilling()} is false.
   */
  public static N2nResponderSession open(
      Settings settings,
      ChainView sharedChain,
      ChainViewFactory peerChains,
      PeerAdvertisement peerAdvertisement)
      throws IOException {
    return open(
        settings,
        sharedChain,
        peerChains,
        peerAdvertisement,
        new ConnectionObserver() {
          @Override
          public void onConnected(String peer) {}

          @Override
          public void onDisconnected(String peer) {}
        });
  }

  /**
   * Open a bound listener with direct, lossless connection lifecycle callbacks.
   *
   * <p>The observer is called synchronously by the provider's connection lifecycle and is
   * independent of the bounded {@link N2nResponderSession.Event} telemetry queue. Implementations
   * must be thread-safe, fast, and non-throwing.
   */
  public static N2nResponderSession open(
      Settings settings,
      ChainView sharedChain,
      ChainViewFactory peerChains,
      PeerAdvertisement peerAdvertisement,
      ConnectionObserver connectionObserver)
      throws IOException {
    Objects.requireNonNull(settings, "settings");
    Objects.requireNonNull(sharedChain, "sharedChain");
    Objects.requireNonNull(peerChains, "peerChains");
    Objects.requireNonNull(peerAdvertisement, "peerAdvertisement");
    Objects.requireNonNull(connectionObserver, "connectionObserver");
    return fromController(
        new RelayController(
            settings, sharedChain, peerChains, peerAdvertisement, connectionObserver));
  }

  /**
   * A caller-supplied, per-connection raw Leios-vote notification source — the owner-neutral mirror
   * of {@code LeiosServable.notificationSource()} (PLAN-RELAY-leios-carriage.md §2.3/§A7). Only raw
   * wire-encoded {@code DemoLeiosNotify} bytes cross this boundary (never the demo-wire types
   * themselves), keeping {@link InboundN2nListener}'s public closure owner-neutral — mirrors how
   * {@link LeiosObservationSession} re-encodes the Leios wire into copied bytes rather than
   * exposing its internal message hierarchy. The caller (e.g. a fly relay's byte-bounded vote ring)
   * never sees the demo-wire fetch half either: this facade only ever carries votes, so mux 19
   * stays the pre-existing empty hold regardless.
   */
  public interface LeiosVoteSource {
    /**
     * A fresh subscription for one downstream connection (mirrors {@code notificationSource()}).
     */
    RawSource newSubscription();

    /** One downstream peer's raw notification stream. */
    interface RawSource {
      /** The next raw wire-encoded {@code DemoLeiosNotify} message; blocks until one is ready. */
      byte[] next() throws InterruptedException;

      /** Release this subscription's resources. Called at most once, on disconnect. */
      default void close() {}
    }

    /**
     * The EB body at ({@code slot}, {@code ebHash}), encoded as a {@code MsgLeiosBlock} on the
     * listener's negotiated Leios wire ({@link Settings#leiosWire()}), or empty when this source
     * holds none. The default (empty) keeps every existing implementor votes-only.
     */
    default Optional<byte[]> block(long slot, byte[] ebHash) {
      return Optional.empty();
    }

    /**
     * The raw transactions of the EB at ({@code slot}, {@code ebHash}) selected by {@code
     * chunkBitmaps} (each entry {@code {chunk, bitmap}}, MSB-first as on the wire), in request
     * order. The default (none) keeps every existing implementor votes-only.
     *
     * <p><b>Peer-controlled input.</b> {@code chunkBitmaps} comes from the requesting peer. The
     * wire decoder has already checked its shape: at most {@link
     * com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration#maxBitmapEntries()
     * the wire's entry limit} entries, every bitmap nonzero, chunk numbers strictly ascending and
     * below that limit. It does NOT know the EB: a chunk or a set bit can still name a transaction
     * index past the end of the EB at ({@code slot}, {@code ebHash}), or ask for far more
     * transactions than were offered. The implementation must bound the selection by the EB it
     * holds (skip out-of-range indices, cap the reply) and must not trust the array beyond its
     * shape. A thrown exception is treated as a miss, not charged to the peer.
     *
     * <p><b>Concurrency.</b> {@link #block}, {@link #txs} and {@link #blockTxsShape} are called
     * from one virtual thread per connected peer, so many calls run concurrently, including for the
     * same EB. Implementations must be thread-safe and must not block for long: a slow call stalls
     * only that peer's LeiosFetch responder, but it holds a thread for as long as it blocks.
     */
    default List<byte[]> txs(long slot, byte[] ebHash, long[][] chunkBitmaps) {
      return List.of();
    }

    /**
     * The {@code MsgLeiosBlockTxs} reply layout this source's peers decode on the W42 wire, or
     * empty when the source does not know. The request does not say which layout a peer speaks, so
     * a source that knows (e.g. from the Leios build its testnet runs) states it here, and that
     * layout then applies listener-wide, to every peer. Empty, the default, falls back to the
     * per-host registry of observed replies, and to the tag pin for a host not yet observed.
     */
    default Optional<BlockTxsShape> blockTxsShape() {
      return Optional.empty();
    }

    /** Mirror of the demo-wire reply layouts, kept here so no demo-wire type is public. */
    enum BlockTxsShape {
      /** {@code [4, [* #6.24(bytes)]]}: ouroboros-consensus 840e789b (the rc-2026w42 tag pin). */
      TAG_PIN,
      /** {@code [4, point, bitmaps, [* bytes]]}: consensus be822b1f (published binary). */
      PUBLISHED
    }
  }

  /**
   * The Leios generation this listener's responders speak. It lives in the owner-neutral api
   * package. The listener maps it onto the resource limits when it opens the Leios relay.
   */
  public enum LeiosWire {
    W36,
    W41,
    W42,
    W49;

    com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration limits() {
      return switch (this) {
        case W36 ->
            com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration.W36;
        case W41 ->
            com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration.W41;
        case W42 ->
            com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration.W42;
        case W49 ->
            com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration.W49;
      };
    }
  }

  /**
   * Listener limits and fixed peer-sharing advertisement.
   *
   * @param leiosVoteSource PLAN-RELAY-leios-carriage.md §2.3/§A7: an OPTIONAL caller-supplied
   *     {@link LeiosVoteSource} to serve on mux 18 instead of the hard-coded empty {@link
   *     LeiosRelayStore} (mux 19 serves the source's block()/txs(), empty by default).
   *     Empty preserves today's {@code experimentalLeiosHold} semantics exactly: present ⇒ serve
   *     the caller's votes regardless of {@code experimentalLeiosHold}; empty ⇒ fall back to {@code
   *     experimentalLeiosHold} (a fresh empty {@link LeiosRelayStore}, or no Leios responders at
   *     all when that is also false — byte-for-byte as before this field existed).
   * @param bindAddress the local address the listener binds. Empty, the default, listens on every
   *     interface exactly as before; a caller (typically a test) passes a loopback address to keep
   *     the port off the network and out of reach of a competing bind to the same port number.
   */
  public record Settings(
      int port,
      long networkMagic,
      int maxConnections,
      boolean forwardedInbound,
      boolean expectProxyHeader,
      boolean captureTransactions,
      boolean enforceReturnedTransactionBinding,
      int eventBufferCapacity,
      boolean peerSharingWilling,
      List<PeerDeliveryObserver.Peer> advertisedPeers,
      boolean experimentalLeiosHold,
      Optional<TransactionDelivery> transactionDelivery,
      Optional<LeiosVoteSource> leiosVoteSource,
      LeiosWire leiosWire,
      Optional<java.net.InetAddress> bindAddress) {
    public Settings {
      if (port < 0 || port > 65_535) {
        throw new IllegalArgumentException("port must be in [0,65535]");
      }
      if (networkMagic < 0 || networkMagic > 0xFFFF_FFFFL) {
        throw new IllegalArgumentException("networkMagic must be an unsigned word32");
      }
      if (maxConnections < 1 || maxConnections > MAX_CONNECTIONS) {
        throw new IllegalArgumentException("maxConnections must be in [1," + MAX_CONNECTIONS + "]");
      }
      if (eventBufferCapacity < 1 || eventBufferCapacity > MAX_EVENT_BUFFER_CAPACITY) {
        throw new IllegalArgumentException(
            "eventBufferCapacity must be in [1," + MAX_EVENT_BUFFER_CAPACITY + "]");
      }
      advertisedPeers = List.copyOf(Objects.requireNonNull(advertisedPeers, "advertisedPeers"));
      transactionDelivery = Objects.requireNonNull(transactionDelivery, "transactionDelivery");
      leiosVoteSource = Objects.requireNonNull(leiosVoteSource, "leiosVoteSource");
      if (leiosWire == null) {
        leiosWire = LeiosWire.W36;
      }
      bindAddress = bindAddress == null ? Optional.empty() : bindAddress;
      if (advertisedPeers.size() > MAX_ADVERTISED_PEERS) {
        throw new IllegalArgumentException(
            "advertisedPeers must contain at most " + MAX_ADVERTISED_PEERS + " entries");
      }
      if (!captureTransactions && transactionDelivery.isPresent()) {
        throw new IllegalArgumentException(
            "transactionDelivery requires captureTransactions to be enabled");
      }
    }

    /**
     * Back-compat: the pre-{@code leiosVoteSource} full-arity constructor (12 components) — every
     * existing caller (including {@code RelayService}'s own construction and this test suite) keeps
     * compiling and behaving unchanged. Delegates with {@code leiosVoteSource = Optional.empty()}.
     */
    public Settings(
        int port,
        long networkMagic,
        int maxConnections,
        boolean forwardedInbound,
        boolean expectProxyHeader,
        boolean captureTransactions,
        boolean enforceReturnedTransactionBinding,
        int eventBufferCapacity,
        boolean peerSharingWilling,
        List<PeerDeliveryObserver.Peer> advertisedPeers,
        boolean experimentalLeiosHold,
        Optional<TransactionDelivery> transactionDelivery) {
      this(
          port,
          networkMagic,
          maxConnections,
          forwardedInbound,
          expectProxyHeader,
          captureTransactions,
          enforceReturnedTransactionBinding,
          eventBufferCapacity,
          peerSharingWilling,
          advertisedPeers,
          experimentalLeiosHold,
          transactionDelivery,
          Optional.empty(),
          LeiosWire.W36);
    }

    /**
     * Back-compat: the pre-{@code leiosWire} full-arity constructor (13 components). Existing
     * callers that pass a vote source keep compiling. The wire stays {@link LeiosWire#W36} until
     * {@link #withLeiosWire}.
     */
    public Settings(
        int port,
        long networkMagic,
        int maxConnections,
        boolean forwardedInbound,
        boolean expectProxyHeader,
        boolean captureTransactions,
        boolean enforceReturnedTransactionBinding,
        int eventBufferCapacity,
        boolean peerSharingWilling,
        List<PeerDeliveryObserver.Peer> advertisedPeers,
        boolean experimentalLeiosHold,
        Optional<TransactionDelivery> transactionDelivery,
        Optional<LeiosVoteSource> leiosVoteSource) {
      this(
          port,
          networkMagic,
          maxConnections,
          forwardedInbound,
          expectProxyHeader,
          captureTransactions,
          enforceReturnedTransactionBinding,
          eventBufferCapacity,
          peerSharingWilling,
          advertisedPeers,
          experimentalLeiosHold,
          transactionDelivery,
          leiosVoteSource,
          LeiosWire.W36);
    }

    /** The pre-{@code bindAddress} 14-component form: listens on every interface, as before. */
    public Settings(
        int port,
        long networkMagic,
        int maxConnections,
        boolean forwardedInbound,
        boolean expectProxyHeader,
        boolean captureTransactions,
        boolean enforceReturnedTransactionBinding,
        int eventBufferCapacity,
        boolean peerSharingWilling,
        List<PeerDeliveryObserver.Peer> advertisedPeers,
        boolean experimentalLeiosHold,
        Optional<TransactionDelivery> transactionDelivery,
        Optional<LeiosVoteSource> leiosVoteSource,
        LeiosWire leiosWire) {
      this(
          port,
          networkMagic,
          maxConnections,
          forwardedInbound,
          expectProxyHeader,
          captureTransactions,
          enforceReturnedTransactionBinding,
          eventBufferCapacity,
          peerSharingWilling,
          advertisedPeers,
          experimentalLeiosHold,
          transactionDelivery,
          leiosVoteSource,
          leiosWire,
          Optional.empty());
    }

    /** These settings, listening on {@code address} instead of every interface. */
    public Settings withBindAddress(java.net.InetAddress address) {
      return new Settings(
          port,
          networkMagic,
          maxConnections,
          forwardedInbound,
          expectProxyHeader,
          captureTransactions,
          enforceReturnedTransactionBinding,
          eventBufferCapacity,
          peerSharingWilling,
          advertisedPeers,
          experimentalLeiosHold,
          transactionDelivery,
          leiosVoteSource,
          leiosWire,
          Optional.ofNullable(address));
    }

    /**
     * The generation the Leios responders on this listener speak. {@link LeiosWire#W36} until a
     * caller that knows the armed generation says otherwise. The fly relay lives outside this
     * repository; it passes {@link LeiosWire#W42} here once it has a 24-key genesis.
     */
    public Settings withLeiosWire(LeiosWire wire) {
      return new Settings(
          port,
          networkMagic,
          maxConnections,
          forwardedInbound,
          expectProxyHeader,
          captureTransactions,
          enforceReturnedTransactionBinding,
          eventBufferCapacity,
          peerSharingWilling,
          advertisedPeers,
          experimentalLeiosHold,
          transactionDelivery,
          leiosVoteSource,
          wire,
          bindAddress);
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
          false,
          List.of(),
          false,
          Optional.empty());
    }

    /** Settings with a fixed peer advertisement and the experimental empty Leios hold disabled. */
    public Settings(
        int port,
        long networkMagic,
        int maxConnections,
        boolean forwardedInbound,
        boolean expectProxyHeader,
        boolean captureTransactions,
        boolean enforceReturnedTransactionBinding,
        int eventBufferCapacity,
        List<PeerDeliveryObserver.Peer> advertisedPeers) {
      this(
          port,
          networkMagic,
          maxConnections,
          forwardedInbound,
          expectProxyHeader,
          captureTransactions,
          enforceReturnedTransactionBinding,
          eventBufferCapacity,
          !advertisedPeers.isEmpty(),
          advertisedPeers,
          false,
          Optional.empty());
    }

    /** Settings with an explicit Leios hold flag and no direct transaction delivery. */
    public Settings(
        int port,
        long networkMagic,
        int maxConnections,
        boolean forwardedInbound,
        boolean expectProxyHeader,
        boolean captureTransactions,
        boolean enforceReturnedTransactionBinding,
        int eventBufferCapacity,
        List<PeerDeliveryObserver.Peer> advertisedPeers,
        boolean experimentalLeiosHold) {
      this(
          port,
          networkMagic,
          maxConnections,
          forwardedInbound,
          expectProxyHeader,
          captureTransactions,
          enforceReturnedTransactionBinding,
          eventBufferCapacity,
          !advertisedPeers.isEmpty(),
          advertisedPeers,
          experimentalLeiosHold,
          Optional.empty());
    }
  }

  /**
   * Synchronous copied transaction delivery. The provider applies connection-level backpressure
   * while this call runs; throwing fails that peer's additive TxSubmission2 session explicitly.
   * Implementations must be thread-safe because inbound peer sessions can deliver concurrently.
   */
  public interface TransactionDelivery {
    /**
     * Whether the owner already holds an announced transaction. The id is a provider-owned copy.
     */
    boolean hasTransaction(byte[] transactionId);

    /** Deliver a provider-owned copy of a fetched standalone transaction body. */
    void deliver(byte[] rawCbor);

    /**
     * {@link #deliver(byte[])} with the HardFork era arm the transaction arrived under (a {@code
     * GenTxWire} arm code, {@code -1} when unknown). An owner that forwards the transaction must
     * serve it under this arm: the bytes are that era's transaction, and a peer decodes them with
     * that era's decoder (2026-12-18: a relay re-tagged the Dijkstra tx 4c9349b8 with the Conway
     * arm and the producer refused it). Default: {@link #deliver(byte[])}.
     */
    default void deliver(byte[] rawCbor, int arm) {
      deliver(rawCbor);
    }
  }

  /**
   * Build the strictly read-only chain view for one handshaken peer label.
   *
   * <p>Implementations must be thread-safe: separate connections can ask for views concurrently.
   * The returned view is owned by that peer's responder bundle and must not be {@code null}.
   */
  @FunctionalInterface
  public interface ChainViewFactory {
    ChainView forPeer(String peer);
  }

  /**
   * Return the currently shareable public peers for one PeerSharing request.
   *
   * <p>The listener consults this capability for every request, passes a limit in {@code [0,255]},
   * copies the returned list and addresses, and defensively truncates an over-limit result.
   * Implementations must be thread-safe and must not return {@code null}.
   */
  @FunctionalInterface
  public interface PeerAdvertisement {
    List<PeerDeliveryObserver.Peer> peers(int limit);
  }

  /**
   * Direct connection lifecycle capability for owner-local resource accounting.
   *
   * <p>Unlike optional session telemetry, these callbacks never pass through a bounded queue.
   */
  public interface ConnectionObserver {
    void onConnected(String peer);

    void onDisconnected(String peer);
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

    default void onUnserveableCursor(N2nResponderSession.Point cursor) {}

    default void onServedForward(N2nResponderSession.Point point) {}

    /**
     * As {@link #onServedForward(N2nResponderSession.Point)}, with the ChainSync blocking flag.
     * The default forwards to the one-arg method so an existing view still sees the point. A
     * wrapper must override this form; calling only the one-arg method drops the flag.
     */
    default void onServedForward(N2nResponderSession.Point point, boolean blockingRead) {
      onServedForward(point);
    }

    default void onRequestNext() {}

    default void onAwaitTip() {}

    default void onTipAvailable() {}

    /**
     * Wait for the header after {@code cursor}; event-driven implementations should override this
     * fallback so newly available headers wake responders immediately.
     */
    default Optional<N2nResponderSession.Header> awaitNextHeader(
        N2nResponderSession.Point cursor, Duration timeout) {
      Objects.requireNonNull(cursor, "cursor");
      requireTimeout(timeout);
      long deadlineNanos = System.nanoTime() + timeout.toNanos();
      while (true) {
        Optional<N2nResponderSession.Header> header = nextHeader(cursor);
        if (header.isPresent()) {
          return header;
        }
        if (System.nanoTime() >= deadlineNanos) {
          return Optional.empty();
        }
        try {
          Thread.sleep(ChainReader.AWAIT_POLL_FALLBACK_MILLIS);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return Optional.empty();
        }
      }
    }

    /**
     * Return every block in the inclusive contiguous range. Direct-store implementations should
     * override this fallback to preserve their efficient batch lookup.
     */
    default List<byte[]> blockRange(N2nResponderSession.Point from, N2nResponderSession.Point to) {
      Objects.requireNonNull(from, "from");
      Objects.requireNonNull(to, "to");
      List<byte[]> batch = new ArrayList<>();
      Optional<byte[]> first = block(from);
      if (first.isEmpty()) {
        return batch;
      }
      batch.add(first.get());
      N2nResponderSession.Point cursor = from;
      while (!cursor.equals(to)) {
        Optional<N2nResponderSession.Header> next = nextHeader(cursor);
        if (next.isEmpty()) {
          return List.of();
        }
        cursor = next.get().point();
        Optional<byte[]> body = block(cursor);
        if (body.isEmpty()) {
          return List.of();
        }
        batch.add(body.get());
      }
      return batch;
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

    /** True only after every listener/responder task and resource has stopped. */
    default boolean isTerminated() {
      return true;
    }

    @Override
    void close();
  }

  static N2nResponderSession fromController(Controller controller) {
    Objects.requireNonNull(controller, "controller");
    return new Session(controller);
  }

  static TxConsumer transactionConsumer(
      Settings settings, Consumer<N2nResponderSession.Event> fallbackEvents) {
    Objects.requireNonNull(settings, "settings");
    Objects.requireNonNull(fallbackEvents, "fallbackEvents");
    if (!settings.captureTransactions()) {
      return null;
    }
    return new TxConsumer() {
      @Override
      public boolean hasTx(byte[] txId) {
        return settings
            .transactionDelivery()
            .map(delivery -> delivery.hasTransaction(txId.clone()))
            .orElse(false);
      }

      @Override
      public void receive(byte[] tx) {
        receive(tx, -1);
      }

      @Override
      public void receive(byte[] tx, int arm) {
        Optional<TransactionDelivery> delivery = settings.transactionDelivery();
        if (delivery.isPresent()) {
          delivery.get().deliver(tx.clone(), arm);
        } else {
          fallbackEvents.accept(new N2nResponderSession.Event.Transaction(tx, Instant.now()));
        }
      }

      @Override
      public boolean enforceReturnedTxBinding() {
        return settings.enforceReturnedTransactionBinding();
      }
    };
  }

  private static final class Session implements N2nResponderSession {
    private final Controller controller;
    private final Object lifecycle = new Object();
    private final AtomicBoolean closedDelivered = new AtomicBoolean();
    private boolean closed;
    private boolean started;

    private Session(Controller controller) {
      this.controller = controller;
    }

    @Override
    public void start() {
      synchronized (lifecycle) {
        if (closed) {
          throw new IllegalStateException("responder session is closed");
        }
        if (started) {
          return;
        }
        controller.start();
        started = true;
      }
    }

    @Override
    public int port() {
      return controller.port();
    }

    @Override
    public Snapshot snapshot() {
      Snapshot snapshot = controller.snapshot();
      synchronized (lifecycle) {
        return closed
            ? new Snapshot(
                snapshot.activeConnections(),
                snapshot.maxConnections(),
                snapshot.effectiveConnectionLimit(),
                snapshot.droppedEvents(),
                false)
            : snapshot;
      }
    }

    @Override
    public Optional<Event> poll(Duration timeout) throws InterruptedException {
      requireTimeout(timeout);
      Optional<Event> event = controller.poll(timeout);
      if (event.orElse(null) instanceof Event.Closed) {
        closedDelivered.set(true);
        return event;
      }
      if (event.isEmpty()
          && isClosed()
          && controller.isTerminated()
          && closedDelivered.compareAndSet(false, true)) {
        return Optional.of(new Event.Closed(Instant.now()));
      }
      return event;
    }

    @Override
    public void setConnectionLimit(int limit) {
      int max = snapshot().maxConnections();
      if (limit < 1 || limit > max) {
        throw new IllegalArgumentException("limit must be in [1," + max + "]");
      }
      synchronized (lifecycle) {
        if (closed) {
          throw new IllegalStateException("responder session is closed");
        }
        controller.setConnectionLimit(limit);
      }
    }

    @Override
    public int shedTo(int target) {
      if (target < 0 || target > snapshot().maxConnections()) {
        throw new IllegalArgumentException("target must be within the connection limit");
      }
      synchronized (lifecycle) {
        if (closed) {
          return 0;
        }
        return controller.shedTo(target);
      }
    }

    @Override
    public boolean isClosed() {
      synchronized (lifecycle) {
        return closed;
      }
    }

    @Override
    public void close() {
      synchronized (lifecycle) {
        if (closed && controller.isTerminated()) {
          return;
        }
        closed = true;
      }
      controller.close();
    }
  }

  private static final class RelayController implements Controller {
    private final RelayServer server;
    private final BlockingQueue<N2nResponderSession.Event> events;
    private final AtomicLong droppedEvents = new AtomicLong();
    private final AtomicBoolean running = new AtomicBoolean();
    private final Object closeLifecycle = new Object();
    private boolean closing;
    private boolean terminated;
    private RuntimeException closeFailure;

    private RelayController(
        Settings settings,
        ChainView sharedChain,
        ChainViewFactory peerChains,
        PeerAdvertisement peerAdvertisement,
        ConnectionObserver connectionObserver)
        throws IOException {
      events = new ArrayBlockingQueue<>(settings.eventBufferCapacity());
      ChainReader reader = adapt(sharedChain, "?", this::emit);
      TxConsumer txConsumer = transactionConsumer(settings, this::emitRequired);
      server =
          new RelayServer(
              settings.port(),
              settings.networkMagic(),
              reader,
              txConsumer,
              (ignored, peer) ->
                  adapt(
                      Objects.requireNonNull(
                          peerChains.forPeer(peer), "peerChains returned a null view"),
                      peer,
                      this::emit),
              peer -> {
                emit(new N2nResponderSession.Event.Connected(peer, Instant.now()));
                connectionObserver.onConnected(peer);
              },
              peer -> {
                emit(new N2nResponderSession.Event.Disconnected(peer, Instant.now()));
                connectionObserver.onDisconnected(peer);
              },
              settings.maxConnections(),
              settings.forwardedInbound(),
              settings.expectProxyHeader(),
              settings.bindAddress().orElse(null));
      ProtocolViolationLog violationLog =
          ProtocolViolationLog.counting(
              violation ->
                  emit(
                      new N2nResponderSession.Event.Violation(
                          violation.peer(),
                          violationKind(violation.type()),
                          violation.detail(),
                          violation.at())));
      server.violationLog(violationLog);
      if (settings.peerSharingWilling()) {
        server.servePeerSharing(limit -> advertisedPeers(peerAdvertisement, limit));
      }
      // PLAN-RELAY-leios-carriage.md §2.3/§A7: a caller-supplied vote source (e.g. the fly relay's
      // byte-bounded LeiosVoteBuffer, adapted to raw bytes at the caller's own boundary) is served
      // in preference to the hard-coded empty store — regardless of experimentalLeiosHold, since a
      // caller that went to the trouble of wiring one obviously wants it served. Falling through to
      // experimentalLeiosHold when none is supplied keeps every OTHER caller (FullNodeMain,
      // LeiosFollowMain, ForgeServeMain, and every existing test) byte-for-byte: no source + the
      // flag off starts NO Leios responders at all, exactly as before this field existed — it does
      // not spend two extra virtual threads and a subscription per connection on every
      // non-Leios-carrying listener in the codebase. The adapter built here never leaves this
      // method: only raw bytes crossed the public Settings boundary, and only LeiosServable (a
      // network-protocols-internal type RelayServer already accepts) crosses back out of it.
      Optional<LeiosVoteSource> configuredVoteSource = settings.leiosVoteSource();
      if (configuredVoteSource.isPresent()) {
        server.leiosRelay(
            sourceServable(configuredVoteSource.get(), settings.leiosWire().limits()),
            settings.leiosWire().limits());
      } else if (settings.experimentalLeiosHold()) {
        // The working demo wire remains explicitly pre-freeze. This option only preserves the
        // current protocol-legal empty hold for peers that open ids 18/19. The public signature
        // names LeiosWire; the resource-limit generation is mapped here, inside the listener.
        // leiosWire defaults to W36. A caller that has armed W42 passes it through withLeiosWire.
        server.leiosRelay(new LeiosRelayStore(), settings.leiosWire().limits());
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
    public boolean isTerminated() {
      synchronized (closeLifecycle) {
        return terminated;
      }
    }

    @Override
    public void close() {
      boolean finishHere = false;
      synchronized (closeLifecycle) {
        if (terminated) {
          rethrowCloseFailure();
          return;
        }
        if (!closing) {
          closing = true;
          running.set(false);
          if (server.ownsCurrentTask()) {
            Thread task =
                Thread.ofVirtual()
                    .name("inbound-n2n-close")
                    // WS78: the listener's own shutdown: an Error in it is node-wide.
                    .uncaughtExceptionHandler(NodeFatal.HANDLER)
                    .unstarted(this::finishCloseWithoutThrowing);
            task.start();
            return;
          }
          finishHere = true;
        } else if (server.ownsCurrentTask()) {
          return;
        }
      }
      if (finishHere) {
        finishCloseWithoutThrowing();
      } else {
        awaitTermination();
      }
      synchronized (closeLifecycle) {
        rethrowCloseFailure();
      }
    }

    private void finishCloseWithoutThrowing() {
      RuntimeException failure = null;
      try {
        server.close();
      } catch (RuntimeException closeFailure) {
        failure = closeFailure;
      } finally {
        events.offer(new N2nResponderSession.Event.Closed(Instant.now()));
        synchronized (closeLifecycle) {
          closeFailure = failure;
          terminated = true;
          closeLifecycle.notifyAll();
        }
      }
    }

    private void awaitTermination() {
      synchronized (closeLifecycle) {
        while (!terminated) {
          try {
            closeLifecycle.wait();
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(
                "interrupted while awaiting inbound N2N close", interrupted);
          }
        }
      }
    }

    private void rethrowCloseFailure() {
      if (closeFailure != null) {
        throw closeFailure;
      }
    }

    private void emit(N2nResponderSession.Event event) {
      if (!events.offer(event)) {
        droppedEvents.incrementAndGet();
      }
    }

    /**
     * Transaction bodies are the purpose of the capture surface, so a full bounded queue applies
     * backpressure instead of discarding them. Timed offers observe close and therefore cannot pin
     * a connection task while the listener is joining its owned task tree.
     */
    private void emitRequired(N2nResponderSession.Event event) {
      try {
        do {
          if (events.offer(event, 100, TimeUnit.MILLISECONDS)) {
            return;
          }
        } while (running.get());
        droppedEvents.incrementAndGet();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        droppedEvents.incrementAndGet();
      }
    }
  }

  /**
   * PLAN-RELAY-leios-carriage.md §2.3/§A7: adapt a caller-supplied, owner-neutral {@link
   * LeiosVoteSource} into the {@link LeiosServable} {@link RelayServer#leiosRelay} expects — the
   * demo-wire decode happens HERE, inside the implementation, so no demo-wire type ever appears in
   * a public {@link InboundN2nListener} signature. The fetch half (mux 19) serves whatever bodies
   * and txs the source offers (none by default). A fault in the source is a miss, never a protocol
   * violation charged to the peer.
   */
  private static LeiosServable sourceServable(
      LeiosVoteSource source,
      com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration wire) {
    return new LeiosServable() {
      @Override
      public DemoLeiosNotifyServer.Source notificationSource() {
        return new DecodingSource(source.newSubscription());
      }

      @Override
      public Optional<DemoLeiosFetch.Block> block(DemoPoint point) {
        // The source encodes on the listener's wire; a body it cannot encode or that does not
        // decode as a MsgLeiosBlock is treated as absent (the serve loop skips a miss).
        Optional<byte[]> offered;
        try {
          offered = source.block(point.slot(), point.ebHash());
        } catch (RuntimeException sourceFault) {
          return Optional.empty();
        }
        return (offered == null ? Optional.<byte[]>empty() : offered)
            .flatMap(
                bytes -> {
                  try {
                    return DemoLeiosFetch.decode(bytes, wire) instanceof DemoLeiosFetch.Block b
                        ? Optional.of(b)
                        : Optional.<DemoLeiosFetch.Block>empty();
                  } catch (RuntimeException malformed) {
                    return Optional.empty();
                  }
                });
      }

      @Override
      public List<byte[]> txs(DemoPoint point, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
        long[][] raw = new long[bitmaps.size()][];
        for (int i = 0; i < raw.length; i++) {
          raw[i] = new long[] {bitmaps.get(i).chunk(), bitmaps.get(i).bitmap()};
        }
        try {
          List<byte[]> txs = source.txs(point.slot(), point.ebHash(), raw);
          return txs == null ? List.of() : txs;
        } catch (RuntimeException sourceFault) {
          return List.of();
        }
      }

      @Override
      public Optional<DemoLeiosFetch.BlockTxsShape> fixedBlockTxsShape() {
        // Empty (unknown) leaves the choice to the per-host registry in DemoLeiosFetchServer.
        Optional<LeiosVoteSource.BlockTxsShape> stated;
        try {
          stated = source.blockTxsShape();
        } catch (RuntimeException sourceFault) {
          return Optional.empty();
        }
        return (stated == null ? Optional.<LeiosVoteSource.BlockTxsShape>empty() : stated)
            .map(
                shape ->
                    shape == LeiosVoteSource.BlockTxsShape.PUBLISHED
                        ? DemoLeiosFetch.BlockTxsShape.PUBLISHED
                        : DemoLeiosFetch.BlockTxsShape.TAG_PIN);
      }
    };
  }

  /**
   * Decodes a {@link LeiosVoteSource.RawSource}'s raw bytes into {@link DemoLeiosNotify}, and — as
   * an actual {@link AutoCloseable} (unlike a bare extra method on an anonymous {@link
   * DemoLeiosNotifyServer.Source}) — delegates {@link #close()} to it, so {@link
   * DemoLeiosNotifyServer#serve}'s {@code source instanceof AutoCloseable} finally-block discipline
   * (task #26) actually reaches the caller's underlying subscription.
   */
  private static final class DecodingSource implements DemoLeiosNotifyServer.Source, AutoCloseable {
    private static final System.Logger LOG = System.getLogger(DecodingSource.class.getName());
    private final LeiosVoteSource.RawSource raw;

    private DecodingSource(LeiosVoteSource.RawSource raw) {
      this.raw = raw;
    }

    @Override
    public DemoLeiosNotify next() throws InterruptedException {
      // AD99: the bytes come from the OWNER, not the peer. A message that does not decode is an
      // owner fault: skip it (a miss, as sourceServable does everywhere else) instead of letting
      // serve()'s violation handler charge every subscriber peer with a protocol violation.
      while (true) {
        byte[] bytes = raw.next();
        try {
          return DemoLeiosNotify.decode(bytes);
        } catch (RuntimeException ownerFault) {
          LOG.log(
              System.Logger.Level.WARNING,
              "leios vote source supplied an undecodable notification; skipped (owner fault): {0}",
              String.valueOf(ownerFault.getMessage()));
        }
      }
    }

    @Override
    public void close() {
      raw.close();
    }
  }

  /**
   * Total, compile-checked mapping of the internal violation bucket to the published one (ZD41): a
   * name-based {@code valueOf} threw for any bucket the facade did not mirror, replacing the real
   * event with a bogus PROTOCOL_STATE one.
   */
  static N2nResponderSession.ViolationKind violationKind(ProtocolViolationType type) {
    return switch (type) {
      case HANDSHAKE_REFUSED -> N2nResponderSession.ViolationKind.HANDSHAKE_REFUSED;
      case MALFORMED_CBOR -> N2nResponderSession.ViolationKind.MALFORMED_CBOR;
      case OVER_DEPTH_CBOR -> N2nResponderSession.ViolationKind.OVER_DEPTH_CBOR;
      case OVERSIZED_FRAME -> N2nResponderSession.ViolationKind.OVERSIZED_FRAME;
      case PROTOCOL_STATE -> N2nResponderSession.ViolationKind.PROTOCOL_STATE;
      case HEADER_CRYPTO -> N2nResponderSession.ViolationKind.HEADER_CRYPTO;
    };
  }

  static ChainReader adapt(
      ChainView chain, String peer, Consumer<N2nResponderSession.Event> events) {
    Objects.requireNonNull(chain, "chain");
    Objects.requireNonNull(peer, "peer");
    Objects.requireNonNull(events, "events");
    return new ChainReader() {
      @Override
      public com.zw3rk.bean.network.protocols.Tip tip() {
        N2nResponderSession.Tip tip = chain.tip();
        return new com.zw3rk.bean.network.protocols.Tip(
            ApiPoints.toInternal(tip.point()), tip.blockNumber());
      }

      @Override
      public Optional<com.zw3rk.bean.network.protocols.Point> findIntersect(
          List<com.zw3rk.bean.network.protocols.Point> points) {
        List<N2nResponderSession.Point> external =
            points.stream()
                .filter(ApiPoints::representable)
                .map(ApiPoints::fromInternal)
                .toList();
        return chain.findIntersect(external).map(ApiPoints::toInternal);
      }

      @Override
      public Optional<ServedHeader> nextHeader(com.zw3rk.bean.network.protocols.Point cursor) {
        // AD184: a peer-supplied 1..31-byte hash names no block of any chain.
        if (!ApiPoints.representable(cursor)) {
          return Optional.empty();
        }
        return chain
            .nextHeader(ApiPoints.fromInternal(cursor))
            .map(
                header -> new ServedHeader(ApiPoints.toInternal(header.point()), header.rawCbor()));
      }

      @Override
      public Optional<byte[]> block(com.zw3rk.bean.network.protocols.Point point) {
        // AD184: a peer-supplied 1..31-byte hash names no block of any chain.
        if (!ApiPoints.representable(point)) {
          return Optional.empty();
        }
        return chain.block(ApiPoints.fromInternal(point)).map(byte[]::clone);
      }

      @Override
      public Optional<byte[]> peekBlock(com.zw3rk.bean.network.protocols.Point point) {
        // AD184: a peer-supplied 1..31-byte hash names no block of any chain.
        if (!ApiPoints.representable(point)) {
          return Optional.empty();
        }
        return chain.peekBlock(ApiPoints.fromInternal(point)).map(byte[]::clone);
      }

      @Override
      public Optional<com.zw3rk.bean.network.protocols.Point> rollbackPoint(
          com.zw3rk.bean.network.protocols.Point cursor) {
        // AD184: a peer-supplied 1..31-byte hash names no block of any chain.
        if (!ApiPoints.representable(cursor)) {
          return Optional.empty();
        }
        return chain.rollbackPoint(ApiPoints.fromInternal(cursor)).map(ApiPoints::toInternal);
      }

      @Override
      public boolean servesCursor(com.zw3rk.bean.network.protocols.Point cursor) {
        // AD184: a peer-supplied 1..31-byte hash names no block of any chain.
        if (!ApiPoints.representable(cursor)) {
          return false;
        }
        return chain.servesCursor(ApiPoints.fromInternal(cursor));
      }

      @Override
      public void onUnserveableCursor(com.zw3rk.bean.network.protocols.Point cursor) {
        if (!ApiPoints.representable(cursor)) {
          return;
        }
        chain.onUnserveableCursor(ApiPoints.fromInternal(cursor));
      }

      @Override
      public void onServedForward(com.zw3rk.bean.network.protocols.Point point) {
        onServedForward(point, false);
      }

      @Override
      public void onServedForward(
          com.zw3rk.bean.network.protocols.Point point, boolean blockingRead) {
        N2nResponderSession.Point external = ApiPoints.fromInternal(point);
        chain.onServedForward(external, blockingRead);
        events.accept(new N2nResponderSession.Event.HeaderServed(peer, external, Instant.now()));
      }

      @Override
      public void onRequestNext() {
        chain.onRequestNext();
      }

      @Override
      public void onAwaitTip() {
        chain.onAwaitTip();
      }

      @Override
      public void onTipAvailable() {
        chain.onTipAvailable();
      }

      @Override
      public Optional<ServedHeader> awaitNextHeader(
          com.zw3rk.bean.network.protocols.Point cursor, Duration timeout) {
        // AD184: a peer-supplied 1..31-byte hash names no block of any chain.
        if (!ApiPoints.representable(cursor)) {
          return Optional.empty();
        }
        return chain
            .awaitNextHeader(ApiPoints.fromInternal(cursor), timeout)
            .map(
                header -> new ServedHeader(ApiPoints.toInternal(header.point()), header.rawCbor()));
      }

      @Override
      public List<byte[]> blockRange(
          com.zw3rk.bean.network.protocols.Point from,
          com.zw3rk.bean.network.protocols.Point to) {
        if (!ApiPoints.representable(from) || !ApiPoints.representable(to)) {
          return List.of();
        }
        return chain.blockRange(ApiPoints.fromInternal(from), ApiPoints.fromInternal(to)).stream()
            .map(byte[]::clone)
            .toList();
      }
    };
  }

  private static List<com.zw3rk.bean.network.protocols.peersharing.PeerAddress>
      advertisedPeers(PeerAdvertisement advertisement, int requestedLimit) {
    int limit = Math.max(0, Math.min(requestedLimit, MAX_ADVERTISED_PEERS));
    List<PeerDeliveryObserver.Peer> peers =
        List.copyOf(Objects.requireNonNull(advertisement.peers(limit), "advertised peers"));
    // HC15: the owner is told the requested count but may hand back more (the default
    // advertisement hands back its whole list); the responder's PeerShareSelection picks the reply
    // from what it got, so this keeps up to MAX_ADVERTISED_PEERS rather than the first `limit`.
    return peers.subList(0, Math.min(MAX_ADVERTISED_PEERS, peers.size())).stream()
        .map(InboundN2nListener::toInternalPeer)
        .toList();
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
