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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetchServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression for #126 — a missing EB body on the demo Leios wire ({@code --leios-wire demo}) must
 * NEVER take down a serve/follow thread with an uncaught {@code IllegalStateException("no EB body
 * for ...")}. On the live pv-12 node this killed the per-peer {@code serve-leios-fetch} responder
 * ({@link DemoLeiosFetchServer#serve}), degrading the follow-adjacent relay so the node lagged the
 * tip, forged stale, and orphaned.
 *
 * <p>Two guarantees:
 *
 * <ul>
 *   <li><b>Resilience</b> ({@link #serveSurvivesAMissingEbBodyAndStillServesAHeldEb}): the EB-fetch
 *       responder skips a point whose body it does not hold (logs a WARN) and stays alive to serve
 *       the next request — the base-chain follow keeps running.
 *   <li><b>Fetch-before-fold</b> ({@link #followingABlockTxsOfferRetainsTheEbBodyForServeAndFold}):
 *       a follower that fetches an EB body to size a {@code BlockTxsOffer} <em>retains</em> that
 *       body, so the relay store is self-consistent — a downstream fetch (or the {@code
 *       EbFoldingBlockSink} fold via {@code txsForSlot}) never references a point whose body was
 *       never stored, which is what produced the missing-body request in the first place.
 * </ul>
 */
final class Regression_126_leios_eb_body_missing_serve {

  /** A connected loopback TCP mux pair (self-contained; see {@code leios.LoopbackMuxes}). */
  private static final class Muxes implements AutoCloseable {
    final Mux client;
    final Mux server;
    private final ServerSocket listener;
    private final Socket clientSocket;
    private final Socket serverSocket;

    Muxes() throws IOException {
      listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
      clientSocket = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
      serverSocket = listener.accept();
      clientSocket.setTcpNoDelay(true);
      serverSocket.setTcpNoDelay(true);
      client =
          new Mux(new StreamBearer(clientSocket.getInputStream(), clientSocket.getOutputStream()));
      server =
          new Mux(new StreamBearer(serverSocket.getInputStream(), serverSocket.getOutputStream()));
      client.start();
      server.start();
    }

    @Override
    public void close() {
      client.close();
      server.close();
      closeQuietly(clientSocket);
      closeQuietly(serverSocket);
      closeQuietly(listener);
    }

    private static void closeQuietly(java.io.Closeable c) {
      try {
        c.close();
      } catch (IOException ignored) {
        // best-effort teardown
      }
    }
  }

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  @Test
  @Timeout(30)
  void serveSurvivesAMissingEbBodyAndStillServesAHeldEb() throws Exception {
    // The relay holds one EB body; a second point (the shape that crashed the live node at slot
    // 3106011) is announced/requested but its body was never retained.
    DemoLeiosFetch.Block heldEb =
        new DemoLeiosFetch.Block(
            List.of(new DemoLeiosFetch.TxRef(h(1), 3), new DemoLeiosFetch.TxRef(h(2), 2)));
    DemoPoint held = new DemoPoint(3106010L, heldEb.computeEbHash());
    DemoPoint missing = new DemoPoint(3106011L, h(0x78)); // no body held for this one

    LeiosRelayStore store = new LeiosRelayStore();
    store.putEb(held, heldEb); // only `held` has a body

    AtomicBoolean running = new AtomicBoolean(true);
    ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
    try (Muxes muxes = new Muxes()) {
      MuxChannel fetchResponder = muxes.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID);
      Thread serveThread =
          Thread.ofVirtual()
              .start(() -> new DemoLeiosFetchServer(fetchResponder, store).serve(running::get));

      MuxChannel fetch = muxes.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID);
      // Request the MISSING body first (the live crash), then a HELD body. The server must skip the
      // missing one (WARN) and go on to serve the held one — its single reply.
      Future<DemoLeiosFetch> reply =
          exec.submit(
              () -> {
                fetch.send(new DemoLeiosFetch.BlockRequest(missing).encode());
                fetch.send(new DemoLeiosFetch.BlockRequest(held).encode());
                return DemoLeiosFetch.decode(fetch.receiveItem());
              });

      // Pre-fix: the serve thread threw on `missing` and DIED, so `held` was never answered and
      // this
      // times out. Post-fix: it skipped `missing` and served `held`.
      DemoLeiosFetch got = reply.get(10, TimeUnit.SECONDS);
      DemoLeiosFetch.Block block =
          assertInstanceOf(DemoLeiosFetch.Block.class, got, "the held EB was served after a miss");
      assertArrayEquals(held.ebHash(), block.computeEbHash());
      assertTrue(serveThread.isAlive(), "the serve thread survived the missing-body request");
    } finally {
      running.set(false);
      exec.shutdownNow();
    }
  }

  @Test
  @Timeout(30)
  void followingABlockTxsOfferRetainsTheEbBodyForServeAndFold() throws Exception {
    byte[] tx0 = {10, 11, 12};
    DemoLeiosFetch.Block eb =
        new DemoLeiosFetch.Block(
            List.of(new DemoLeiosFetch.TxRef(Blake2b.hash256(tx0), tx0.length)));
    DemoPoint point = new DemoPoint(3106011L, eb.computeEbHash());

    // Upstream holds the EB + its tx, but offers ONLY a BlockTxsOffer (no preceding BlockOffer) —
    // the exact shape that left bean's store with txs but no retained body.
    LeiosRelayStore upstream = new LeiosRelayStore();
    upstream.putEb(point, eb);
    upstream.putTxs(point, List.of(tx0));
    BlockingQueue<DemoLeiosNotify> offers = new LinkedBlockingQueue<>();
    offers.add(new DemoLeiosNotify.BlockTxsOffer(point));
    DemoLeiosNotifyServer.Source txsOnly = offers::take; // blocks after the single offer

    LeiosRelayStore downstream = new LeiosRelayStore();
    AtomicBoolean running = new AtomicBoolean(true);
    try (Muxes muxes = new Muxes()) {
      Thread.ofVirtual()
          .start(
              () ->
                  new DemoLeiosFetchServer(
                          muxes.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID), upstream)
                      .serve(running::get));
      Thread.ofVirtual()
          .start(
              () ->
                  new DemoLeiosNotifyServer(
                          muxes.server.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID), txsOnly)
                      .serve(running::get));

      LeiosEbFollower.followInto(
          muxes.client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID),
          muxes.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
          downstream,
          1);

      // Fetch-before-fold: the body fetched to size the txs must be retained, so a downstream fetch
      // (or the EbFoldingBlockSink fold) resolves it and no "no EB body" request can ever arise.
      assertTrue(
          downstream.block(point).isPresent(),
          "the EB body fetched for a BlockTxsOffer must be retained in the store");
      assertTrue(
          downstream.txsFor(point.slot(), point.ebHash()).isPresent(),
          "the EB txs are available to fold by (slot, EB hash) at RB adoption");
    } finally {
      running.set(false);
    }
  }
}
