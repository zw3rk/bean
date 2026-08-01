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
package com.zw3rk.bean.network.protocols.leios.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (WP15, live vote freeze 2026-07-15) — <b>an unserved closure reply wedged the whole
 * standing EB-follow loop</b>. The w27+ demo-fetch responder sends NO reply for content it does
 * not hold (the #126 skip semantics — a body it never retained, a closure it never completed);
 * {@code followInto}'s fetch receives were UNBOUNDED, so one unserved {@code BlockTxsRequest}
 * parked the loop in AWAIT forever — until the peer reset the TCP, and the reconnect wedged again
 * on the same offer. Live signature: every post-reconnect session died after ONE fetch round
 * ({@code p19 r1/s2 AWAIT}, resets after 30–190 s), no peer closure landed after ~08:27Z, votes
 * froze at 84 while every fresh announcing RB classified {@code no-closure}.
 *
 * <p>The fix bounds the STANDING connection's fetch replies (the WP9 targeted-fetch deadline): a
 * timed-out offer is skipped loudly and the notify loop continues to the next offer.
 */
final class Regression_wp15_unserved_closure_reply_wedges_follow {

  /** A connected loopback TCP mux pair (the Regression_126 pattern). */
  private static final class Muxes implements AutoCloseable {
    final Mux client;
    final Mux server;
    private final ServerSocket listener;
    private final Socket clientSocket;
    private final Socket serverSocket;

    Muxes() throws IOException {
      listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
      clientSocket = new Socket(listener.getInetAddress(), listener.getLocalPort());
      serverSocket = listener.accept();
      client =
          new Mux(new StreamBearer(clientSocket.getInputStream(), clientSocket.getOutputStream()));
      server =
          new Mux(new StreamBearer(serverSocket.getInputStream(), serverSocket.getOutputStream()));
      client.start();
      server.start();
    }

    @Override
    public void close() throws IOException {
      client.close();
      server.close();
      clientSocket.close();
      serverSocket.close();
      listener.close();
    }
  }

  /** A notify source that emits exactly the given notifications, then {@code Done}. */
  private static DemoLeiosNotifyServer.Source scripted(DemoLeiosNotify... notifications) {
    BlockingQueue<DemoLeiosNotify> queue = new LinkedBlockingQueue<>();
    for (DemoLeiosNotify n : notifications) {
      queue.add(n);
    }
    queue.add(new DemoLeiosNotify.Done());
    return queue::take;
  }

  private static List<byte[]> txs(int count, int tag) {
    List<byte[]> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      out.add(new byte[] {(byte) i, (byte) tag, 0x77});
    }
    return out;
  }

  private static DemoLeiosFetch.Block ebOver(List<byte[]> txs) {
    List<DemoLeiosFetch.TxRef> refs = new ArrayList<>(txs.size());
    for (byte[] tx : txs) {
      refs.add(new DemoLeiosFetch.TxRef(Blake2b.hash256(tx), tx.length));
    }
    return new DemoLeiosFetch.Block(refs);
  }

  @Test
  @Timeout(45)
  void unservedClosureReplyIsSkippedAndTheFollowContinues() throws Exception {
    // Offer A: the responder serves the BODY but never replies to its BlockTxsRequest (the live
    // wedge shape). Offer B: fully served. The loop must skip A after the bounded wait and still
    // complete B — before the fix it parked forever on A's first closure request.
    List<byte[]> bodiesA = txs(3, 0xA0);
    List<byte[]> bodiesB = txs(4, 0xB0);
    DemoLeiosFetch.Block ebA = ebOver(bodiesA);
    DemoLeiosFetch.Block ebB = ebOver(bodiesB);
    DemoPoint pointA = new DemoPoint(1_240_551, ebA.computeEbHash());
    DemoPoint pointB = new DemoPoint(1_240_622, ebB.computeEbHash());

    LeiosRelayStore consumer = new LeiosRelayStore();
    AtomicBoolean running = new AtomicBoolean(true);
    try (Muxes m = new Muxes()) {
      // The upstream fetch responder: bodies for both; closure replies ONLY for B — A's closure
      // request is silently skipped (#126 responder semantics for content it does not hold).
      Thread.ofVirtual()
          .start(
              () -> {
                MuxChannel ch = m.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID);
                try {
                  while (running.get()) {
                    switch (DemoLeiosFetch.decode(ch.receiveItem())) {
                      case DemoLeiosFetch.BlockRequest req ->
                          ch.send((req.point().equals(pointA) ? ebA : ebB).encode());
                      case DemoLeiosFetch.BlockTxsRequest req -> {
                        if (req.point().equals(pointB)) {
                          List<byte[]> selected = new ArrayList<>();
                          for (int idx : DemoLeiosFetch.selectedIndices(req.bitmaps())) {
                            selected.add(bodiesB.get(idx));
                          }
                          ch.send(
                              new DemoLeiosFetch.BlockTxs(req.point(), req.bitmaps(), selected)
                                  .encode());
                        }
                        // point A: NO reply — the exact live wedge.
                      }
                      default -> {}
                    }
                  }
                } catch (RuntimeException closed) {
                  // link torn down at test end
                }
              });
      Thread.ofVirtual()
          .start(
              () ->
                  new DemoLeiosNotifyServer(
                          m.server.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID),
                          scripted(
                              new DemoLeiosNotify.BlockOffer(pointA, ebA.totalTxBytes()),
                              new DemoLeiosNotify.BlockOffer(pointB, ebB.totalTxBytes())))
                      .serve(running::get));

      // A short reply deadline keeps the test fast; production uses the 10s targeted deadline.
      LeiosEbFollower.Stats stats =
          LeiosEbFollower.followInto(
              m.client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID),
              m.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
              consumer,
              4,
              300_000_000L);

      assertEquals(2, stats.ebsStored(), "both offered EB bodies stored");
      assertFalse(consumer.hasTxs(pointA), "A's closure was never served — skipped, not wedged");
      assertTrue(
          consumer.hasTxs(pointB),
          "the follow CONTINUED past the unserved closure and completed the next offer — the"
              + " pre-fix loop parked in AWAIT on A forever (live: votes froze at 84)");
      assertEquals(4, consumer.txsFor(1_240_622, pointB.ebHash()).orElseThrow().size());
    } finally {
      running.set(false);
    }
  }
}
