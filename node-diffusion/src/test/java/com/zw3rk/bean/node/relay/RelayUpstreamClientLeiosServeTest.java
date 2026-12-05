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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyConsumer;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosServable;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * PLAN-RELAY-leios-carriage.md §7, A6 series: {@link RelayUpstreamClient#serve} optionally serves
 * DemoLeiosNotify (mux 18, votes only) on the SAME authenticated backhaul it already dials, gated
 * by {@link RelayUpstreamClient#SERVE_LEIOS_VOTES_PROPERTY} AND a non-null layer.
 *
 * <p>The "relay" side of each test is hand-rolled directly against {@code Mux}/{@code
 * HandshakeServer}/{@code RelayAuth} (this module's own APIs) rather than the real fly relay
 * (bean-ops), which this repository does not depend on.
 */
final class RelayUpstreamClientLeiosServeTest {

  private static final long MAGIC = 164L;
  private static final long EXPIRES = 4_102_444_800L; // 2100-01-01

  private static byte[] seed(int b) {
    byte[] s = new byte[Ed25519.SECRET_KEY_SIZE];
    Arrays.fill(s, (byte) b);
    return s;
  }

  private final byte[] coldSecret = seed(0x11);
  private final byte[] coldVKey = Ed25519.derivePublicKey(coldSecret);
  private final byte[] authSecret = seed(0x22);
  private final com.zw3rk.bean.node.relay.RelayAuthCert cert =
      com.zw3rk.bean.node.relay.RelayAuthCert.issue(
          coldSecret, Ed25519.derivePublicKey(authSecret), 0, MAGIC, EXPIRES);

  private ServerSocket relayListener;
  private final AtomicBoolean running = new AtomicBoolean(true);

  @AfterEach
  void tearDown() throws Exception {
    running.set(false);
    if (relayListener != null) {
      relayListener.close();
    }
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

  /** Accept one dial-in, complete the handshake + RelayAuth challenge, and widen the allow-list. */
  private Mux acceptAndAuthenticate() throws Exception {
    Socket socket = relayListener.accept();
    socket.setTcpNoDelay(true);
    // RelayUpstreamProtocols.PROTOCOLS from the start: the bean-custom RELAY_UPSTREAM_AUTH id
    // (0x5241) is outside the permissive default's "assigned ids" range (Mux.java), so a bare
    // no-arg Mux would reject it as a framing violation before auth ever runs. Production stages
    // this (pre-auth admits only HANDSHAKE + RELAY_UPSTREAM_AUTH, widened post-auth); this test
    // only exercises RelayUpstreamClient's OWN behaviour, so the simpler single-stage set suffices.
    Mux mux =
        new Mux(
            new com.zw3rk.bean.network.mux.StreamBearer(
                socket.getInputStream(), socket.getOutputStream()),
            Mux.DEFAULT_WRITE_TIMEOUT_MILLIS,
            RelayUpstreamProtocols.PROTOCOLS);
    mux.start();
    HandshakeResult handshake =
        HandshakeServer.respond(mux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC);
    assertTrue(handshake instanceof HandshakeResult.Accepted, "handshake must be accepted");
    boolean authOk =
        com.zw3rk.bean.node.relay.RelayAuth.challengeAndVerify(
            mux.channel(MiniProtocolId.RELAY_UPSTREAM_AUTH), coldVKey, MAGIC);
    assertTrue(authOk, "the producer must authenticate against the configured pool cold key");
    return mux;
  }

  private Thread startProducer(RelayUpstreamClient.ServeSpec spec) {
    return Thread.ofVirtual().start(() -> RelayUpstreamClient.serve(spec));
  }

  private RelayUpstreamClient.ServeSpec spec(
      int port, java.util.function.Supplier<LeiosServable> leiosVotes) {
    return new RelayUpstreamClient.ServeSpec(
        "localhost",
        port,
        MAGIC,
        authSecret,
        cert,
        new EmptyChainReader(),
        emptyTxSide(),
        running::get,
        200, // reconnectBackoffMillis — short, so A6.3's re-dial happens fast
        com.zw3rk.bean.node.DiffusionObserver.NOOP,
        null,
        null,
        leiosVotes);
  }

  @Test
  @Timeout(30)
  void offByDefaultNoLeiosResponderIsRegisteredAndTheBytesAreUnchanged() throws Exception {
    // No system property set: the property defaults off. A non-null supplier is deliberately
    // wired anyway, to prove the PROPERTY (not merely a null supplier) is what gates this.
    assertTrue(
        !Boolean.getBoolean(RelayUpstreamClient.SERVE_LEIOS_VOTES_PROPERTY),
        "test precondition: the property must be off");
    relayListener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    startProducer(spec(relayListener.getLocalPort(), LeiosRelayStore::new));

    try (Mux relay = acceptAndAuthenticate()) {
      relay.channel(DemoLeiosNotify.MINI_PROTOCOL_ID).send(new DemoLeiosNotify.RequestNext().encode());
      MuxException timedOut =
          assertThrows(
              MuxException.class,
              () -> relay.channel(DemoLeiosNotify.MINI_PROTOCOL_ID).receiveItem(
                  Duration.ofMillis(500).toNanos()),
              "off by default: no responder ever answers RequestNext");
      assertTrue(timedOut.getMessage().contains("timed out"), timedOut.getMessage());
    }
  }

  /**
   * Keeps publishing fresh, distinct votes into {@code store} every 30 ms until {@code stop} is
   * set. Closes the race between the producer subscribing (on its OWN thread, after this test's
   * {@code acceptAndAuthenticate()} returns) and this test publishing — {@link LeiosRelayStore}
   * does not seed votes to a subscriber (by design), so a single publish before the subscription
   * exists would be silently missed; a steady stream guarantees the subscriber — whenever its
   * subscription is actually created — observes at least one.
   */
  private static Thread publishUntilStopped(LeiosRelayStore store, AtomicBoolean stop, int seedBase) {
    return Thread.ofVirtual()
        .start(
            () -> {
              int i = 0;
              while (!stop.get()) {
                store.putVotes(
                    List.of(
                        new DemoLeiosNotify.Vote(
                            seed(seedBase + i), (seedBase + i) & 0xFFFF, flaggedSig())));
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

  @Test
  @Timeout(30)
  void onTheDialedBackhaulUpstreamPullYieldsOurVotes() throws Exception {
    System.setProperty(RelayUpstreamClient.SERVE_LEIOS_VOTES_PROPERTY, "true");
    try {
      relayListener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
      LeiosRelayStore store = new LeiosRelayStore();
      LeiosServable layer = store.votesOnlyLayer();
      startProducer(spec(relayListener.getLocalPort(), () -> layer));

      try (Mux relay = acceptAndAuthenticate()) {
        AtomicBoolean stop = new AtomicBoolean(false);
        Thread publisher = publishUntilStopped(store, stop, 40);
        try {
          relay
              .channel(DemoLeiosNotify.MINI_PROTOCOL_ID)
              .send(new DemoLeiosNotify.RequestNext().encode());
          DemoLeiosNotify reply =
              DemoLeiosNotify.decode(
                  relay
                      .channel(DemoLeiosNotify.MINI_PROTOCOL_ID)
                      .receiveItem(Duration.ofSeconds(15).toNanos()));
          assertTrue(
              reply instanceof DemoLeiosNotify.Votes, "expected a Votes reply, got " + reply);
        } finally {
          stop.set(true);
          publisher.join(2_000);
        }
      }
    } finally {
      System.clearProperty(RelayUpstreamClient.SERVE_LEIOS_VOTES_PROPERTY);
    }
  }

  @Test
  @Timeout(30)
  void aBackhaulDropReleasesTheServeThreadAndTheNextDialServesAgain() throws Exception {
    System.setProperty(RelayUpstreamClient.SERVE_LEIOS_VOTES_PROPERTY, "true");
    try {
      relayListener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
      LeiosRelayStore store = new LeiosRelayStore();
      LeiosServable layer = store.votesOnlyLayer();
      startProducer(spec(relayListener.getLocalPort(), () -> layer));

      // First connection: authenticate, then drop it from the relay side (the reconnect trigger).
      try (Mux first = acceptAndAuthenticate()) {
        // nothing else — just prove the connection formed, then close it.
      }

      // The producer's serve loop must re-dial (reconnectBackoffMillis=200) and serve leios votes
      // again on the fresh connection — proving A4's interrupt+join close discipline released the
      // prior connection's responders/subscriber slot rather than leaking them.
      try (Mux second = acceptAndAuthenticate()) {
        AtomicBoolean stop = new AtomicBoolean(false);
        Thread publisher = publishUntilStopped(store, stop, 80);
        try {
          second
              .channel(DemoLeiosNotify.MINI_PROTOCOL_ID)
              .send(new DemoLeiosNotify.RequestNext().encode());
          DemoLeiosNotify reply =
              DemoLeiosNotify.decode(
                  second
                      .channel(DemoLeiosNotify.MINI_PROTOCOL_ID)
                      .receiveItem(Duration.ofSeconds(15).toNanos()));
          assertTrue(
              reply instanceof DemoLeiosNotify.Votes,
              "the reconnected backhaul must serve votes again, got " + reply);
        } finally {
          stop.set(true);
          publisher.join(2_000);
        }
      }
    } finally {
      System.clearProperty(RelayUpstreamClient.SERVE_LEIOS_VOTES_PROPERTY);
    }
  }

  private static DemoLeiosNotify.BlockAnnouncement ownAnnouncement() throws Exception {
    try (java.io.InputStream in =
        RelayUpstreamClientLeiosServeTest.class.getResourceAsStream(
            "/leios/notify-w32-announcement-rb51942.cbor")) {
      return (DemoLeiosNotify.BlockAnnouncement) DemoLeiosNotify.decode(in.readAllBytes());
    }
  }

  /** The relay's side of one fresh session: ask for {@code n} notifications, one per round trip. */
  private static List<DemoLeiosNotify> pull(Mux relay, WireGeneration wire, int n)
      throws Exception {
    Thread.ofVirtual()
        .start(
            new com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer(
                    relay.responderChannel(MiniProtocolId.KEEP_ALIVE))
                ::run);
    MuxChannel notify = relay.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
    List<DemoLeiosNotify> got = new java.util.ArrayList<>();
    for (int i = 0; i < n; i++) {
      LeiosNotifyConsumer.requestNext(notify, wire);
      got.add(
          LeiosNotifyConsumer.reply(notify.receiveItem(Duration.ofSeconds(15).toNanos()), wire));
    }
    return got;
  }

  /**
   * A drop and a redial with an EB forged and a vote cast DURING the outage: the new session
   * announces and offers that EB and carries that vote. Without the replay the new subscription
   * starts at the log tail and the EB (W42 seeds votes only) is never announced on it.
   */
  @Test
  @Timeout(60)
  void aBackhaulReconnectReOffersTheEbAndTheVoteFromTheOutage() throws Exception {
    System.setProperty(RelayUpstreamClient.SERVE_LEIOS_VOTES_PROPERTY, "true");
    try {
      relayListener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
      LeiosRelayStore store = new LeiosRelayStore();
      Thread.ofVirtual()
          .start(
              () ->
                  RelayUpstreamClient.serve(
                      spec(relayListener.getLocalPort(), () -> store), WireGeneration.W42));
      try (Mux first = acceptAndAuthenticate()) {
        // connected, then dropped from the relay side
      }
      // THE OUTAGE: nothing is subscribed. Forge an EB (body, closure, announcement) and cast.
      var point =
          new com.zw3rk.bean.network.protocols.leios.demo.DemoPoint(
              1_126_429L,
              java.util.HexFormat.of()
                  .parseHex("659c6a286cffe25ad0a187ee606f413a2fd912e2815488315009b4a34d556ce0"));
      store.putEb(
          point,
          new com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.Block(
              List.of(
                  new com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.TxRef(
                      seed(0xA1), 100))));
      store.putTxs(point, List.of(new byte[100]));
      store.putOwnAnnouncement(ownAnnouncement(), seed(0x77));
      store.publishOwnVotes(
          List.of(new DemoLeiosNotify.Vote(seed(5), 5, flaggedSig())), null);
      store.drainRemainder();

      try (Mux second = acceptAndAuthenticate()) {
        List<DemoLeiosNotify> got = pull(second, WireGeneration.W42, 4);
        assertTrue(got.get(0) instanceof DemoLeiosNotify.BlockAnnouncement, got.toString());
        assertTrue(got.get(1) instanceof DemoLeiosNotify.BlockOffer, got.toString());
        assertEquals(new DemoLeiosNotify.BlockTxsOffer(point), got.get(2), got.toString());
        assertTrue(got.get(3) instanceof DemoLeiosNotify.Votes, got.toString());
      }
    } finally {
      System.clearProperty(RelayUpstreamClient.SERVE_LEIOS_VOTES_PROPERTY);
    }
  }

  /** The switch: {@code -Dcardano.bean.leios.relay.replayOnReconnect=false} restores the old seed. */
  @Test
  @Timeout(60)
  void replayCanBeDisabledAndThenOnlyTheVoteSeedIsServed() throws Exception {
    System.setProperty(RelayUpstreamClient.SERVE_LEIOS_VOTES_PROPERTY, "true");
    System.setProperty(RelayUpstreamClient.REPLAY_ON_RECONNECT_PROPERTY, "false");
    try {
      relayListener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
      LeiosRelayStore store = new LeiosRelayStore();
      Thread.ofVirtual()
          .start(
              () ->
                  RelayUpstreamClient.serve(
                      spec(relayListener.getLocalPort(), () -> store), WireGeneration.W42));
      try (Mux first = acceptAndAuthenticate()) {
        // dropped
      }
      store.putOwnAnnouncement(ownAnnouncement(), seed(0x77));
      store.publishOwnVotes(
          List.of(new DemoLeiosNotify.Vote(seed(5), 5, flaggedSig())), null);
      store.drainRemainder();
      try (Mux second = acceptAndAuthenticate()) {
        List<DemoLeiosNotify> got = pull(second, WireGeneration.W42, 1);
        assertTrue(
            got.get(0) instanceof DemoLeiosNotify.Votes,
            "replay off: the first thing served is the 8 s vote seed, not an announcement: " + got);
      }
    } finally {
      System.clearProperty(RelayUpstreamClient.SERVE_LEIOS_VOTES_PROPERTY);
      System.clearProperty(RelayUpstreamClient.REPLAY_ON_RECONNECT_PROPERTY);
    }
  }

  /**
   * E29: the producer dials its relay seconds after boot, but the Leios store is built over a
   * minute later. A connection made while the supplier still returns null must start serving the
   * layer on that SAME live connection once the supplier turns non-null; before the fix it stayed
   * Leios-silent for its whole life (observed 9 h, 2026-10-28), freezing the relays' vote counters.
   */
  @Test
  @Timeout(30)
  void aLayerThatAppearsAfterTheDialIsServedOnTheAlreadyLiveBackhaul() throws Exception {
    lateLayerIsServed(WireGeneration.W36);
  }

  /** The deployed magic-164 wire. */
  @Test
  @Timeout(30)
  void aLayerThatAppearsAfterTheDialIsServedOnTheLiveBackhaulOnW42() throws Exception {
    lateLayerIsServed(WireGeneration.W42);
  }

  /**
   * The live ordering: the relay's RequestNext is already outstanding, and the park loop has seen
   * a null supplier at least once, BEFORE the layer is built.
   */
  private void lateLayerIsServed(WireGeneration wire) throws Exception {
    System.setProperty(RelayUpstreamClient.SERVE_LEIOS_VOTES_PROPERTY, "true");
    try {
      relayListener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
      LeiosRelayStore store = new LeiosRelayStore();
      LeiosServable layer = store.votesOnlyLayer();
      java.util.concurrent.atomic.AtomicReference<LeiosServable> late =
          new java.util.concurrent.atomic.AtomicReference<>();
      java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
      Thread.ofVirtual()
          .start(
              () ->
                  RelayUpstreamClient.serve(
                      spec(
                          relayListener.getLocalPort(),
                          () -> {
                            reads.incrementAndGet();
                            return late.get();
                          }),
                      wire));

      try (Mux relay = acceptAndAuthenticate()) {
        // Answer the producer's KeepAlive prober like the real relay does; this test waits past
        // its response deadline, and an unanswered probe would close the mux (#92).
        Thread.ofVirtual()
            .start(
                new com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer(
                        relay.responderChannel(MiniProtocolId.KEEP_ALIVE))
                    ::run);
        MuxChannel notify = relay.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
        // The relay asks first, exactly as its drain does right after the producer dials in.
        LeiosNotifyConsumer.requestNext(notify, wire);
        // Wait until the park loop has re-read the (still null) supplier at least once past the
        // connect-time read, i.e. past a full DROP_POLL_MILLIS tick.
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (reads.get() < 2 && System.nanoTime() < deadline) {
          Thread.sleep(50);
        }
        assertTrue(reads.get() >= 2, "the park loop must have polled the null supplier");
        // The store is built only now, AFTER the connection formed and the request is parked.
        late.set(layer);
        AtomicBoolean stop = new AtomicBoolean(false);
        Thread publisher = publishUntilStopped(store, stop, 120);
        try {
          DemoLeiosNotify reply =
              LeiosNotifyConsumer.reply(notify.receiveItem(Duration.ofSeconds(15).toNanos()), wire);
          assertTrue(
              reply instanceof DemoLeiosNotify.Votes,
              "a layer built after the dial must be served on the live link, got " + reply);
        } finally {
          stop.set(true);
          publisher.join(2_000);
        }
      }
    } finally {
      System.clearProperty(RelayUpstreamClient.SERVE_LEIOS_VOTES_PROPERTY);
    }
  }

  /** A 48-byte vote signature carrying the compressed-G1 flag, which the vote decoder requires. */
  private static byte[] flaggedSig() {
    byte[] sig = new byte[48];
    sig[0] = (byte) 0x80;
    return sig;
  }
}
