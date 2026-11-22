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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The standing link keeps one {@link LeiosOfferDiscipline.Receiver} for the connection. 255 votes
 * and an announcement fill one 256-item batch; the body offer in the next batch must not be
 * rejected, and the follower must not dial a second connection.
 */
final class LeiosEbFollowerW42OfferBatchTest {

  private static final long MAGIC = 164L;

  /** {@link LeiosEbFollower}'s {@code NOTIFICATIONS_PER_BATCH}. */
  private static final int BATCH = 256;

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void anOfferInTheNextBatchStaysOnTheSameConnection() throws Exception {
    DemoLeiosNotify.BlockAnnouncement announcement = fixtureAnnouncement();
    DemoPoint point = LeiosOfferDiscipline.announcedPoint(announcement).orElseThrow();
    byte[] vote = new DemoLeiosNotify.Votes(java.util.List.of(vote())).encode(WireGeneration.W42);
    byte[] announced = announcement.encode(WireGeneration.W42);
    byte[] offer =
        new DemoLeiosNotify.BlockOffer(point, announcement.announcement().ebSize())
            .encode(WireGeneration.W42);

    AtomicInteger connections = new AtomicInteger();
    AtomicBoolean accept = new AtomicBoolean(true);
    AtomicBoolean running = new AtomicBoolean(true);
    CountDownLatch survived = new CountDownLatch(1);
    AtomicReference<Socket> open = new AtomicReference<>();
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      Thread.ofVirtual()
          .start(
              () -> {
                while (accept.get()) {
                  try {
                    Socket socket = listener.accept();
                    if (connections.incrementAndGet() == 1) {
                      open.set(socket);
                      script(socket, vote, announced, offer, survived);
                    }
                  } catch (IOException closed) {
                    return;
                  }
                }
              });

      int port = listener.getLocalPort();
      Thread follower =
          Thread.ofVirtual()
              .start(
                  () ->
                      LeiosEbFollower.follow(
                          "127.0.0.1",
                          port,
                          MAGIC,
                          LeiosClosureSources.single(
                              new LeiosClosureSource("127.0.0.1", port, MAGIC)),
                          new LeiosRelayStore(),
                          running::get,
                          LeiosClosurePuller.AcquisitionListener.NONE,
                          LeiosClosureSources.AttemptObserver.NONE,
                          puller -> {},
                          new LeiosEbFollower.Tuning(60_000, 50, false),
                          LeiosEbFollower.OfferGraph.off(),
                          com.zw3rk.bean.network.protocols.leios.demo.LeiosVoteTrace.Hop.OFF,
                          WireGeneration.W42,
                          null));

      assertTrue(
          survived.await(
              Duration.ofSeconds(20).toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS));
      running.set(false);
      Socket socket = open.get();
      if (socket != null) {
        socket.close();
      }
      assertTrue(follower.join(Duration.ofSeconds(10)), "the follower stops when the link closes");
      assertEquals(1, connections.get(), "a rejected offer would reconnect");
    }
  }

  private static void script(
      Socket socket, byte[] vote, byte[] announcement, byte[] offer, CountDownLatch survived) {
    try (socket) {
      Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
      mux.start();
      HandshakeServer.respond(mux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC);
      Thread.ofVirtual()
          .start(() -> new KeepAliveServer(mux.responderChannel(MiniProtocolId.KEEP_ALIVE)).run());
      MuxChannel notify = mux.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID);
      for (int i = 0; i < BATCH - 1; i++) {
        notify.receiveItem();
        notify.send(vote);
      }
      notify.receiveItem();
      notify.send(announcement);
      notify.receiveItem();
      notify.send(offer);
      notify.receiveItem(); // the next batch asked again: the offer did not drop the link
      survived.countDown();
      notify.receiveItem(); // park until the test closes the socket
    } catch (RuntimeException | IOException ended) {
      // the test closes the socket once the latch has opened
    }
  }

  private static DemoLeiosNotify.Vote vote() {
    byte[] rb = new byte[32];
    byte[] sig = new byte[48];
    java.util.Arrays.fill(rb, (byte) 4);
    java.util.Arrays.fill(sig, (byte) 5);
    sig[0] |= (byte) 0x80; // the vote decoder requires the compressed-G1 flag
    return new DemoLeiosNotify.Vote(rb, 1, sig);
  }

  private static DemoLeiosNotify.BlockAnnouncement fixtureAnnouncement() throws IOException {
    try (InputStream in =
        LeiosEbFollowerW42OfferBatchTest.class.getResourceAsStream(
            "/leios/notify-w32-announcement-rb51942.cbor")) {
      return (DemoLeiosNotify.BlockAnnouncement) DemoLeiosNotify.decode(in.readAllBytes());
    }
  }
}
