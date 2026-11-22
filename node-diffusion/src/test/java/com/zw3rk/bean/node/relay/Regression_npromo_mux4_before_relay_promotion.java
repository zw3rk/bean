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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxBearer;
import com.zw3rk.bean.network.mux.SduHeader;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosServable;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * N-PROMO (2026-09-21 adversarial review, High): the producer started mini-protocol 4 ({@code
 * TxSubmission2} {@code MsgInit}) and its KeepAlive prober (mux 8) the instant {@link
 * RelayAuth#respond} returned. The relay's listener admits only {@code {HANDSHAKE,
 * RELAY_UPSTREAM_AUTH}} until it has verified the response AND cleared its RELAY-7 preemption
 * block, and {@code RelayAuth} has no acknowledgement, so those SDUs reached the relay's ingress
 * against the un-promoted allowlist and killed the whole bearer: {@code SDU for mini-protocol 4 not
 * valid on this bearer}. On magic-164 (2026-09-15) 1676 of 1686 votes rode the three sessions that
 * won that race.
 *
 * <p>The "relay" here mirrors the production listener (bean-ops {@code RelayUpstreamListener}):
 * the same pre-auth allowlist, handshake responder, {@link RelayAuth#challengeAndVerify}, and only
 * then {@code allowedProtocols(PROTOCOLS)} followed by its own KeepAlive probe. The interleaving is
 * forced, not slept into existence: the relay does NOT promote until either the producer has put an
 * SDU outside the pre-auth set on the wire (the defect) or the producer's serve thread is parked
 * waiting for promotion evidence ({@link LockSupport#getBlocker}).
 */
final class Regression_npromo_mux4_before_relay_promotion {

  private static final long MAGIC = 164L;
  private static final long EXPIRES = 4_102_444_800L; // 2100-01-01
  private static final String PROMOTION_TIMEOUT_PROPERTY =
      "cardano.bean.relay.promotionTimeoutMillis";

  /** Exactly the production relay's {@code UPSTREAM_PRE_AUTH_PROTOCOLS}. */
  private static final Set<Integer> RELAY_PRE_AUTH =
      Set.of(MiniProtocolId.HANDSHAKE.number(), MiniProtocolId.RELAY_UPSTREAM_AUTH.number());

  private static byte[] seed(int b) {
    byte[] s = new byte[Ed25519.SECRET_KEY_SIZE];
    Arrays.fill(s, (byte) b);
    return s;
  }

  private final byte[] coldSecret = seed(0x11);
  private final byte[] coldVKey = Ed25519.derivePublicKey(coldSecret);
  private final byte[] authSecret = seed(0x22);
  private final RelayAuthCert cert =
      RelayAuthCert.issue(coldSecret, Ed25519.derivePublicKey(authSecret), 0, MAGIC, EXPIRES);

  private ServerSocket relayListener;
  private final AtomicBoolean running = new AtomicBoolean(true);
  private Thread producer;

  @AfterEach
  void tearDown() throws Exception {
    running.set(false);
    System.clearProperty(PROMOTION_TIMEOUT_PROPERTY);
    System.clearProperty(RelayUpstreamClient.SERVE_LEIOS_VOTES_PROPERTY);
    if (relayListener != null) {
      relayListener.close();
    }
    if (producer != null) {
      producer.interrupt();
      producer.join(5_000);
    }
  }

  /**
   * A bearer tap on the relay's side: records the protocol id of every SDU header the relay reads,
   * i.e. every SDU the producer put on the wire, in order.
   */
  private static final class IngressTap implements MuxBearer {
    private final MuxBearer inner;
    private final List<Integer> ids = Collections.synchronizedList(new ArrayList<>());
    private int payloadRemaining = 0;

    IngressTap(MuxBearer inner) {
      this.inner = inner;
    }

    @Override
    public void readFully(byte[] dst, int off, int len) {
      inner.readFully(dst, off, len);
      if (payloadRemaining == 0 && len == SduHeader.SIZE) {
        SduHeader header = SduHeader.decode(dst, off);
        ids.add(header.protocolId());
        payloadRemaining = header.length();
      } else {
        payloadRemaining -= len;
      }
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {
      inner.writeFully(src, off, len);
    }

    @Override
    public void close() {
      inner.close();
    }

    List<Integer> outsidePreAuth() {
      synchronized (ids) {
        return ids.stream().filter(id -> !RELAY_PRE_AUTH.contains(id)).toList();
      }
    }
  }

  private record RelaySession(Mux mux, IngressTap tap) {}

  /** Accept one dial-in exactly as the production listener does, up to (not incl.) promotion. */
  private RelaySession acceptAndAuthenticateUnpromoted() throws Exception {
    Socket socket = relayListener.accept();
    socket.setTcpNoDelay(true);
    IngressTap tap =
        new IngressTap(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
    Mux mux = new Mux(tap, Mux.DEFAULT_WRITE_TIMEOUT_MILLIS, RELAY_PRE_AUTH);
    mux.start();
    HandshakeResult handshake =
        HandshakeServer.respond(mux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC);
    assertInstanceOf(HandshakeResult.Accepted.class, handshake);
    assertTrue(
        RelayAuth.challengeAndVerify(
            mux.channel(MiniProtocolId.RELAY_UPSTREAM_AUTH), coldVKey, MAGIC),
        "the producer must authenticate");
    return new RelaySession(mux, tap);
  }

  /** The production relay's promotion, then the traffic it always starts right after it. */
  private static void promote(Mux relay) {
    relay.allowedProtocols(RelayUpstreamProtocols.PROTOCOLS);
    // The relay answers the producer's own KeepAlive prober (#92) ...
    N2nResponders.startKeepAlive(relay);
    // ... and probes the producer (#90). This is the first post-promotion SDU on the wire.
    new KeepAliveClient(relay.channel(MiniProtocolId.KEEP_ALIVE), Duration.ofSeconds(10))
        .probe(0x1234);
  }

  /** True once {@code t} is parked on a {@code CompletableFuture} (awaiting promotion). */
  private static boolean parkedAwaitingPromotion(Thread t) {
    Object blocker = LockSupport.getBlocker(t);
    return blocker != null
        && blocker.getClass().getName().startsWith("java.util.concurrent.CompletableFuture");
  }

  private static final class EmptyChainReader implements ChainReader {
    @Override
    public Tip tip() {
      return new Tip(Point.ORIGIN, 0);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return points.contains(Point.ORIGIN) ? Optional.of(Point.ORIGIN) : Optional.empty();
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return Optional.empty();
    }
  }

  private static N2nDuplex.TxSide emptyTxSide() {
    TxProvider provider = (fromIndex, max) -> List.of();
    TxConsumer consumer =
        new TxConsumer() {
          @Override
          public boolean hasTx(byte[] txId) {
            return false;
          }

          @Override
          public void receive(byte[] tx) {}
        };
    return new N2nDuplex.TxSide(provider, consumer);
  }

  private void startProducer(LeiosServable votes) {
    RelayUpstreamClient.ServeSpec spec =
        new RelayUpstreamClient.ServeSpec(
            "localhost",
            relayListener.getLocalPort(),
            MAGIC,
            authSecret,
            cert,
            new EmptyChainReader(),
            emptyTxSide(),
            running::get,
            50,
            com.zw3rk.bean.node.DiffusionObserver.NOOP,
            null,
            null,
            votes == null ? null : () -> votes);
    // A platform thread so LockSupport.getBlocker reads the serve loop's own park reason.
    producer = new Thread(() -> RelayUpstreamClient.serve(spec), "npromo-producer");
    producer.start();
  }

  @Test
  @Timeout(60)
  void producerStartsNoInitiatorUntilTheRelayPromotesThenTxSubmissionAndVotesFlow()
      throws Exception {
    System.setProperty(RelayUpstreamClient.SERVE_LEIOS_VOTES_PROPERTY, "true");
    relayListener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    LeiosRelayStore store = new LeiosRelayStore();
    startProducer(store.votesOnlyLayer());

    RelaySession relay = acceptAndAuthenticateUnpromoted();
    // The relay is still verifying / preempting: hold promotion until the producer has either
    // spoken outside the pre-auth set (the defect) or parked waiting for promotion (the fix).
    while (relay.tap().outsidePreAuth().isEmpty() && !parkedAwaitingPromotion(producer)) {
      Thread.onSpinWait();
    }
    assertEquals(
        List.of(),
        relay.tap().outsidePreAuth(),
        "before the relay promoted, the producer sent SDUs on mini-protocol(s) outside the relay's"
            + " pre-auth allowlist — the relay kills the bearer with 'SDU for mini-protocol N not"
            + " valid on this bearer'");
    assertFalse(relay.mux().isClosed(), "the backhaul must survive the auth window");

    // Now the normal promoted bearer: the relay widens and speaks; protocol 4 must start.
    promote(relay.mux());
    TxSubmission2Message init =
        relay
            .mux()
            .responderChannel(MiniProtocolId.TX_SUBMISSION2)
            .receive(TxSubmission2::decode);
    assertInstanceOf(
        TxSubmission2Message.Init.class, init, "a promoted bearer must start protocol 4");

    // And votes still flow over the same bearer.
    AtomicBoolean stop = new AtomicBoolean(false);
    Thread publisher = publishUntilStopped(store, stop);
    try {
      relay
          .mux()
          .channel(DemoLeiosNotify.MINI_PROTOCOL_ID)
          .send(new DemoLeiosNotify.RequestNext().encode());
      DemoLeiosNotify reply =
          DemoLeiosNotify.decode(
              relay
                  .mux()
                  .channel(DemoLeiosNotify.MINI_PROTOCOL_ID)
                  .receiveItem(Duration.ofSeconds(15).toNanos()));
      assertInstanceOf(DemoLeiosNotify.Votes.class, reply, "votes must flow on a promoted bearer");
    } finally {
      stop.set(true);
      publisher.join(2_000);
    }
    assertFalse(relay.mux().isClosed(), "the promoted backhaul must stay up");
    relay.mux().close();
  }

  @Test
  @Timeout(60)
  void aRelayThatNeverPromotesIsRedialedWithoutEverSendingOutsidePreAuth() throws Exception {
    System.setProperty(PROMOTION_TIMEOUT_PROPERTY, "300");
    relayListener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    startProducer(null);

    // First dial: authenticate and then stay silent for ever — no promotion evidence arrives.
    RelaySession first = acceptAndAuthenticateUnpromoted();
    // The producer must give up on this bearer and dial again; the second accept proves it.
    RelaySession second = acceptAndAuthenticateUnpromoted();
    assertEquals(
        List.of(),
        first.tap().outsidePreAuth(),
        "an un-promoted bearer must never carry an SDU outside the relay's pre-auth allowlist");
    first.mux().close();
    second.mux().close();
  }

  /**
   * Publishes fresh votes until stopped: {@link LeiosRelayStore} does not seed a late subscriber,
   * so a steady stream guarantees the producer's subscription (created on its own thread) sees one.
   * This is a data-source cadence, not an interleaving control.
   */
  private static Thread publishUntilStopped(LeiosRelayStore store, AtomicBoolean stop) {
    return Thread.ofVirtual()
        .start(
            () -> {
              int i = 0;
              while (!stop.get()) {
                store.putVotes(
                    List.of(
                        new DemoLeiosNotify.Vote(
                            seed(0x40 + i), (0x40 + i) & 0xFFFF, flaggedSig())));
                i++;
                try {
                  Thread.sleep(30);
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  return;
                }
              }
            });
  }

  /** A 48-byte vote signature carrying the compressed-G1 flag, which the vote decoder requires. */
  private static byte[] flaggedSig() {
    byte[] sig = new byte[48];
    sig[0] = (byte) 0x80;
    return sig;
  }
}
