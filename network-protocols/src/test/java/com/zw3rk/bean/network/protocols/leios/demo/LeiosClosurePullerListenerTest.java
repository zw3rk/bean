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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The {@link LeiosClosurePuller.AcquisitionListener} observability seam — per-EB vote accounting
 * needs to know <b>which path acquired each closure and when</b> (the vote-ledger deliverable):
 * {@code OFFER} (standing-link pull after the peer's {@code BlockTxsOffer}), {@code LADDER_n}
 * (throwaway-connection rung {@code n} succeeded), or a ladder give-up ({@code ladderExhausted} —
 * the {@code NO_CLOSURE_LADDER_EXHAUSTED} miss reason). Pure accounting: the listener must never
 * change the acquisition schedule pinned by {@link LeiosClosurePullerTest}.
 */
final class LeiosClosurePullerListenerTest {

  private static DemoPoint point(int seed) {
    byte[] h = new byte[32];
    for (int i = 0; i < 32; i++) {
      h[i] = (byte) (seed + i);
    }
    return new DemoPoint(1000 + seed, h);
  }

  private static DemoLeiosFetch.Block ebOver(List<byte[]> bodies) {
    return new DemoLeiosFetch.Block(
        bodies.stream().map(b -> new DemoLeiosFetch.TxRef(Blake2b.hash256(b), b.length)).toList());
  }

  private static LeiosRelayStore storeWithBody(DemoPoint p, List<byte[]> bodies) {
    LeiosRelayStore store = new LeiosRelayStore();
    store.putEb(p, ebOver(bodies));
    return store;
  }

  private static void poll(java.util.function.BooleanSupplier done) throws InterruptedException {
    for (int i = 0; i < 400 && !done.getAsBoolean(); i++) {
      Thread.sleep(25);
    }
    assertTrue(done.getAsBoolean(), "condition not reached within the poll budget");
  }

  /** Records every listener event, in order. */
  private static final class RecordingListener
      implements LeiosClosurePuller.AcquisitionListener {
    final List<String> events = new CopyOnWriteArrayList<>();

    @Override
    public void closureAcquired(DemoPoint point, String path) {
      events.add("acquired:" + point.slot() + ":" + path);
    }

    @Override
    public void ladderExhausted(DemoPoint point) {
      events.add("exhausted:" + point.slot());
    }
  }

  @Test
  @Timeout(30)
  void ladderRungSuccessReportsLadderPathWithRungIndex() throws Exception {
    DemoPoint p = point(1);
    LeiosRelayStore store = storeWithBody(p, List.of(new byte[] {1}));
    RecordingListener listener = new RecordingListener();
    AtomicInteger dials = new AtomicInteger();
    try (LeiosClosurePuller puller =
        new LeiosClosurePuller(
            (pt, t) -> dials.incrementAndGet() >= 3, // rungs 0 and 1 fail; rung 2 succeeds
            store,
            () -> true,
            0, // no defer — the ladder engages immediately
            new long[] {0, 20, 40, 60},
            2)) {
      puller.setListener(listener);
      puller.ebOffered(p);
      poll(() -> !listener.events.isEmpty());
    }
    assertEquals(List.of("acquired:1001:LADDER_2"), listener.events);
  }

  @Test
  @Timeout(30)
  void exhaustedLadderReportsGiveUpOnce() throws Exception {
    DemoPoint p = point(2);
    LeiosRelayStore store = storeWithBody(p, List.of(new byte[] {2}));
    RecordingListener listener = new RecordingListener();
    try (LeiosClosurePuller puller =
        new LeiosClosurePuller(
            (pt, t) -> false, // every rung fails — the closure never lands
            store,
            () -> true,
            0,
            new long[] {0, 20, 40},
            2)) {
      puller.setListener(listener);
      puller.ebOffered(p);
      poll(() -> !listener.events.isEmpty());
    }
    assertEquals(List.of("exhausted:1002"), listener.events);
  }

  @Test
  @Timeout(30)
  void offerStandDownReportsNothingFromThePuller() throws Exception {
    // A BlockTxsOffer within the defer stands the ladder down; the standing-link pull that follows
    // is the FOLLOWER's to report (the OFFER path below) — the puller must stay silent.
    DemoPoint p = point(3);
    LeiosRelayStore store = storeWithBody(p, List.of(new byte[] {3}));
    RecordingListener listener = new RecordingListener();
    try (LeiosClosurePuller puller =
        new LeiosClosurePuller((pt, t) -> true, store, () -> true, 5_000, new long[] {0}, 2)) {
      puller.setListener(listener);
      puller.ebOffered(p);
      poll(() -> puller.pendingCount() == 1);
      puller.closureOffered(p); // the stand-down
      poll(() -> puller.pendingCount() == 0);
      Thread.sleep(100); // any (wrong) report would land by now
    }
    assertEquals(List.of(), listener.events, "the stand-down is not an acquisition event");
  }

  // ---------------------------------------------------------------------------------------------
  // The OFFER path — a standing-link on-offer pull that completes the closure reports OFFER
  // through the puller's listener (the follower's report; loopback wire, Regression_126 pattern).
  // ---------------------------------------------------------------------------------------------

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

  @Test
  @Timeout(45)
  void standingOnOfferPullReportsOfferPath() throws Exception {
    List<byte[]> bodies = List.of(new byte[] {1, 2, 3}, new byte[] {4, 5, 6});
    DemoLeiosFetch.Block eb = ebOver(bodies);
    DemoPoint p = new DemoPoint(4711, eb.computeEbHash());
    LeiosRelayStore upstream = new LeiosRelayStore();
    upstream.putEb(p, eb);
    upstream.putTxs(p, bodies);

    LeiosRelayStore consumer = new LeiosRelayStore();
    RecordingListener listener = new RecordingListener();
    AtomicBoolean running = new AtomicBoolean(true);
    try (Muxes m = new Muxes();
        LeiosClosurePuller puller =
            new LeiosClosurePuller((pt, t) -> false, consumer, running::get)) {
      puller.setListener(listener);
      Thread.ofVirtual()
          .start(
              () ->
                  new DemoLeiosFetchServer(
                          m.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID), upstream)
                      .serve(running::get));
      Thread.ofVirtual()
          .start(
              () ->
                  new DemoLeiosNotifyServer(
                          m.server.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID),
                          scripted(new DemoLeiosNotify.BlockTxsOffer(p)))
                      .serve(running::get));

      LeiosEbFollower.followInto(
          m.client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID),
          m.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
          consumer,
          8,
          10_000_000_000L,
          puller);

      assertTrue(consumer.hasTxs(p), "the on-offer standing pull completed the closure");
      assertEquals(List.of("acquired:4711:OFFER"), listener.events);
    } finally {
      running.set(false);
    }
  }
}
