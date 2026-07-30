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

import com.zw3rk.bean.network.protocols.api.InboundN2nListener;
import com.zw3rk.bean.network.protocols.api.N2nResponderSession;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * One network's <b>inbound</b> capture: a listener that accepts peers <em>dialing us</em> and
 * captures the mempool they push. This is the half outbound following cannot do — N2N TxSubmission2
 * is directional, so the connection <b>initiator (dialer) pushes</b> its mempool and the
 * <b>acceptor receives</b>; an outbound-only sentry sees blocks but no transactions. Here the
 * sentry is the acceptor (lode/plan/bean-sentry-componentize.md).
 *
 * <p>It owns only an {@link N2nResponderSession} provider facade. The read-only chain capability
 * advertises the sentry's best-seen-across-all-peers tip from the shared {@link CaptureState} but
 * serves no headers or blocks. A dialing peer's tx-submission <em>provider</em> drives copied
 * transaction bodies through a synchronous owner-neutral delivery capability into the sentry-owned
 * {@link CapturingTxConsumer}. This preserves connection-level backpressure: transaction bodies
 * never compete with or disappear behind the bounded generic observation queue.
 *
 * <p>One consumer serves this network's inbound connections: the {@link CaptureState}'s {@link
 * SeenCache} is shared with the network's provider-backed outbound capture (network-wide body-fetch
 * dedup, and the same outbound headers feed the best-seen tip this listener advertises), and —
 * unlike the per-connection outbound {@link PeerContext} — a single network-level inbound context
 * suffices, since through a proxy/NAT we do not see the dialing peer's real address anyway.
 */
public final class SentryInbound implements AutoCloseable {

  /**
   * The default inbound connection cap (SENTRY-3): far below the node-sized 256. The sentry runs on
   * a memory-shed microVM (a 256 MB tier ≈ 207 MiB real, {@code -Xmx64m}); 256 inbound peers each
   * with mux/CBOR buffers is an OOM-precursor on the uncovered inbound half. The outbound half is
   * already shed by the MemoryGovernor; this bounds the inbound half statically.
   */
  public static final int DEFAULT_MAX_INBOUND_CONNECTIONS = 64;

  private static final int EVENT_CAPACITY = 4_096;
  private static final Duration EVENT_POLL = Duration.ofSeconds(1);
  private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(30);

  private final Network network;
  private final N2nResponderSession session;
  private final CapturingTxConsumer consumer;
  private final Object lifecycle = new Object();
  private Thread eventTask;
  private boolean started;
  private volatile boolean closed;

  /**
   * As the full constructor, with the inbound connection cap defaulted to {@link
   * #DEFAULT_MAX_INBOUND_CONNECTIONS} (tier-appropriate — never the node-sized 256).
   */
  public SentryInbound(
      Network network,
      int port,
      SentryEventSink sink,
      byte[] hmacSecret,
      String hmacKeyId,
      CaptureConfig captureConfig,
      CaptureState state,
      KnownSet knownSet,
      BodyCaptureCoordinator bodyCoordinator)
      throws IOException {
    this(
        network,
        port,
        sink,
        hmacSecret,
        hmacKeyId,
        captureConfig,
        state,
        knownSet,
        bodyCoordinator,
        DEFAULT_MAX_INBOUND_CONNECTIONS);
  }

  /**
   * @param network the network this listener speaks (fixes the handshake magic)
   * @param port the TCP port to listen on (0 ⇒ an ephemeral port, useful for tests)
   * @param sink where captured events/objects go
   * @param hmacSecret daily secret for the (network-level) inbound peer-id HMAC
   * @param hmacKeyId identifier of the current HMAC key
   * @param captureConfig the capture policy + txid-compute flag
   * @param state the network's shared {@link CaptureState} — its {@code seenTx} cache is shared
   *     with the network's outbound capture, and its best-seen-tip holder (fed by that same
   *     outbound capture) is what {@link BestSeenTipReader} advertises over this listener's
   *     ChainSync
   * @param knownSet the fleet bloom for global-dedup, or {@code null}
   * @param bodyCoordinator the body coordinator for global-dedup, or {@code null}
   * @param maxConnections the global inbound connection cap (SENTRY-3 — tier-appropriate, {@code <}
   *     the node-sized 256, so the un-shed inbound path cannot OOM the microVM)
   */
  public SentryInbound(
      Network network,
      int port,
      SentryEventSink sink,
      byte[] hmacSecret,
      String hmacKeyId,
      CaptureConfig captureConfig,
      CaptureState state,
      KnownSet knownSet,
      BodyCaptureCoordinator bodyCoordinator,
      int maxConnections)
      throws IOException {
    this.network = network;
    PeerContext ctx =
        PeerContext.forPeer(network.tag(), "inbound", port, network.magic(), hmacSecret, hmacKeyId);
    this.consumer =
        new CapturingTxConsumer(
            sink,
            ctx,
            captureConfig.capturePolicy(),
            state.seenTx(),
            captureConfig.computeTxId(),
            network.tag(),
            knownSet,
            bodyCoordinator);
    this.session =
        InboundN2nListener.open(
            new InboundN2nListener.Settings(
                port,
                network.magic(),
                maxConnections,
                false,
                false,
                true,
                false,
                EVENT_CAPACITY,
                false,
                List.of(),
                true,
                Optional.of(
                    new InboundN2nListener.TransactionDelivery() {
                      @Override
                      public boolean hasTransaction(byte[] transactionId) {
                        return consumer.hasTx(transactionId);
                      }

                      @Override
                      public void deliver(byte[] rawCbor) {
                        consumer.receive(rawCbor);
                      }
                    })),
            emptyChain(state));
  }

