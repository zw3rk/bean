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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.relay.LoopbackBind;
import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Lossless outbound transaction capture through the owner-neutral provider facade. */
final class OutboundN2nCaptureTransportTransactionsTest {

  @Test
  @Timeout(20)
  void realResponderCaptureIsOrderedBackpressuredCopiedAndClosedWithTheLink() throws Exception {
    byte[] firstId = id(1);
    byte[] secondId = id(2);
    byte[] firstBody = {11, 12, 13};
    byte[] secondBody = {21, 22, 23};
    List<TxProvider.Entry> offered =
        List.of(
            new TxProvider.Entry(firstId, TxSubmission2.txWireSize(firstBody.length), firstBody),
            new TxProvider.Entry(
                secondId, TxSubmission2.txWireSize(secondBody.length), secondBody));
    TxProvider provider =
        (from, max) ->
            from >= offered.size()
                ? List.of()
                : List.copyOf(offered.subList(from, Math.min(offered.size(), from + max)));

    CountDownLatch firstAnnouncementEntered = new CountDownLatch(1);
    CountDownLatch releaseFirstAnnouncement = new CountDownLatch(1);
    CountDownLatch fourEvents = new CountDownLatch(4);
    List<String> order = new CopyOnWriteArrayList<>();
    List<byte[]> copiedIds = new CopyOnWriteArrayList<>();
    List<byte[]> copiedBodies = new CopyOnWriteArrayList<>();
    OutboundN2nCaptureTransport.CaptureDelivery capture =
        new OutboundN2nCaptureTransport.CaptureDelivery() {
          @Override
          public void deliver(OutboundN2nCaptureTransport.CaptureEvent event) {
            if (event instanceof OutboundN2nCaptureTransport.CaptureEvent.TransactionBody body) {
              byte[] raw = body.rawTransaction();
              copiedBodies.add(body.rawTransaction());
              order.add("body-" + raw[0]);
              raw[0] = 99;
              fourEvents.countDown();
            }
          }

          @Override
          public boolean hasTransaction(
              OutboundN2nCaptureTransport.CaptureEvent.TransactionId announcement) {
            byte[] txId = announcement.txId();
            copiedIds.add(announcement.txId());
            order.add("id-" + txId[31]);
            txId[0] = 99;
            fourEvents.countDown();
            if (firstAnnouncementEntered.getCount() != 0) {
              firstAnnouncementEntered.countDown();
              await(releaseFirstAnnouncement);
            }
            return false;
          }
        };

    try (TransactionPeer peer = new TransactionPeer(provider);
        OutboundN2nCaptureTransport transport =
            OutboundN2nCaptureTransport.open(
                settings(),
                new OutboundN2nCaptureTransport.KeepAlivePolicy(
                    Duration.ofSeconds(1), Duration.ofSeconds(1)),
                capture)) {
      PeerSelectionRuntime.Connection connection = transport.connect(peer.peer()).orElseThrow();
      connection.activate();

      assertTrue(firstAnnouncementEntered.await(3, TimeUnit.SECONDS));
      Thread.sleep(100);
      assertEquals(
          List.of("id-1"),
          order,
          "the synchronous owner decision must backpressure this peer's protocol task");
      assertFalse(peer.providerFinished(), "the provider cannot advance past owner backpressure");

      releaseFirstAnnouncement.countDown();
      assertTrue(fourEvents.await(5, TimeUnit.SECONDS), "both ids and bodies must be delivered");
      assertEquals(List.of("id-1", "id-2", "body-11", "body-21"), order);
      assertArrayEquals(firstId, copiedIds.get(0), "announcement owns a copied tx id");
      assertArrayEquals(firstBody, copiedBodies.get(0), "body event owns copied raw bytes");
      assertTimeoutPreemptively(Duration.ofSeconds(3), transport::close);
    }
  }

