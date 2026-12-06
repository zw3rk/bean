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

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Suppressing;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.blockfetch.FetchedBlockVerifier;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAlive;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingClient;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingProtocolViolation;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingServer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Provider-owned outbound N2N dial, handshake, responder, capture, block-fetch, and peer-sharing
 * transport.
 *
 * <p>Consumers receive only copied events and facade-owned connection capabilities. The provider
 * owns every mux, protocol client/server, and task; connection and transport close retain, cancel,
 * and join their complete task trees before returning.
 */
public final class OutboundN2nCaptureTransport
    implements PeerSelectionRuntime.Transport, AutoCloseable {
  public static final int MAX_EVENT_CAPACITY = 65_536;
  public static final int MAX_CONNECTIONS = 1_000;
  public static final int MAX_ADVERTISED_PEERS = 255;

  /**
   * Bound on consecutive unparseable live ChainSync headers from one upstream (ZD43). Each one
   * emits a CORRUPTION violation; an upstream that never sends a parseable header would otherwise
   * pin the link task and flood the event queue forever. Reaching the bound ends the link as a
   * protocol violation.
   */
  static final int MAX_CONSECUTIVE_UNPARSEABLE_HEADERS = 1_024;

  private final Settings settings;
  private final Dialer dialer;
  private final Optional<CaptureDelivery> captureDelivery;
  private final BlockingQueue<Event> events;
  private final ThreadLocal<Integer> deliveringDepth = ThreadLocal.withInitial(() -> 0);
  private final Object lifecycle = new Object();
  private final Object overflowLock = new Object();
  private final AtomicLong droppedEvents = new AtomicLong();
  private final Map<PeerDeliveryObserver.Peer, TrackedLink> links = new LinkedHashMap<>();
  private boolean closed;
  private boolean closeComplete;
  private int inFlightDials;

  private OutboundN2nCaptureTransport(
      Settings settings, Dialer dialer, Optional<CaptureDelivery> captureDelivery) {
    this.settings = Objects.requireNonNull(settings, "settings");
    this.dialer = Objects.requireNonNull(dialer, "dialer");
    this.captureDelivery = Objects.requireNonNull(captureDelivery, "captureDelivery");
    events = new ArrayBlockingQueue<>(settings.eventCapacity());
  }

  /** Construct the real provider-owned TCP/N2N transport. */
  public static OutboundN2nCaptureTransport open(Settings settings) {
    Objects.requireNonNull(settings, "settings");
    return open(settings, defaultKeepAlivePolicy(settings), true, Optional.empty());
  }

  /**
   * The default keepalive cadence: probe every {@code readTimeout}, with the library's response
   * deadline clamped to {@code readTimeout} so the bearer cannot time out before the probe does
   * (ZD147). The sibling overload rejects a deadline above the read timeout; this default must
   * never build one.
   */
  static KeepAlivePolicy defaultKeepAlivePolicy(Settings settings) {
    Duration deadline = KeepAliveClient.DEFAULT_RESPONSE_TIMEOUT;
    if (deadline.compareTo(settings.readTimeout()) > 0) {
      deadline = settings.readTimeout();
    }
    return new KeepAlivePolicy(settings.readTimeout(), deadline);
  }

  /**
   * Construct the real provider-owned TCP/N2N transport with an explicit keepalive cadence and
   * per-probe response deadline.
   *
   * <p>The deadline cannot exceed the mux's steady-state read timeout: otherwise the bearer could
   * close first and the advertised keepalive deadline would not be the bound callers selected.
   */
  public static OutboundN2nCaptureTransport open(
      Settings settings, KeepAlivePolicy keepAlivePolicy) {
    return open(settings, keepAlivePolicy, true, Optional.empty());
  }

  /**
   * Construct the real provider-owned transport with lossless capture delivery.
   *
   * <p>Chain and transaction callbacks run synchronously on that peer's owned protocol task, so one
   * protocol stream is ordered and backpressured while different peers remain concurrent. Capture
   * events bypass the bounded poll queue; handshake, discovery, violation, disconnect, and the
   * single terminal {@link Event.Closed} remain available through {@link #poll}. A callback may
   * call {@link #fetchBlock}, {@link #poll}, or {@link #close}; reentrant close never joins the
   * callback's own task.
   */
  public static OutboundN2nCaptureTransport open(
      Settings settings, KeepAlivePolicy keepAlivePolicy, CaptureDelivery captureDelivery) {
    return open(
        settings,
        keepAlivePolicy,
        true,
        Optional.of(Objects.requireNonNull(captureDelivery, "captureDelivery")));
  }

  private static OutboundN2nCaptureTransport open(
      Settings settings,
      KeepAlivePolicy keepAlivePolicy,
      boolean validateAgainstReadTimeout,
      Optional<CaptureDelivery> captureDelivery) {
    Objects.requireNonNull(settings, "settings");
    Objects.requireNonNull(keepAlivePolicy, "keepAlivePolicy");
    Objects.requireNonNull(captureDelivery, "captureDelivery");
    if (validateAgainstReadTimeout
        && keepAlivePolicy.responseDeadline().compareTo(settings.readTimeout()) > 0) {
      throw new IllegalArgumentException("keepalive responseDeadline must not exceed readTimeout");
    }
    OutboundN2nCaptureTransport[] holder = new OutboundN2nCaptureTransport[1];
    Optional<TransactionCapture> transactionCapture =
        captureDelivery.map(
            ignored ->
                new TransactionCapture() {
                  @Override
                  public boolean hasTransaction(PeerDeliveryObserver.Peer peer, byte[] txId) {
                    return holder[0].hasTransaction(
                        new CaptureEvent.TransactionId(peer, txId, Instant.now()));
                  }

                  @Override
                  public void receiveTransaction(PeerDeliveryObserver.Peer peer, byte[] raw) {
                    holder[0].deliver(new CaptureEvent.TransactionBody(peer, raw, Instant.now()));
                  }
                });
    OutboundN2nCaptureTransport transport =
        new OutboundN2nCaptureTransport(
            settings,
            (peer, configured) ->
                RealLink.connect(
                    peer,
                    configured,
                    keepAlivePolicy,
                    event -> holder[0].emit(event),
                    transactionCapture),
            captureDelivery);
    holder[0] = transport;
    return transport;
  }

  /** Count one more consecutive unparseable header; past the bound the link ends (ZD43). */
  static int nextUnparseableStreak(int streak) {
    if (streak >= MAX_CONSECUTIVE_UNPARSEABLE_HEADERS) {
      throw new ProtocolException(
          "more than "
              + MAX_CONSECUTIVE_UNPARSEABLE_HEADERS
              + " consecutive unparseable ChainSync headers");
    }
    return streak + 1;
  }

  /**
   * Whether a link-task failure is an ordinary disconnect rather than peer misbehaviour (ZD146): a
   * failure while the link is already closing, or a mux transport fault (EOF, reset, closed
   * channel). Frame-level mux violations (oversize, bad mini-protocol, short SDU) still count.
   */
  static boolean routineDisconnect(RuntimeException failure, boolean linkAlive) {
    if (!(failure instanceof MuxException mux)) {
      return false;
    }
    String message = mux.getMessage();
    return !linkAlive
        || mux.idlePeerClose()
        || mux.closedChannelId() >= 0
        || mux.getCause() instanceof java.io.IOException
        || (message != null && message.startsWith("bearer reached end of stream"));
  }

  /** Package-private deterministic factory for offline tests. */
  static OutboundN2nCaptureTransport fromDialer(Settings settings, Dialer dialer) {
    return new OutboundN2nCaptureTransport(settings, dialer, Optional.empty());
  }

  /** Package-private deterministic callback-mode factory for offline lifecycle tests. */
  static OutboundN2nCaptureTransport fromDialer(
      Settings settings, Dialer dialer, CaptureDelivery captureDelivery) {
    return new OutboundN2nCaptureTransport(
        settings, dialer, Optional.of(Objects.requireNonNull(captureDelivery, "captureDelivery")));
  }

  @Override
  public Optional<PeerSelectionRuntime.Connection> connect(PeerDeliveryObserver.Peer peer) {
    Objects.requireNonNull(peer, "peer");
    synchronized (lifecycle) {
      if (closed || links.size() + inFlightDials >= settings.maxConnections()) {
        return Optional.empty();
      }
      inFlightDials++;
    }

    Optional<Link> result;
    try {
      result = Objects.requireNonNull(dialer.connect(peer, settings), "dialer result");
    } catch (RuntimeException failure) {
      result = Optional.empty();
    }

    Link candidate = result.orElse(null);
    boolean matchesRequestedPeer = false;
    if (candidate != null) {
      try {
        matchesRequestedPeer = peer.equals(candidate.peer());
      } catch (RuntimeException ignored) {
        // A malformed deterministic/provider link is rejected and closed below.
      }
    }

    TrackedLink accepted = null;
    Link rejected = null;
    TrackedLink previous = null;
    synchronized (lifecycle) {
      if (candidate != null) {
        if (closed || !matchesRequestedPeer || links.size() >= settings.maxConnections()) {
          rejected = candidate;
        } else {
          accepted = new TrackedLink(peer, candidate);
          previous = links.put(peer, accepted);
        }
      }
    }
    try {
      if (previous != null) {
        safeClose(previous);
      }
      if (rejected != null) {
        safeClose(rejected);
      }
    } finally {
      synchronized (lifecycle) {
        inFlightDials--;
        lifecycle.notifyAll();
      }
    }
    return Optional.ofNullable(accepted);
  }

  /**
   * Poll a copied legacy capture or lifecycle event.
   *
   * <p>In callback mode capture events bypass this bounded queue, while lifecycle and diagnostic
   * telemetry retain it.
   */
  public Optional<Event> poll(Duration timeout) throws InterruptedException {
    requireNonNegative(timeout, "timeout");
    return Optional.ofNullable(events.poll(timeout.toNanos(), TimeUnit.NANOSECONDS));
  }

  /**
   * Fetch one raw block from an active peer without exposing its BlockFetch client/channel. The
   * peer's answer is always returned, with the verdict of {@link #judge} on it (HC56): capture
   * everything, verify and flag, never reject — the forensic posture of the capture API. A block
   * that does not bind to {@code point}, or that bean cannot decode, comes back flagged, not thrown
   * away.
   */
  public Optional<FetchedBlock> fetchBlock(
      PeerDeliveryObserver.Peer peer, N2nResponderSession.Point point) {
    TrackedLink link;
    synchronized (lifecycle) {
      link = links.get(Objects.requireNonNull(peer, "peer"));
    }
    if (link == null) {
      return Optional.empty();
    }
    Objects.requireNonNull(point, "point");
    return link.fetchBlock(point).map(raw -> judge(point, raw));
  }

  /**
   * One block a peer returned for a named point, exactly as fetched, with bean's verdict on it.
   *
   * @param bytes the block as the peer sent it (a copy on the way in and out)
   * @param verified whether it binds to the point that named it (see {@link #judge})
   * @param reason why it does not, or empty when {@code verified}
   */
  public record FetchedBlock(byte[] bytes, boolean verified, String reason) {
    public FetchedBlock {
      bytes = Objects.requireNonNull(bytes, "bytes").clone();
      reason = Objects.requireNonNull(reason, "reason");
    }

    @Override
    public byte[] bytes() {
      return bytes.clone();
    }
  }

  /**
   * HC56: judge a block fetched for {@code point} as every other ingestion path binds one ({@link
   * FetchedBlockVerifier}): its header must hash to {@code point}'s hash at its slot, and its body
   * must hash to that header's body hash. With no ChainSync header in hand the block's own header
   * is the expectation, and the point's hash pins it. Never throws on the block: an undecodable
   * block, an era bean does not parse, or any mismatch is a flagged result with its reason (owner
   * directive for the capture API: verify and flag, never reject).
   */
  static FetchedBlock judge(N2nResponderSession.Point point, byte[] raw) {
    com.zw3rk.bean.network.protocols.Point internal = ApiPoints.toInternal(point);
    try {
      BlockView view;
      try {
        view = BlockView.decode(raw);
      } catch (RuntimeException undecodable) {
        return new FetchedBlock(
            raw, false, "undecodable block at " + internal + ": " + undecodable.getMessage());
      }
      FetchedBlockVerifier.verify(raw, view.header(), internal);
      return new FetchedBlock(raw, true, "");
    } catch (RuntimeException mismatch) {
      return new FetchedBlock(raw, false, String.valueOf(mismatch.getMessage()));
    }
  }

  /** Close and join every link, reject/close late dials, then publish exactly one CLOSED event. */
  @Override
  public void close() {
    List<TrackedLink> snapshot;
    synchronized (lifecycle) {
      if (closed) {
        if (deliveringDepth.get() > 0) {
          // Another callback is coordinating close and may be joining this callback's RealLink.
          // Waiting for closeComplete here would complete that cross-link join cycle.
          return;
        }
        awaitCloseComplete();
        return;
      }
      closed = true;
      snapshot = List.copyOf(links.values());
      links.clear();
    }
    RuntimeException failure = closeAll(snapshot);
    try {
      awaitDials();
    } catch (RuntimeException awaitFailure) {
      failure = Suppressing.accumulate(failure, awaitFailure);
    }
    List<TrackedLink> residue;
    synchronized (lifecycle) {
      residue = List.copyOf(links.values());
      links.clear();
    }
    failure = Suppressing.accumulate(failure, closeAll(residue));
    events.clear();
    events.offer(new Event.Closed(Instant.now()));
    synchronized (lifecycle) {
      closeComplete = true;
      lifecycle.notifyAll();
    }
    if (failure != null) {
      throw failure;
    }
  }

  void emit(Event event) {
    Objects.requireNonNull(event, "event");
    synchronized (lifecycle) {
      if (closed) {
        return;
      }
    }
    if (captureDelivery.isPresent()) {
      switch (event) {
        case Event.RollForward forward -> {
          deliver(
              new CaptureEvent.RollForward(
                  forward.peer(),
                  forward.point(),
                  forward.tip(),
                  forward.rawHeaderCborForCapture(),
                  forward.at()));
          return;
        }
        case Event.Rollback rollback -> {
          deliver(
              new CaptureEvent.Rollback(
                  rollback.peer(), rollback.point(), rollback.tip(), rollback.at()));
          return;
        }
        default -> {
          // Lifecycle and diagnostic telemetry retains the legacy bounded poll queue.
        }
      }
    }
    if (!events.offer(event)) {
      overflow(peerOf(event));
    }
  }

  /**
   * Queue-full path (ZD44). Link tasks emit concurrently: serialise the replacement and retry the
   * marker until it lands, so a racing emitter that refills the freed slot cannot swallow the
   * OVERFLOW marker. Every lost event (the new one and each evicted one) is counted and the running
   * total is reported in the marker.
   */
  private void overflow(PeerDeliveryObserver.Peer peer) {
    synchronized (overflowLock) {
      long lost = droppedEvents.incrementAndGet();
      Event.Violation marker =
          new Event.Violation(
              peer,
              FailureKind.OVERFLOW,
              "outbound N2N capture event capacity exceeded; " + lost + " events dropped so far",
              Instant.now());
      while (!events.offer(marker)) {
        Event evicted = events.poll();
        if (evicted != null && !isOverflowMarker(evicted)) {
          droppedEvents.incrementAndGet();
        }
      }
    }
  }

  private static boolean isOverflowMarker(Event event) {
    return event instanceof Event.Violation violation && violation.kind() == FailureKind.OVERFLOW;
  }

  /** Events lost to queue overflow since construction, for tests and diagnostics. */
  long droppedEvents() {
    return droppedEvents.get();
  }

  private void deliver(CaptureEvent event) {
    int depth = deliveringDepth.get();
    deliveringDepth.set(depth + 1);
    try {
      captureDelivery.orElseThrow().deliver(event);
    } catch (RuntimeException failure) {
      emit(new Event.Violation(event.peer(), FailureKind.DELIVERY, detail(failure), Instant.now()));
      throw new DeliveryFailure(failure);
    } finally {
      if (depth == 0) {
        deliveringDepth.remove();
      } else {
        deliveringDepth.set(depth);
      }
    }
  }

  private boolean hasTransaction(CaptureEvent.TransactionId event) {
    int depth = deliveringDepth.get();
    deliveringDepth.set(depth + 1);
    try {
      return captureDelivery.orElseThrow().hasTransaction(event);
    } catch (RuntimeException failure) {
      emit(new Event.Violation(event.peer(), FailureKind.DELIVERY, detail(failure), Instant.now()));
      throw new DeliveryFailure(failure);
    } finally {
      if (depth == 0) {
        deliveringDepth.remove();
      } else {
        deliveringDepth.set(depth);
      }
    }
  }

  private void awaitDials() {
    long deadline = System.nanoTime() + settings.shutdownTimeout().toNanos();
    synchronized (lifecycle) {
      while (inFlightDials != 0) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
          throw new IllegalStateException("outbound N2N dials survived close");
        }
        try {
          TimeUnit.NANOSECONDS.timedWait(lifecycle, remaining);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new IllegalStateException("interrupted while awaiting outbound dials", interrupted);
        }
      }
    }
  }

  private void awaitCloseComplete() {
    long deadline = System.nanoTime() + settings.shutdownTimeout().toNanos();
    while (!closeComplete) {
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0) {
        throw new IllegalStateException("outbound N2N transport close did not complete");
      }
      try {
        TimeUnit.NANOSECONDS.timedWait(lifecycle, remaining);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("interrupted while awaiting outbound close", interrupted);
      }
    }
  }

  /** Bounded transport settings. */
  public record Settings(
      long networkMagic,
      Duration connectTimeout,
      Duration handshakeTimeout,
      Duration readTimeout,
      Duration shutdownTimeout,
      int eventCapacity,
      int maxConnections,
      boolean peerSharingWilling,
      List<PeerDeliveryObserver.Peer> advertisedPeers) {
    public Settings {
      if (networkMagic < 0 || networkMagic > 0xFFFF_FFFFL) {
        throw new IllegalArgumentException("networkMagic must be an unsigned word32");
      }
      requirePositive(connectTimeout, "connectTimeout");
      requirePositive(handshakeTimeout, "handshakeTimeout");
      requirePositive(readTimeout, "readTimeout");
      requirePositive(shutdownTimeout, "shutdownTimeout");
      if (eventCapacity < 1 || eventCapacity > MAX_EVENT_CAPACITY) {
        throw new IllegalArgumentException(
            "eventCapacity must be in [1," + MAX_EVENT_CAPACITY + "]");
      }
      if (maxConnections < 1 || maxConnections > MAX_CONNECTIONS) {
        throw new IllegalArgumentException("maxConnections must be in [1," + MAX_CONNECTIONS + "]");
      }
      advertisedPeers = List.copyOf(Objects.requireNonNull(advertisedPeers, "advertisedPeers"));
      if (advertisedPeers.size() > MAX_ADVERTISED_PEERS) {
        throw new IllegalArgumentException(
            "advertisedPeers must contain at most " + MAX_ADVERTISED_PEERS + " entries");
      }
    }

    /**
     * Back-compatible settings: infer willingness from a non-empty advertisement. New callers
     * should pass {@code peerSharingWilling} explicitly so willingness and current contents remain
     * independent.
     */
    public Settings(
        long networkMagic,
        Duration connectTimeout,
        Duration handshakeTimeout,
        Duration readTimeout,
        Duration shutdownTimeout,
        int eventCapacity,
        int maxConnections,
        List<PeerDeliveryObserver.Peer> advertisedPeers) {
      this(
          networkMagic,
          connectTimeout,
          handshakeTimeout,
          readTimeout,
          shutdownTimeout,
          eventCapacity,
          maxConnections,
          !advertisedPeers.isEmpty(),
          advertisedPeers);
    }
  }

  /** Independent keepalive probe cadence and response deadline. */
  public record KeepAlivePolicy(Duration interval, Duration responseDeadline) {
    public KeepAlivePolicy {
      requirePositive(interval, "interval");
      requirePositive(responseDeadline, "responseDeadline");
    }
  }

  /** Stable capture failure categories. */
  public enum FailureKind {
    CORRUPTION,
    PROTOCOL,
    DISCONNECTED,
    OVERFLOW,
    DELIVERY
  }

  /** Owner-neutral lossless capture values delivered outside the bounded telemetry queue. */
  public sealed interface CaptureEvent {
    PeerDeliveryObserver.Peer peer();

    Instant at();

    record RollForward(
        PeerDeliveryObserver.Peer peer,
        N2nResponderSession.Point point,
        N2nResponderSession.Tip tip,
        byte[] rawHeaderCbor,
        Instant at)
        implements CaptureEvent {
      public RollForward {
        Objects.requireNonNull(peer, "peer");
        Objects.requireNonNull(point, "point");
        Objects.requireNonNull(tip, "tip");
        Objects.requireNonNull(rawHeaderCbor, "rawHeaderCbor");
        Objects.requireNonNull(at, "at");
        rawHeaderCbor = rawHeaderCbor.clone();
      }

      @Override
      public byte[] rawHeaderCbor() {
        return rawHeaderCbor.clone();
      }
    }

    record Rollback(
        PeerDeliveryObserver.Peer peer,
        N2nResponderSession.Point point,
        N2nResponderSession.Tip tip,
        Instant at)
        implements CaptureEvent {
      public Rollback {
        Objects.requireNonNull(peer, "peer");
        Objects.requireNonNull(point, "point");
        Objects.requireNonNull(tip, "tip");
        Objects.requireNonNull(at, "at");
      }
    }

    record TransactionId(PeerDeliveryObserver.Peer peer, byte[] txId, Instant at)
        implements CaptureEvent {
      public TransactionId {
        Objects.requireNonNull(peer, "peer");
        Objects.requireNonNull(txId, "txId");
        Objects.requireNonNull(at, "at");
        txId = txId.clone();
      }

      @Override
      public byte[] txId() {
        return txId.clone();
      }
    }

    record TransactionBody(PeerDeliveryObserver.Peer peer, byte[] rawTransaction, Instant at)
        implements CaptureEvent {
      public TransactionBody {
        Objects.requireNonNull(peer, "peer");
        Objects.requireNonNull(rawTransaction, "rawTransaction");
        Objects.requireNonNull(at, "at");
        rawTransaction = rawTransaction.clone();
      }

      @Override
      public byte[] rawTransaction() {
        return rawTransaction.clone();
      }
    }
  }

  /**
   * Synchronous per-peer capture delivery.
   *
   * <p>Returning acknowledges the event and lets that peer's protocol task advance. Transaction
   * announcements use {@link #hasTransaction} for the owner's synchronous fetch/skip decision.
   * Throwing fails the link with {@link FailureKind#DELIVERY}; the provider never skips ahead after
   * a rejected event.
   */
  @FunctionalInterface
  public interface CaptureDelivery {
    void deliver(CaptureEvent event);

    /**
     * Observe an announced transaction id and return whether the owner already holds its body.
     *
     * <p>The default delivers the copied announcement and requests the body. Owners with a
     * seen-cache override this decision while retaining synchronous per-peer ordering.
     */
    default boolean hasTransaction(CaptureEvent.TransactionId announcement) {
      deliver(announcement);
      return false;
    }
  }

  /** Immutable copied events. */
  public sealed interface Event {
    Instant at();

    record Handshake(PeerDeliveryObserver.Peer peer, int version, boolean peerSharing, Instant at)
        implements Event {
      public Handshake {
        Objects.requireNonNull(peer, "peer");
        Objects.requireNonNull(at, "at");
      }
    }

    record HandshakeRefused(PeerDeliveryObserver.Peer peer, String reason, Instant at)
        implements Event {
      public HandshakeRefused {
        Objects.requireNonNull(peer, "peer");
        requireText(reason, "reason");
        Objects.requireNonNull(at, "at");
      }
    }

    record PeerDiscovery(
        PeerDeliveryObserver.Peer peer, List<PeerDeliveryObserver.Peer> peers, Instant at)
        implements Event {
      public PeerDiscovery {
        Objects.requireNonNull(peer, "peer");
        peers = List.copyOf(Objects.requireNonNull(peers, "peers"));
        Objects.requireNonNull(at, "at");
      }
    }

    record RollForward(
        PeerDeliveryObserver.Peer peer,
        N2nResponderSession.Point point,
        N2nResponderSession.Tip tip,
        byte[] rawHeaderCbor,
        Instant at)
        implements Event {
      public RollForward {
        Objects.requireNonNull(peer, "peer");
        Objects.requireNonNull(point, "point");
        Objects.requireNonNull(tip, "tip");
        Objects.requireNonNull(rawHeaderCbor, "rawHeaderCbor");
        Objects.requireNonNull(at, "at");
        rawHeaderCbor = rawHeaderCbor.clone();
      }

      @Override
      public byte[] rawHeaderCbor() {
        return rawHeaderCbor.clone();
      }

      byte[] rawHeaderCborForCapture() {
        return rawHeaderCbor;
      }
    }

    record Rollback(
        PeerDeliveryObserver.Peer peer,
        N2nResponderSession.Point point,
        N2nResponderSession.Tip tip,
        Instant at)
        implements Event {
      public Rollback {
        Objects.requireNonNull(peer, "peer");
        Objects.requireNonNull(point, "point");
        Objects.requireNonNull(tip, "tip");
        Objects.requireNonNull(at, "at");
      }
    }

    record Disconnected(PeerDeliveryObserver.Peer peer, String detail, Instant at)
        implements Event {
      public Disconnected {
        Objects.requireNonNull(peer, "peer");
        requireText(detail, "detail");
        Objects.requireNonNull(at, "at");
      }
    }

    record Violation(PeerDeliveryObserver.Peer peer, FailureKind kind, String detail, Instant at)
        implements Event {
      public Violation {
        Objects.requireNonNull(peer, "peer");
        Objects.requireNonNull(kind, "kind");
        requireText(detail, "detail");
        Objects.requireNonNull(at, "at");
      }
    }

    record Closed(Instant at) implements Event {
      public Closed {
        Objects.requireNonNull(at, "at");
      }
    }
  }

  /** Package-private deterministic dial seam. */
  @FunctionalInterface
  interface Dialer {
    Optional<Link> connect(PeerDeliveryObserver.Peer peer, Settings settings);
  }

  /** Package-private link seam used by the deterministic tests and real provider implementation. */
  interface Link extends PeerSelectionRuntime.Connection {
    Optional<byte[]> fetchBlock(N2nResponderSession.Point point);
  }

  private interface EventSink {
    void emit(Event event);
  }

  private interface TransactionCapture {
    boolean hasTransaction(PeerDeliveryObserver.Peer peer, byte[] txId);

    void receiveTransaction(PeerDeliveryObserver.Peer peer, byte[] raw);
  }

  private final class TrackedLink implements Link {
    private final PeerDeliveryObserver.Peer peer;
    private final Link delegate;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final CountDownLatch terminated = new CountDownLatch(1);

    private TrackedLink(PeerDeliveryObserver.Peer peer, Link delegate) {
      this.peer = peer;
      this.delegate = delegate;
    }

    @Override
    public PeerDeliveryObserver.Peer peer() {
      return peer;
    }

    @Override
    public void activate() {
      if (!closed.get()) {
        delegate.activate();
      }
    }

    @Override
    public void deactivate() {
      if (!closed.get()) {
        delegate.deactivate();
      }
    }

    @Override
    public List<PeerDeliveryObserver.Peer> discover(int limit) {
      if (closed.get()) {
        return List.of();
      }
      List<PeerDeliveryObserver.Peer> discovered = delegate.discover(limit);
      if (discovered != null) {
        emit(new Event.PeerDiscovery(peer, discovered, Instant.now()));
      }
      return discovered;
    }

    @Override
    public boolean isAlive() {
      return !closed.get() && delegate.isAlive();
    }

    @Override
    public boolean supportsPeerSharing() {
      return !closed.get() && delegate.supportsPeerSharing();
    }

    @Override
    public Optional<byte[]> fetchBlock(N2nResponderSession.Point point) {
      return closed.get() ? Optional.empty() : delegate.fetchBlock(point);
    }

    @Override
    public void close() {
      if (!closed.compareAndSet(false, true)) {
        awaitTrackedClose();
        return;
      }
      try {
        delegate.close();
      } finally {
        synchronized (lifecycle) {
          links.remove(peer, this);
        }
        terminated.countDown();
      }
    }

    private void awaitTrackedClose() {
      try {
        if (!terminated.await(settings.shutdownTimeout().toMillis(), TimeUnit.MILLISECONDS)) {
          throw new IllegalStateException("tracked outbound N2N link close did not complete");
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("interrupted while awaiting tracked N2N link", interrupted);
      }
    }
  }

  /** CN37: ids the capture dialer admits; it speaks no Leios wire, so never 16-19. */
  static final java.util.Set<Integer> DIAL_PROTOCOLS = Mux.N2N_BASE_PROTOCOLS;

  private static final class RealLink implements Link {
    private static final int KEEPALIVE_COOKIE = 0x5E0;

    private final PeerDeliveryObserver.Peer peer;
    private final Settings settings;
    private final KeepAlivePolicy keepAlivePolicy;
    private final EventSink events;
    private final Optional<TransactionCapture> transactionCapture;
    private final Mux mux;
    private final int negotiatedPeerSharing;
    private final List<PeerAddress> advertised;
    private final Object lifecycle = new Object();
    private final Object fetchLock = new Object();
    private final AtomicBoolean alive = new AtomicBoolean(true);
    private final AtomicBoolean activated = new AtomicBoolean();
    private final AtomicBoolean joined = new AtomicBoolean();
    private final CountDownLatch terminated = new CountDownLatch(1);
    private final List<Thread> tasks = new ArrayList<>();

    private RealLink(
        PeerDeliveryObserver.Peer peer,
        Settings settings,
        KeepAlivePolicy keepAlivePolicy,
        EventSink events,
        Optional<TransactionCapture> transactionCapture,
        Mux mux,
        int negotiatedPeerSharing) {
      this.peer = peer;
      this.settings = settings;
      this.keepAlivePolicy = keepAlivePolicy;
      this.events = events;
      this.transactionCapture = transactionCapture;
      this.mux = mux;
      this.negotiatedPeerSharing = negotiatedPeerSharing;
      advertised =
          settings.advertisedPeers().stream().map(PeerDeliveryObserver::toInternal).toList();
    }

    private static Optional<Link> connect(
        PeerDeliveryObserver.Peer peer,
        Settings settings,
        KeepAlivePolicy keepAlivePolicy,
        EventSink events,
        Optional<TransactionCapture> transactionCapture) {
      Mux mux = null;
      try {
        var address = java.net.InetAddress.getByAddress(peer.address());
        mux =
            Mux.connectTcp(
                address.getHostAddress(),
                peer.port(),
                millis(settings.connectTimeout()),
                millis(settings.handshakeTimeout()),
                DIAL_PROTOCOLS);
        int requestedPeerSharing =
            settings.peerSharingWilling()
                ? Handshake.PEER_SHARING_ENABLED
                : Handshake.PEER_SHARING_DISABLED;
        HandshakeResult result =
            HandshakeClient.negotiate(
                mux.channel(MiniProtocolId.HANDSHAKE),
                settings.networkMagic(),
                false,
                requestedPeerSharing);
        if (!(result instanceof HandshakeResult.Accepted accepted)) {
          if (result instanceof HandshakeResult.Refused refused) {
            events.emit(new Event.HandshakeRefused(peer, refused.reason(), Instant.now()));
          }
          mux.close();
          return Optional.empty();
        }
        mux.readTimeoutMillis(millis(settings.readTimeout()));
        RealLink link =
            new RealLink(
                peer,
                settings,
                keepAlivePolicy,
                events,
                transactionCapture,
                mux,
                accepted.data().peerSharing());
        events.emit(
            new Event.Handshake(
                peer,
                accepted.version(),
                accepted.data().peerSharing() >= Handshake.PEER_SHARING_ENABLED,
                Instant.now()));
        return Optional.of(link);
      } catch (RuntimeException | java.net.UnknownHostException failure) {
        if (mux != null) {
          mux.close();
        }
        return Optional.empty();
      }
    }

    @Override
    public PeerDeliveryObserver.Peer peer() {
      return peer;
    }

    @Override
    public void activate() {
      synchronized (lifecycle) {
        if (!alive.get() || !activated.compareAndSet(false, true)) {
          return;
        }
        List<Thread> newTasks = new ArrayList<>();
        newTasks.add(
            task(
                "serve-chain-sync",
                new ChainSyncServer(mux.responderChannel(MiniProtocolId.CHAIN_SYNC), emptyChain())
                    ::run));
        newTasks.add(
            task(
                "serve-block-fetch",
                new BlockFetchServer(mux.responderChannel(MiniProtocolId.BLOCK_FETCH), emptyChain())
                    ::run));
        newTasks.add(
            task(
                "serve-keepalive",
                new KeepAliveServer(mux.responderChannel(MiniProtocolId.KEEP_ALIVE))::run));
        transactionCapture.ifPresent(
            capture ->
                newTasks.add(
                    task(
                        "capture-transactions",
                        // BEAN-ADR-20260817-16: a capture session must not inherit the producer's
                        // disconnect policy, nor the "?" placeholder label. observeOnly() keeps the
                        // bounded poll but disables every idle verdict — forensic capture flags, it
                        // does not terminate — and captureLabel names the peer, so two concurrent
                        // capture sessions can never publish the same metric label set.
                        new TxSubmission2Server(
                                mux.responderChannel(MiniProtocolId.TX_SUBMISSION2),
                                new CaptureTxConsumer(peer, capture),
                                captureLabel(peer),
                                ProtocolViolationLog.shared(),
                                TxIngestActivity.shared(),
                                TxSubmission2Server.IdlePolicy.observeOnly())
                            ::run)));
        if (settings.peerSharingWilling()) {
          newTasks.add(
              task(
                  "serve-peer-sharing",
                  new PeerSharingServer(
                          mux.responderChannel(MiniProtocolId.PEER_SHARING),
                          amount -> advertised) // HC15: the responder selects the reply
                      ::run));
        }
        newTasks.add(task("capture-chain", this::follow));
        newTasks.add(task("keepalive", this::keepAlive));
        tasks.addAll(newTasks);
        newTasks.forEach(Thread::start);
      }
    }

    @Override
    public void deactivate() {
      // A capture link has no independently cancellable heavy-protocol sub-session: closing the
      // bearer is the only operation that unblocks a peer parked in ChainSync. Treat demotion as a
      // clean close; the governor may redial if it promotes this peer again.
      close();
    }

    @Override
    public List<PeerDeliveryObserver.Peer> discover(int limit) {
      if (!alive.get() || negotiatedPeerSharing < Handshake.PEER_SHARING_ENABLED || limit <= 0) {
        return List.of();
      }
      try {
        return new PeerSharingClient(mux.channel(MiniProtocolId.PEER_SHARING))
            .requestPeers(Math.min(255, limit)).stream()
                // A port-0 address is undialable (Peer refuses it): skip that entry alone rather
                // than failing the whole reply.
                .filter(address -> address.port() >= 1)
                .map(PeerDeliveryObserver::fromInternal)
                .toList();
      } catch (PeerSharingProtocolViolation violation) {
        // N-PS: an oversize reply ends the connection, as upstream's exception does. Initiate the
        // close without waiting for the link's tasks, as a protocol task would.
        initiateClose("peer-sharing protocol violation: " + violation.getMessage());
        return List.of();
      }
    }

    @Override
    public boolean isAlive() {
      return alive.get() && !mux.isClosed();
    }

    @Override
    public boolean supportsPeerSharing() {
      return negotiatedPeerSharing >= Handshake.PEER_SHARING_ENABLED;
    }

    @Override
    public Optional<byte[]> fetchBlock(N2nResponderSession.Point point) {
      if (!alive.get() || point.isOrigin()) {
        return Optional.empty();
      }
      synchronized (fetchLock) {
        List<byte[]> blocks =
            new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH))
                .fetchRange(ApiPoints.toInternal(point), ApiPoints.toInternal(point));
        // The first block is the answer; the transport judges and flags it (HC56).
        return blocks.isEmpty() ? Optional.empty() : Optional.of(blocks.getFirst());
      }
    }

    @Override
    public void close() {
      initiateClose("closed");
      if (!joined.compareAndSet(false, true)) {
        awaitTermination();
        return;
      }
      try {
        List<Thread> snapshot;
        synchronized (lifecycle) {
          snapshot = List.copyOf(tasks);
        }
        for (Thread task : snapshot) {
          join(task, settings.shutdownTimeout());
        }
      } finally {
        terminated.countDown();
      }
    }

    private Thread task(String name, Runnable body) {
      return Thread.ofVirtual()
          .name("outbound-n2n-" + name)
          // WS78: per-connection — the finally below closes the connection on any exit; an Error
          // is also counted and logged.
          .uncaughtExceptionHandler(PeerThreadFailures.endsConnection("outbound-n2n-" + name, mux))
          .unstarted(
              () -> {
                try {
                  body.run();
                } catch (DeliveryFailure ignored) {
                  // deliver already published the owner-attributed DELIVERY violation.
                } catch (RuntimeException failure) {
                  if (!routineDisconnect(failure, alive.get())) {
                    events.emit(
                        new Event.Violation(
                            peer, FailureKind.PROTOCOL, detail(failure), Instant.now()));
                  }
                } finally {
                  initiateClose(name + " ended");
                }
              });
    }

    private void follow() {
      ChainSyncClient client = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      com.zw3rk.bean.network.protocols.Point start = peerTip(client).point();
      if (!(client.findIntersect(List.of(start)) instanceof ChainSyncMessage.IntersectFound)) {
        start = peerTip(client).point();
        if (!(client.findIntersect(List.of(start)) instanceof ChainSyncMessage.IntersectFound)) {
          throw new ProtocolException("peer refused tip intersection twice");
        }
      }
      final com.zw3rk.bean.network.protocols.Point intersect = start;
      boolean positioned = false;
      int unparseable = 0;
      while (alive.get()) {
        ChainSyncMessage update = client.requestNext();
        switch (update) {
          case ChainSyncMessage.RollForward forward -> {
            positioned = true;
            Optional<BlockHeader> decoded = BlockHeader.tryDecode(forward.header());
            if (decoded.isEmpty() || !decoded.get().isParsed()) {
              unparseable = nextUnparseableStreak(unparseable);
              events.emit(
                  new Event.Violation(
                      peer,
                      FailureKind.CORRUPTION,
                      "unparseable live ChainSync header",
                      Instant.now()));
              continue;
            }
            unparseable = 0;
            if (!ApiPoints.representable(forward.tip().point())) {
              // AD184: same guard as RollBackward — a short-hash tip is peer corruption.
              events.emit(
                  new Event.Violation(
                      peer,
                      FailureKind.CORRUPTION,
                      "ChainSync RollForward with a non-32-byte hash tip",
                      Instant.now()));
              continue;
            }
            BlockHeader header = decoded.get();
            events.emit(
                new Event.RollForward(
                    peer,
                    N2nResponderSession.Point.at(header.slot(), header.headerHash()),
                    ApiPoints.fromInternal(forward.tip()),
                    forward.header(),
                    Instant.now()));
          }
          case ChainSyncMessage.RollBackward rollback -> {
            if (!ApiPoints.representable(rollback.point())
                || !ApiPoints.representable(rollback.tip().point())) {
              // AD184: a legal 1..31-byte wire hash is not a facade point; surface it as peer
              // corruption instead of letting the record constructor's IAE escape.
              events.emit(
                  new Event.Violation(
                      peer,
                      FailureKind.CORRUPTION,
                      "ChainSync RollBackward with a non-32-byte hash point",
                      Instant.now()));
              continue;
            }
            // AD100: only a rollback TO the intersect point is the protocol's initial echo. A
            // rollback to any other point (the peer reorged away from our intersect, or sent a
            // RollBackward first) is a genuine rollback and must reach the consumer.
            if (positioned || !rollback.point().equals(intersect)) {
              positioned = true;
              events.emit(
                  new Event.Rollback(
                      peer,
                      ApiPoints.fromInternal(rollback.point()),
                      ApiPoints.fromInternal(rollback.tip()),
                      Instant.now()));
            } else {
              positioned = true;
            }
          }
          default -> throw new ProtocolException("unexpected ChainSync update " + update);
        }
      }
    }

    private void keepAlive() {
      KeepAliveClient client =
          new KeepAliveClient(
              mux.channel(MiniProtocolId.KEEP_ALIVE), keepAlivePolicy.responseDeadline());
      int cookie = KEEPALIVE_COOKIE;
      while (alive.get()) {
        cookie = KeepAlive.nextCookie(cookie); // HC14: a fresh cookie per probe
        client.probe(cookie);
        try {
          Thread.sleep(keepAlivePolicy.interval());
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    }

    private void initiateClose(String reason) {
      if (alive.compareAndSet(true, false)) {
        mux.close();
        events.emit(new Event.Disconnected(peer, reason, Instant.now()));
      }
      interruptTasks();
    }

    private void interruptTasks() {
      List<Thread> snapshot;
      synchronized (lifecycle) {
        snapshot = List.copyOf(tasks);
      }
      Thread current = Thread.currentThread();
      for (Thread task : snapshot) {
        if (task != current) {
          task.interrupt();
        }
      }
    }

    private void awaitTermination() {
      try {
        if (!terminated.await(settings.shutdownTimeout().toMillis(), TimeUnit.MILLISECONDS)) {
          throw new IllegalStateException("outbound N2N link close did not complete");
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(
            "interrupted while awaiting outbound N2N link", interrupted);
      }
    }
  }

  private static final class CaptureTxConsumer implements TxConsumer {
    private final PeerDeliveryObserver.Peer peer;
    private final TransactionCapture capture;

    private CaptureTxConsumer(PeerDeliveryObserver.Peer peer, TransactionCapture capture) {
      this.peer = peer;
      this.capture = capture;
    }

    @Override
    public boolean hasTx(byte[] txId) {
      return capture.hasTransaction(peer, txId);
    }

    @Override
    public void receive(byte[] tx) {
      capture.receiveTransaction(peer, tx);
    }

    @Override
    public boolean enforceReturnedTxBinding() {
      return false;
    }
  }

  private static ChainReader emptyChain() {
    return new ChainReader() {
      @Override
      public com.zw3rk.bean.network.protocols.Tip tip() {
        return new com.zw3rk.bean.network.protocols.Tip(
            com.zw3rk.bean.network.protocols.Point.ORIGIN, 0);
      }

      @Override
      public Optional<com.zw3rk.bean.network.protocols.Point> findIntersect(
          List<com.zw3rk.bean.network.protocols.Point> points) {
        return points.stream()
            .filter(com.zw3rk.bean.network.protocols.Point::isOrigin)
            .findFirst();
      }

      @Override
      public Optional<ServedHeader> nextHeader(com.zw3rk.bean.network.protocols.Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(com.zw3rk.bean.network.protocols.Point point) {
        return Optional.empty();
      }
    };
  }

  private static com.zw3rk.bean.network.protocols.Tip peerTip(ChainSyncClient client) {
    ChainSyncMessage result =
        client.findIntersect(List.of(com.zw3rk.bean.network.protocols.Point.ORIGIN));
    return switch (result) {
      case ChainSyncMessage.IntersectFound found -> found.tip();
      case ChainSyncMessage.IntersectNotFound notFound -> notFound.tip();
      default -> throw new ProtocolException("expected intersection reply, got " + result);
    };
  }

  private static void join(Thread task, Duration timeout) {
    if (task == Thread.currentThread()) {
      return;
    }
    try {
      task.join(timeout.toMillis());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while closing outbound N2N link", interrupted);
    }
    if (task.isAlive()) {
      throw new IllegalStateException("outbound N2N task survived close");
    }
  }

  private static int millis(Duration duration) {
    return Math.toIntExact(duration.toMillis());
  }

  private static void requirePositive(Duration duration, String field) {
    Objects.requireNonNull(duration, field);
    if (duration.isNegative()
        || duration.isZero()
        || duration.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) > 0) {
      throw new IllegalArgumentException(field + " must be positive and fit milliseconds");
    }
  }

  private static void requireNonNegative(Duration duration, String field) {
    Objects.requireNonNull(duration, field);
    if (duration.isNegative()) {
      throw new IllegalArgumentException(field + " must not be negative");
    }
  }

  private static void requireText(String value, String field) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(field + " must not be blank");
    }
  }

  /**
   * A capture session's tx-ingest label, e.g. {@code capture/1.2.3.4:3001} — BEAN-ADR-20260817-16.
   *
   * <p>The two-argument {@code TxSubmission2Server} constructor labels the session {@code "?"}, and
   * that label is published as {@code bean_txsub2_ingest_idle_seconds{peer="?"}}. Two concurrent
   * capture sessions therefore emitted the same label set in one scrape, which Prometheus rejects
   * outright — costing <em>every</em> bean metric from that process, not just this family. Naming
   * the peer removes the collision at the source; the {@code capture/} prefix also keeps a capture
   * session distinguishable from the {@code in }/{@code out } ingest sessions a producer publishes.
   */
  private static String captureLabel(PeerDeliveryObserver.Peer peer) {
    try {
      return "capture/"
          + java.net.InetAddress.getByAddress(peer.address()).getHostAddress()
          + ":"
          + peer.port();
    } catch (java.net.UnknownHostException impossible) {
      throw new IllegalStateException(
          "Peer already rejects any address but 4 or 16 bytes", impossible);
    }
  }

  private static String detail(RuntimeException failure) {
    return failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
  }

  private static final class DeliveryFailure extends RuntimeException {
    private DeliveryFailure(RuntimeException cause) {
      super(cause.getMessage(), cause);
    }
  }

  private static PeerDeliveryObserver.Peer peerOf(Event event) {
    return switch (event) {
      case Event.Handshake handshake -> handshake.peer();
      case Event.HandshakeRefused refused -> refused.peer();
      case Event.PeerDiscovery discovery -> discovery.peer();
      case Event.RollForward forward -> forward.peer();
      case Event.Rollback rollback -> rollback.peer();
      case Event.Disconnected disconnected -> disconnected.peer();
      case Event.Violation violation -> violation.peer();
      case Event.Closed ignored -> zeroPeer();
    };
  }

  private static RuntimeException closeAll(List<? extends Link> toClose) {
    RuntimeException first = null;
    for (Link link : toClose) {
      try {
        link.close();
      } catch (RuntimeException failure) {
        if (first == null) {
          first = failure;
        } else {
          first.addSuppressed(failure);
        }
      }
    }
    return first;
  }

  private static void safeClose(Link link) {
    try {
      link.close();
    } catch (RuntimeException ignored) {
      // Rejecting one owner-provided link must not leak the rest of the transport.
    }
  }

  private static PeerDeliveryObserver.Peer zeroPeer() {
    return new PeerDeliveryObserver.Peer(new byte[] {0, 0, 0, 0}, 1);
  }
}