  /** Whether this listener requested the protocol-legal empty pre-freeze Leios hold (task #26). */
  public boolean leiosRelayConfigured() {
    return true;
  }

  /** Begin accepting inbound peers (on a virtual thread). Returns immediately. */
  public void start() {
    synchronized (lifecycle) {
      if (closed) {
        throw new IllegalStateException("sentry inbound is closed");
      }
      if (started) {
        return;
      }
      Thread task = Thread.ofVirtual().name("sentry-inbound-events").unstarted(this::drainEvents);
      eventTask = task;
      task.start();
      try {
        session.start();
        started = true;
      } catch (RuntimeException failure) {
        closed = true;
        try {
          session.close();
        } catch (RuntimeException closeFailure) {
          failure.addSuppressed(closeFailure);
        }
        try {
          join(task);
        } catch (RuntimeException closeFailure) {
          failure.addSuppressed(closeFailure);
        }
        throw failure;
      }
    }
  }

  /** The bound port (resolves the ephemeral port when constructed with {@code port = 0}). */
  public int port() {
    return session.port();
  }

  /** The network this listener captures. */
  public Network network() {
    return network;
  }

  /** Inbound peers currently dialing us on this network (for the heartbeat). */
  public int inboundPeers() {
    return session.snapshot().activeConnections();
  }

  @Override
  public void close() {
    synchronized (lifecycle) {
      if (closed) {
        return;
      }
      closed = true;
      RuntimeException failure = null;
      try {
        session.close();
      } catch (RuntimeException closeFailure) {
        failure = closeFailure;
      }
      try {
        join(eventTask);
      } catch (RuntimeException closeFailure) {
        if (failure == null) {
          failure = closeFailure;
        } else {
          failure.addSuppressed(closeFailure);
        }
      }
      if (failure != null) {
        throw failure;
      }
    }
  }

  private void drainEvents() {
    try {
      while (true) {
        Optional<N2nResponderSession.Event> next = session.poll(EVENT_POLL);
        if (next.isEmpty()) {
          continue;
        }
        switch (next.get()) {
          case N2nResponderSession.Event.Transaction transaction ->
              consumer.receive(transaction.rawCbor());
          case N2nResponderSession.Event.Closed ignored -> {
            return;
          }
          default -> {
            // Connection and violation observations remain available at the provider boundary, but
            // SentryInbound's existing public contract consumes only transaction bodies.
          }
        }
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } finally {
      if (!closed) {
        session.close();
      }
    }
  }

  private static InboundN2nListener.ChainView emptyChain(CaptureState state) {
    return new InboundN2nListener.ChainView() {
      @Override
      public N2nResponderSession.Tip tip() {
        com.zw3rk.bean.network.protocols.Tip tip = state.bestSeenTip();
        return new N2nResponderSession.Tip(point(tip.point()), tip.blockNo());
      }

      @Override
      public Optional<N2nResponderSession.Point> findIntersect(
          List<N2nResponderSession.Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<N2nResponderSession.Header> nextHeader(N2nResponderSession.Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(N2nResponderSession.Point point) {
        return Optional.empty();
      }
    };
  }

  private static N2nResponderSession.Point point(
      com.zw3rk.bean.network.protocols.Point internal) {
    return internal.isOrigin()
        ? N2nResponderSession.Point.origin()
        : N2nResponderSession.Point.at(internal.slotNo(), internal.hash());
  }

  private static void join(Thread task) {
    if (task == null || task == Thread.currentThread()) {
      return;
    }
    try {
      task.join(SHUTDOWN_TIMEOUT.toMillis());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(
          "interrupted while awaiting sentry inbound event task", interrupted);
    }
    if (task.isAlive()) {
      throw new IllegalStateException("sentry inbound event task survived close");
    }
  }
}
