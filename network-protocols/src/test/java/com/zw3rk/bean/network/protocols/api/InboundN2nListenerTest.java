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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingClient;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

final class InboundN2nListenerTest {

  @Test
  void settingsBoundUntrustedResourceInputs() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new InboundN2nListener.Settings(0, 2, 0, false, false, false, true, 32));
    assertThrows(
        IllegalArgumentException.class,
        () -> new InboundN2nListener.Settings(0, 2, 1, false, false, false, true, 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> new InboundN2nListener.Settings(65_536, 2, 1, false, false, false, true, 32));
  }

  @Test
  void testControllerProvesStartCapShedAndIdempotentCloseWithoutBinding() throws Exception {
    AtomicBoolean started = new AtomicBoolean();
    AtomicBoolean closed = new AtomicBoolean();
    AtomicInteger cap = new AtomicInteger(8);
    InboundN2nListener.Controller controller =
        new InboundN2nListener.Controller() {
          @Override
          public void start() {
            started.set(true);
          }

          @Override
          public int port() {
            return 3001;
          }

          @Override
          public N2nResponderSession.Snapshot snapshot() {
            return new N2nResponderSession.Snapshot(3, 8, cap.get(), 0, !closed.get());
          }

          @Override
          public void setConnectionLimit(int limit) {
            cap.set(limit);
          }

          @Override
          public int shedTo(int target) {
            return Math.max(0, 3 - target);
          }

          @Override
          public Optional<N2nResponderSession.Event> poll(Duration timeout) {
            return Optional.empty();
          }

          @Override
          public void close() {
            closed.set(true);
          }
        };

    N2nResponderSession session = InboundN2nListener.fromController(controller);
    assertFalse(started.get(), "constructing a listener must not race ahead of the owner's start");
    session.start();
    assertTrue(started.get());
    assertEquals(3001, session.port());
    session.setConnectionLimit(4);
    assertEquals(4, session.snapshot().effectiveConnectionLimit());
    assertEquals(2, session.shedTo(1));
    assertFalse(session.isClosed());
    session.close();
    session.close();
    assertTrue(session.isClosed());
    assertTrue(closed.get());
    assertInstanceOf(
        N2nResponderSession.Event.Closed.class,
        session.poll(Duration.ZERO).orElseThrow(),
        "close must be an explicit terminal event, not an ambiguous empty poll");
  }

  @Test
  void chainViewIsStrictlyReadOnlyAtTheBoundary() {
    assertEquals(
        4,
        java.util.Arrays.stream(InboundN2nListener.ChainView.class.getDeclaredMethods())
            .filter(method -> java.lang.reflect.Modifier.isAbstract(method.getModifiers()))
            .count());
  }

  @Test
  void chainViewAdapterPreservesEventDrivenRangeAndObserverSemantics() {
    N2nResponderSession.Point cursor = point(10, 1);
    N2nResponderSession.Point next = point(11, 2);
    byte[] rangeBody = {9, 8, 7};
    List<String> hooks = new ArrayList<>();
    List<N2nResponderSession.Event> events = new ArrayList<>();
    AtomicReference<Duration> timeoutSeen = new AtomicReference<>();
    InboundN2nListener.ChainView view =
        new InboundN2nListener.ChainView() {
          @Override
          public N2nResponderSession.Tip tip() {
            return new N2nResponderSession.Tip(next, 11);
          }

          @Override
          public Optional<N2nResponderSession.Point> findIntersect(
              List<N2nResponderSession.Point> points) {
            return Optional.of(cursor);
          }

          @Override
          public Optional<N2nResponderSession.Header> nextHeader(N2nResponderSession.Point point) {
            throw new AssertionError("event-driven await must not fall back to polling nextHeader");
          }

          @Override
          public Optional<byte[]> block(N2nResponderSession.Point point) {
            return Optional.empty();
          }

          @Override
          public Optional<N2nResponderSession.Header> awaitNextHeader(
              N2nResponderSession.Point point, Duration timeout) {
            assertEquals(cursor, point);
            timeoutSeen.set(timeout);
            return Optional.of(new N2nResponderSession.Header(next, new byte[] {1, 2, 3}));
          }

          @Override
          public List<byte[]> blockRange(
              N2nResponderSession.Point from, N2nResponderSession.Point to) {
            assertEquals(cursor, from);
            assertEquals(next, to);
            return List.of(rangeBody);
          }

          @Override
          public void onUnserveableCursor(N2nResponderSession.Point point) {
            hooks.add("unserveable:" + point.slot());
          }

          @Override
          public void onServedForward(N2nResponderSession.Point point) {
            hooks.add("served:" + point.slot());
          }

          @Override
          public void onRequestNext() {
            hooks.add("request");
          }

          @Override
          public void onAwaitTip() {
            hooks.add("await");
          }

          @Override
          public void onTipAvailable() {
            hooks.add("available");
          }
        };

    ChainReader reader = InboundN2nListener.adapt(view, "peer-a", events::add);
    Duration timeout = Duration.ofMillis(7);
    ChainReader.ServedHeader awaited =
        reader
            .awaitNextHeader(toInternal(cursor), timeout)
            .orElseThrow(() -> new AssertionError("facade dropped event-driven header"));
    assertEquals(toInternal(next), awaited.point());
    org.junit.jupiter.api.Assertions.assertArrayEquals(new byte[] {1, 2, 3}, awaited.header());
    assertEquals(timeout, timeoutSeen.get());

    List<byte[]> range = reader.blockRange(toInternal(cursor), toInternal(next));
    rangeBody[0] = 0;
    org.junit.jupiter.api.Assertions.assertArrayEquals(
        new byte[] {9, 8, 7}, range.getFirst(), "provider must own returned block bytes");

    reader.onUnserveableCursor(toInternal(cursor));
    reader.onRequestNext();
    reader.onAwaitTip();
    reader.onTipAvailable();
    reader.onServedForward(toInternal(next));
    assertEquals(List.of("unserveable:10", "request", "await", "available", "served:11"), hooks);
    N2nResponderSession.Event.HeaderServed served =
        assertInstanceOf(N2nResponderSession.Event.HeaderServed.class, events.getFirst());
    assertEquals("peer-a", served.peer());
    assertEquals(next, served.point());
  }

  @Test
  @Timeout(20)
  void perPeerFactoryAndDynamicAdvertisementAreConsultedForEachLiveRequest() throws Exception {
    InboundN2nListener.Settings settings =
        new InboundN2nListener.Settings(
            0, 2, 2, false, false, false, true, 32, true, List.of(), false, Optional.empty());
    AtomicReference<String> peerSeen = new AtomicReference<>();
    AtomicReference<List<PeerDeliveryObserver.Peer>> advertised =
        new AtomicReference<>(
            List.of(new PeerDeliveryObserver.Peer(new byte[] {10, 0, 0, 1}, 3001)));
    List<Integer> requestedLimits = new ArrayList<>();

    try (N2nResponderSession listener =
        InboundN2nListener.open(
            settings,
            emptyChain(),
            peer -> {
              peerSeen.set(peer);
              return emptyChain();
            },
            limit -> {
              requestedLimits.add(limit);
              return advertised.get();
            })) {
      listener.start();
      try (Socket socket = new Socket("localhost", listener.port())) {
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        try {
          mux.start();
          assertInstanceOf(
              HandshakeResult.Accepted.class,
              HandshakeClient.negotiate(
                  mux.channel(MiniProtocolId.HANDSHAKE), settings.networkMagic(), false, 1));
          PeerSharingClient client =
              new PeerSharingClient(mux.channel(MiniProtocolId.PEER_SHARING));
          assertEquals(List.of(new PeerAddress.Ipv4(0x0A000001L, 3001)), client.requestPeers(1));

          advertised.set(List.of(new PeerDeliveryObserver.Peer(new byte[] {10, 0, 0, 2}, 3002)));
          assertEquals(List.of(new PeerAddress.Ipv4(0x0A000002L, 3002)), client.requestPeers(1));
          client.done();
        } finally {
          mux.close();
        }
      }
    }

    assertTrue(peerSeen.get().startsWith("inbound:"), "factory must receive the real peer label");
    assertEquals(List.of(1, 1), requestedLimits, "advertisement must be evaluated per request");
  }

  @Test
  @Timeout(20)
  void lifecycleObserverIsLosslessWhenHeaderTelemetrySaturatesTheEventQueue() throws Exception {
    InboundN2nListener.Settings settings =
        new InboundN2nListener.Settings(
            0, 2, 1, false, false, false, true, 1, false, List.of(), false, Optional.empty());
    AtomicReference<String> connected = new AtomicReference<>();
    AtomicReference<String> disconnected = new AtomicReference<>();
    CountDownLatch disconnectedDirectly = new CountDownLatch(1);
    N2nResponderSession.Point servedPoint = point(1, 7);
    InboundN2nListener.ChainView oneHeader =
        new InboundN2nListener.ChainView() {
          @Override
          public N2nResponderSession.Tip tip() {
            return new N2nResponderSession.Tip(servedPoint, 0);
          }

          @Override
          public Optional<N2nResponderSession.Point> findIntersect(
              List<N2nResponderSession.Point> points) {
            return Optional.of(N2nResponderSession.Point.origin());
          }

          @Override
          public Optional<N2nResponderSession.Header> nextHeader(N2nResponderSession.Point cursor) {
            return cursor.isOrigin()
                ? Optional.of(new N2nResponderSession.Header(servedPoint, new byte[] {0}))
                : Optional.empty();
          }

          @Override
          public Optional<byte[]> block(N2nResponderSession.Point point) {
            return Optional.empty();
          }
        };

    try (N2nResponderSession listener =
        InboundN2nListener.open(
            settings,
            oneHeader,
            ignored -> oneHeader,
            ignored -> List.of(),
            new InboundN2nListener.ConnectionObserver() {
              @Override
              public void onConnected(String peer) {
                connected.set(peer);
              }

              @Override
              public void onDisconnected(String peer) {
                disconnected.set(peer);
                disconnectedDirectly.countDown();
              }
            })) {
      listener.start();
      Mux mux = Mux.connectTcp("localhost", listener.port(), 5_000);
      assertInstanceOf(
          HandshakeResult.Accepted.class,
          HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), 2));
      assertInstanceOf(
          N2nResponderSession.Event.Connected.class,
          listener.poll(Duration.ofSeconds(5)).orElseThrow());

      ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      assertInstanceOf(
          ChainSyncMessage.IntersectFound.class, chainSync.findIntersect(List.of(Point.ORIGIN)));
      assertInstanceOf(ChainSyncMessage.RollBackward.class, chainSync.requestNext());
      assertInstanceOf(ChainSyncMessage.RollForward.class, chainSync.requestNext());

      // HeaderServed now fills the one-slot telemetry queue; drop the peer without draining it.
      mux.close();

      assertTrue(
          disconnectedDirectly.await(5, TimeUnit.SECONDS),
          "disconnect cleanup must not depend on space in the telemetry queue");
      assertEquals(connected.get(), disconnected.get(), "lifecycle labels must pair exactly");
      assertTrue(listener.snapshot().droppedEvents() > 0, "the queue must actually be saturated");
      assertInstanceOf(
          N2nResponderSession.Event.HeaderServed.class,
          listener.poll(Duration.ZERO).orElseThrow(),
          "optional telemetry should remain bounded while lifecycle cleanup bypasses it");
    }
  }

  @Test
  void settingsHaveDefensibleHardUpperBounds() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new InboundN2nListener.Settings(
                0, 2, Integer.MAX_VALUE, false, false, false, true, 32));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new InboundN2nListener.Settings(0, 2, 1, false, false, false, true, Integer.MAX_VALUE));
    List<PeerDeliveryObserver.Peer> tooManyPeers =
        java.util.stream.IntStream.range(0, 256)
            .mapToObj(
                i ->
                    new PeerDeliveryObserver.Peer(
                        new byte[] {1, 2, (byte) (i >>> 8), (byte) i}, 3001))
            .toList();
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new InboundN2nListener.Settings(
                0, 2, 1, false, false, false, true, 32, tooManyPeers, true));
  }

  @Test
  void explicitTransactionDeliveryBypassesTheBoundedObservationBufferAndOwnsBytes() {
    byte[][] delivered = new byte[1][];
    byte[][] queried = new byte[1][];
    AtomicInteger fallbackEvents = new AtomicInteger();
    InboundN2nListener.Settings settings =
        new InboundN2nListener.Settings(
            0,
            2,
            1,
            false,
            false,
            true,
            false,
            1,
            false,
            List.of(),
            false,
            Optional.of(
                new InboundN2nListener.TransactionDelivery() {
                  @Override
                  public boolean hasTransaction(byte[] transactionId) {
                    queried[0] = transactionId;
                    return true;
                  }

                  @Override
                  public void deliver(byte[] rawCbor) {
                    delivered[0] = rawCbor;
                  }
                }));
    var consumer =
        InboundN2nListener.transactionConsumer(
            settings, ignored -> fallbackEvents.incrementAndGet());
    byte[] raw = {1, 2, 3};
    byte[] txId = {4, 5, 6};

    assertTrue(consumer.hasTx(txId));
    consumer.receive(raw);
    txId[0] = 9;
    raw[0] = 9;

    assertEquals(
        0, fallbackEvents.get(), "explicit lossless delivery must bypass observation queue");
    org.junit.jupiter.api.Assertions.assertArrayEquals(new byte[] {4, 5, 6}, queried[0]);
    org.junit.jupiter.api.Assertions.assertArrayEquals(new byte[] {1, 2, 3}, delivered[0]);
  }

  @Test
  @Timeout(20)
  void peerSharingWillingnessIsIndependentOfAdvertisementContents() throws Exception {
    InboundN2nListener.Settings willingEmpty =
        new InboundN2nListener.Settings(
            0, 2, 1, false, false, false, true, 32, true, List.of(), false, Optional.empty());
    InboundN2nListener.Settings unwillingNonEmpty =
        new InboundN2nListener.Settings(
            0,
            2,
            1,
            false,
            false,
            false,
            true,
            32,
            false,
            List.of(new PeerDeliveryObserver.Peer(new byte[] {127, 0, 0, 1}, 3001)),
            false,
            Optional.empty());

    assertEquals(1, negotiatedPeerSharing(willingEmpty));
    assertEquals(0, negotiatedPeerSharing(unwillingNonEmpty));
  }

  @Test
  @Timeout(20)
  void transactionCallbackCanCloseSessionWithoutSelfJoinOrEarlyClosedEvent() throws Exception {
    AtomicReference<N2nResponderSession> owner = new AtomicReference<>();
    CountDownLatch callbackReturned = new CountDownLatch(1);
    InboundN2nListener.Settings settings =
        new InboundN2nListener.Settings(
            0,
            2,
            1,
            false,
            false,
            true,
            false,
            32,
            false,
            List.of(),
            false,
            Optional.of(
                new InboundN2nListener.TransactionDelivery() {
                  @Override
                  public boolean hasTransaction(byte[] transactionId) {
                    return false;
                  }

                  @Override
                  public void deliver(byte[] rawCbor) {
                    owner.get().close();
                    callbackReturned.countDown();
                  }
                }));
    N2nResponderSession listener = InboundN2nListener.open(settings, emptyChain());
    owner.set(listener);
    listener.start();
    try (Socket socket = new Socket("localhost", listener.port())) {
      Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
      try {
        mux.start();
        assertInstanceOf(
            HandshakeResult.Accepted.class,
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), 2));
        byte[] txId = new byte[32];
        byte[] body = {1};
        TxProvider provider =
            (fromIndex, max) ->
                fromIndex == 0 ? List.of(new TxProvider.Entry(txId, body.length, body)) : List.of();
        Thread.ofVirtual()
            .start(
                new TxSubmission2Client(mux.channel(MiniProtocolId.TX_SUBMISSION2), provider)::run);
        assertTrue(
            callbackReturned.await(5, TimeUnit.SECONDS),
            "callback-triggered close must return without joining its own responder task");
      } finally {
        mux.close();
      }
    }

    listener.close();

    N2nResponderSession.Event terminal = null;
    for (int attempt = 0; attempt < 16 && terminal == null; attempt++) {
      N2nResponderSession.Event event = listener.poll(Duration.ofSeconds(1)).orElse(null);
      if (event instanceof N2nResponderSession.Event.Closed) {
        terminal = event;
      }
    }
    assertInstanceOf(N2nResponderSession.Event.Closed.class, terminal);
    assertEquals(0, listener.snapshot().activeConnections());
  }

  @Test
  void twoArgServedForwardKeepsTheBlockingFlag() {
    N2nResponderSession.Point next = point(11, 4);
    List<String> hooks = new ArrayList<>();
    List<N2nResponderSession.Event> events = new ArrayList<>();
    InboundN2nListener.ChainView view =
        new InboundN2nListener.ChainView() {
          @Override
          public N2nResponderSession.Tip tip() {
            return new N2nResponderSession.Tip(next, 1);
          }

          @Override
          public Optional<N2nResponderSession.Point> findIntersect(
              List<N2nResponderSession.Point> points) {
            return Optional.of(N2nResponderSession.Point.origin());
          }

          @Override
          public Optional<N2nResponderSession.Header> nextHeader(
              N2nResponderSession.Point cursor) {
            return Optional.empty();
          }

          @Override
          public Optional<byte[]> block(N2nResponderSession.Point point) {
            return Optional.empty();
          }

          @Override
          public void onServedForward(N2nResponderSession.Point point, boolean blockingRead) {
            hooks.add("served:" + point.slot() + ":" + blockingRead);
          }
        };

    ChainReader reader = InboundN2nListener.adapt(view, "peer-a", events::add);
    reader.onServedForward(toInternal(next), true);

    assertEquals(List.of("served:11:true"), hooks);
    assertEquals(1, events.size(), "one HeaderServed, not a second from the one-arg hook");
    N2nResponderSession.Event.HeaderServed served =
        assertInstanceOf(N2nResponderSession.Event.HeaderServed.class, events.getFirst());
    assertEquals("peer-a", served.peer());
    assertEquals(next, served.point());
  }

  private static int negotiatedPeerSharing(InboundN2nListener.Settings settings) throws Exception {
    try (N2nResponderSession listener = InboundN2nListener.open(settings, emptyChain())) {
      listener.start();
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", listener.port()), 5_000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        try {
          mux.start();
          HandshakeResult result =
              HandshakeClient.negotiate(
                  mux.channel(MiniProtocolId.HANDSHAKE), settings.networkMagic(), false, 1);
          return assertInstanceOf(HandshakeResult.Accepted.class, result).data().peerSharing();
        } finally {
          mux.close();
        }
      }
    }
  }

  private static InboundN2nListener.ChainView emptyChain() {
    return new InboundN2nListener.ChainView() {
      @Override
      public N2nResponderSession.Tip tip() {
        return new N2nResponderSession.Tip(N2nResponderSession.Point.origin(), -1);
      }

      @Override
      public Optional<N2nResponderSession.Point> findIntersect(
          List<N2nResponderSession.Point> points) {
        return Optional.of(N2nResponderSession.Point.origin());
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

  private static N2nResponderSession.Point point(long slot, int marker) {
    byte[] hash = new byte[32];
    hash[0] = (byte) marker;
    return N2nResponderSession.Point.at(slot, hash);
  }

  private static com.zw3rk.bean.network.protocols.Point toInternal(
      N2nResponderSession.Point point) {
    return com.zw3rk.bean.network.protocols.Point.at(point.slot(), point.hash());
  }
}