  @Test
  @Timeout(20)
  void aCaptureSessionPublishesItsIngestGaugeUnderThePeerNotThePlaceholderLabel() throws Exception {
    // BEAN-ADR-20260817-16. The capture path used the two-argument TxSubmission2Server constructor,
    // which labels the session "?" — so every concurrent capture session published
    // bean_txsub2_ingest_idle_seconds{peer="?"}. A repeated label set in one scrape is rejected by
    // Prometheus outright, costing EVERY bean metric from that process, not just this family.
    TxProvider nothingToOffer = (from, max) -> List.of();
    OutboundN2nCaptureTransport.CaptureDelivery capture =
        new OutboundN2nCaptureTransport.CaptureDelivery() {
          @Override
          public void deliver(OutboundN2nCaptureTransport.CaptureEvent event) {}

          @Override
          public boolean hasTransaction(
              OutboundN2nCaptureTransport.CaptureEvent.TransactionId announcement) {
            return false;
          }
        };

    try (TransactionPeer peer = new TransactionPeer(nothingToOffer);
        OutboundN2nCaptureTransport transport =
            OutboundN2nCaptureTransport.open(
                settings(),
                new OutboundN2nCaptureTransport.KeepAlivePolicy(
                    Duration.ofSeconds(1), Duration.ofSeconds(1)),
                capture)) {
      PeerSelectionRuntime.Connection connection = transport.connect(peer.peer()).orElseThrow();
      connection.activate();

      String expected = "capture/127.0.0.1:" + peer.peer().port();
      boolean labelled = false;
      // Bounded by time, not by 100 polls: a loaded 2-vCPU runner may not schedule it in 5 s.
      long labelDeadline = System.nanoTime() + 15_000_000_000L;
      while (!labelled && System.nanoTime() < labelDeadline) {
        labelled =
            TxIngestActivity.shared().samples().stream()
                .anyMatch(sample -> sample.peer().equals(expected));
        if (!labelled) {
          Thread.sleep(50);
        }
      }
      assertTrue(
          labelled,
          "the capture session must identify its peer in the tx-ingest gauge; saw "
              + TxIngestActivity.shared().describe());
    }
  }

  private static OutboundN2nCaptureTransport.Settings settings() {
    return new OutboundN2nCaptureTransport.Settings(
        2,
        Duration.ofSeconds(1),
        Duration.ofSeconds(1),
        Duration.ofSeconds(2),
        Duration.ofSeconds(3),
        32,
        1,
        false,
        List.of());
  }

  private static byte[] id(int suffix) {
    byte[] id = new byte[32];
    id[31] = (byte) suffix;
    return id;
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError(interrupted);
    }
  }

  private static final class TransactionPeer implements AutoCloseable {
    private final ServerSocket listener;
    private final TxProvider provider;
    private final AtomicBoolean closing = new AtomicBoolean();
    private final AtomicBoolean providerFinished = new AtomicBoolean();
    private final AtomicReference<Mux> mux = new AtomicReference<>();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final Thread server;

    private TransactionPeer(TxProvider provider) throws Exception {
      this.provider = provider;
      listener = LoopbackBind.serverSocket();
      server = Thread.ofVirtual().name("outbound-tx-capture-peer").start(this::serve);
    }

    private PeerDeliveryObserver.Peer peer() {
      return new PeerDeliveryObserver.Peer(new byte[] {127, 0, 0, 1}, listener.getLocalPort());
    }

    private boolean providerFinished() {
      return providerFinished.get();
    }

    private void serve() {
      try (Socket socket = listener.accept()) {
        Mux accepted = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.set(accepted);
        accepted.start();
        HandshakeServer.respond(
            accepted.responderChannel(MiniProtocolId.HANDSHAKE), settings().networkMagic());
        ChainReader empty = new OriginChain();
        Thread.ofVirtual()
            .start(new KeepAliveServer(accepted.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);
        Thread.ofVirtual()
            .start(
                new ChainSyncServer(accepted.responderChannel(MiniProtocolId.CHAIN_SYNC), empty)
                    ::run);
        Thread.ofVirtual()
            .start(
                new BlockFetchServer(accepted.responderChannel(MiniProtocolId.BLOCK_FETCH), empty)
                    ::run);
        Thread tx =
            Thread.ofVirtual()
                .start(
                    () -> {
                      try {
                        new TxSubmission2Client(
                                accepted.channel(MiniProtocolId.TX_SUBMISSION2), provider)
                            .run();
                      } finally {
                        providerFinished.set(true);
                      }
                    });
        tx.join();
        accepted.close();
      } catch (Throwable serverFailure) {
        if (!closing.get()) {
          failure.set(serverFailure);
        }
      }
    }

    @Override
    public void close() throws Exception {
      closing.set(true);
      Mux accepted = mux.get();
      if (accepted != null) {
        accepted.close();
      }
      listener.close();
      server.join(3_000);
      assertFalse(server.isAlive(), "transaction peer must terminate");
      if (failure.get() != null) {
        throw new AssertionError("transaction peer failed", failure.get());
      }
    }
  }

  private static final class OriginChain implements ChainReader {
    @Override
    public Tip tip() {
      return new Tip(Point.ORIGIN, 0);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return points.stream().filter(Point::isOrigin).findFirst();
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
}
