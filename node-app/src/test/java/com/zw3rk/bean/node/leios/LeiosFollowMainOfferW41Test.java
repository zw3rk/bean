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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * LF4 (w41 step 4): the diagnostic follower's LeiosNotify consumer ({@link
 * LeiosFollowMain#consumeNotify}) holds a W41 producer's offers to the offer discipline: an offer
 * of an endorser block the producer did not announce on this connection is refused before a fetch
 * is queued for it ({@code checkLeiosBlockOffer}, ouroboros-consensus {@code 5cc95f4c}, {@code
 * ouroboros-consensus/src/ouroboros-consensus/LeiosDemoLogic.hs:2203-2234}; {@code
 * ExnLeiosBlockOfferWithoutAnnouncement}, {@code :2224-2225}). The w36 line ({@code cbd10033}) has
 * no such rule, and its consumer still queues the offer. The cardano-ledger trees the remediation
 * pins carry no Leios mini-protocol.
 */
final class LeiosFollowMainOfferW41Test {

  private static final long READ_NANOS = TimeUnit.SECONDS.toNanos(10);

  private static final DemoPoint POINT = new DemoPoint(4_242L, filled(32, 0x5A));

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @FunctionalInterface
  private interface PairTest {
    void run(MuxChannel consumer, MuxChannel producer) throws Exception;
  }

  private static void withPair(PairTest test) throws Exception {
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        Socket clientSocket = new Socket(listener.getInetAddress(), listener.getLocalPort());
        Socket serverSocket = listener.accept();
        Mux client =
            new Mux(
                new StreamBearer(clientSocket.getInputStream(), clientSocket.getOutputStream()));
        Mux server =
            new Mux(
                new StreamBearer(serverSocket.getInputStream(), serverSocket.getOutputStream()))) {
      client.start();
      server.start();
      test.run(
          client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID),
          server.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID));
    }
  }

  private static void consume(
      MuxChannel notify, WireGeneration wire, LinkedBlockingQueue<LeiosFollowMain.FetchJob> jobs) {
    LeiosFollowMain.consumeNotify(
        notify,
        wire,
        new AtomicBoolean(true),
        jobs,
        new ConcurrentHashMap<>(),
        LeiosVoteVerifier.of(List.of()),
        new LeiosRelayStore());
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName(
      "(-) W41: an offer of an EB the producer did not announce is refused, nothing queued")
  void w41UnannouncedOfferIsRefused() throws Exception {
    LinkedBlockingQueue<LeiosFollowMain.FetchJob> jobs = new LinkedBlockingQueue<>();
    withPair(
        (consumer, producer) -> {
          Thread.ofVirtual()
              .start(
                  () -> {
                    producer.receiveItem(READ_NANOS); // RequestNext [3]
                    producer.send(
                        new DemoLeiosNotify.BlockOffer(POINT, 76).encode(WireGeneration.W41));
                  });
          assertThrows(ProtocolException.class, () -> consume(consumer, WireGeneration.W41, jobs));
        });
    assertTrue(jobs.isEmpty(), "no fetch for a refused offer");
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(=) W36: the same offer is queued for a fetch, as before")
  void w36OfferIsQueued() throws Exception {
    LinkedBlockingQueue<LeiosFollowMain.FetchJob> jobs = new LinkedBlockingQueue<>();
    withPair(
        (consumer, producer) -> {
          Thread.ofVirtual()
              .start(
                  () -> {
                    producer.receiveItem(READ_NANOS); // RequestNext [0]
                    producer.send(new DemoLeiosNotify.BlockOffer(POINT, 70_100).encode());
                    producer.receiveItem(READ_NANOS);
                    producer.send(new DemoLeiosNotify.Done().encode()); // [5] ends the W36 loop
                  });
          consume(consumer, WireGeneration.W36, jobs);
        });
    assertEquals(List.of(new LeiosFollowMain.FetchJob(POINT, false)), List.copyOf(jobs));
  }
}
