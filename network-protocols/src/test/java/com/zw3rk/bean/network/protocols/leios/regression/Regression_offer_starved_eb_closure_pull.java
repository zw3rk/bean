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
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.Mux;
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (Musashi respin, WP4) — the <b>offer-driven follower starves when peers never offer
 * txs</b>. On w27+ a peer sends {@code MsgLeiosBlockTxsOffer} downstream ONLY once its own DB has
 * completed that EB's closure ({@code AcquiredEbTxs}, LeiosDemoTypes.hs:425-455) — on a degraded
 * net where nobody completes closures, the offer never arrives, so bean's old offer-driven EB
 * follower never fetched a single tx body: {@code eb-txs.dat} stayed 0 bytes, the EB closure never
 * held, and <b>votes cast stayed 0</b>. Consumers are expected to PULL missing txs proactively via
 * {@code MsgLeiosBlockTxsRequest} (LeiosFetch key 2, with MSB-first tx bitmaps) and ingest the
 * {@code MsgLeiosBlockTxs} reply.
 *
 * <p>Pins:
 *
 * <ul>
 *   <li>an EB learned from a bare {@code BlockOffer} (NO {@code BlockTxsOffer} ever) still
 *       completes its closure — hash-verified per tx and deposited at the same populate point
 *       ({@code LeiosRelayStore.putTxs} → the #193 persist observer + {@code txsForSlot}), across
 *       a MULTI-CHUNK (70-tx) bitmap;
 *   <li>a peer answering PARTIALLY is re-requested for the missing subset until complete (bounded
 *       retries — a wedged peer never wedges the connection);
 *   <li>an EB whose closure the store already holds is not re-requested.
 * </ul>
 */
final class Regression_offer_starved_eb_closure_pull {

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
      client = new Mux(new StreamBearer(clientSocket.getInputStream(), clientSocket.getOutputStream()));
      server = new Mux(new StreamBearer(serverSocket.getInputStream(), serverSocket.getOutputStream()));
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

  /** {@code count} distinct small txs + the EB referencing them by Blake2b-256 (full-tx hash). */
  private static List<byte[]> txs(int count) {
    List<byte[]> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      out.add(new byte[] {(byte) i, (byte) (i >>> 8), 0x77});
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
  void bareBlockOfferStillCompletesTheClosureAcrossTwoChunks() throws Exception {
    // 70 txs ⇒ a 2-chunk bitmap; the upstream HOLDS the closure but never offers it (the exact
    // degraded-net shape the live probe saw: BlockOffers, zero BlockTxsOffers).
    List<byte[]> bodies = txs(70);
    DemoLeiosFetch.Block eb = ebOver(bodies);
    DemoPoint point = new DemoPoint(4242, eb.computeEbHash());
    LeiosRelayStore upstream = new LeiosRelayStore();
    upstream.putEb(point, eb);
    upstream.putTxs(point, bodies);

    LeiosRelayStore consumer = new LeiosRelayStore();
    ConcurrentHashMap<Long, List<byte[]>> persisted = new ConcurrentHashMap<>();
    consumer.setEbTxObserver(
        (slot, ebHash, txs) -> persisted.put(slot, txs)); // #193 durable-persist populate point

    AtomicBoolean running = new AtomicBoolean(true);
    try (Muxes m = new Muxes()) {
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
                          scripted(new DemoLeiosNotify.BlockOffer(point, eb.totalTxBytes())))
                      .serve(running::get));

      LeiosEbFollower.Stats stats =
          LeiosEbFollower.followInto(
              m.client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID),
              m.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
              consumer,
              8);

      assertEquals(1, stats.ebsStored(), "the offered EB was fetched + stored");
      assertEquals(70, stats.verifiedTxs(), "every tx of the closure was pulled + hash-verified");
      assertTrue(consumer.hasTxs(point), "the closure completed WITHOUT any BlockTxsOffer");
      assertEquals(
          70,
          consumer.txsFor(4242, point.ebHash()).orElseThrow().size(),
          "the closure is at the fold/serve populate point in reference order");
      assertArrayEquals(
          bodies.get(69), consumer.txsFor(4242, point.ebHash()).orElseThrow().get(69));
      assertEquals(70, persisted.get(4242L).size(), "the #193 persist observer fired");
    } finally {
      running.set(false);
    }
  }

  @Test
  @Timeout(45)
  void partialRepliesAreReRequestedForTheMissingSubset() throws Exception {
    List<byte[]> bodies = txs(5);
    DemoLeiosFetch.Block eb = ebOver(bodies);
    DemoPoint point = new DemoPoint(7, eb.computeEbHash());
    LeiosRelayStore upstream = new LeiosRelayStore();
    upstream.putEb(point, eb);
    upstream.putTxs(point, bodies);

    // A flaky serve: the FIRST txs request is answered with only its first tx; later requests are
    // answered in full — the follower must re-request the missing subset, not give up or wedge.
    AtomicInteger txRequests = new AtomicInteger();
    DemoLeiosFetchServer.Store flaky =
        new DemoLeiosFetchServer.Store() {
          @Override
          public java.util.Optional<DemoLeiosFetch.Block> block(DemoPoint p) {
            return upstream.block(p);
          }

          @Override
          public List<byte[]> txs(DemoPoint p, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
            List<byte[]> full = upstream.txs(p, bitmaps);
            return txRequests.getAndIncrement() == 0 && full.size() > 1
                ? full.subList(0, 1)
                : full;
          }
        };

    LeiosRelayStore consumer = new LeiosRelayStore();
    AtomicBoolean running = new AtomicBoolean(true);
    try (Muxes m = new Muxes()) {
      Thread.ofVirtual()
          .start(
              () ->
                  new DemoLeiosFetchServer(
                          m.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID), flaky)
                      .serve(running::get));
      Thread.ofVirtual()
          .start(
              () ->
                  new DemoLeiosNotifyServer(
                          m.server.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID),
                          scripted(new DemoLeiosNotify.BlockOffer(point, eb.totalTxBytes())))
                      .serve(running::get));

      LeiosEbFollower.Stats stats =
          LeiosEbFollower.followInto(
              m.client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID),
              m.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
              consumer,
              8);

      assertEquals(5, stats.verifiedTxs(), "the missing subset was re-requested to completion");
      assertTrue(consumer.hasTxs(point));
      assertTrue(txRequests.get() >= 2, "a partial reply triggered a re-request");
    } finally {
      running.set(false);
    }
  }

  @Test
  @Timeout(45)
  void anAlreadyHeldClosureIsNotReRequested() throws Exception {
    List<byte[]> bodies = txs(2);
    DemoLeiosFetch.Block eb = ebOver(bodies);
    DemoPoint point = new DemoPoint(11, eb.computeEbHash());
    LeiosRelayStore upstream = new LeiosRelayStore();
    upstream.putEb(point, eb);
    upstream.putTxs(point, bodies);

    // The consumer ALREADY holds the closure (e.g. a reconnect re-offer).
    LeiosRelayStore consumer = new LeiosRelayStore();
    consumer.putEb(point, eb);
    consumer.putTxs(point, bodies);

    AtomicInteger txRequests = new AtomicInteger();
    DemoLeiosFetchServer.Store counting =
        new DemoLeiosFetchServer.Store() {
          @Override
          public java.util.Optional<DemoLeiosFetch.Block> block(DemoPoint p) {
            return upstream.block(p);
          }

          @Override
          public List<byte[]> txs(DemoPoint p, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
            txRequests.incrementAndGet();
            return upstream.txs(p, bitmaps);
          }
        };

    AtomicBoolean running = new AtomicBoolean(true);
    try (Muxes m = new Muxes()) {
      Thread.ofVirtual()
          .start(
              () ->
                  new DemoLeiosFetchServer(
                          m.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID), counting)
                      .serve(running::get));
      Thread.ofVirtual()
          .start(
              () ->
                  new DemoLeiosNotifyServer(
                          m.server.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID),
                          scripted(new DemoLeiosNotify.BlockOffer(point, eb.totalTxBytes())))
                      .serve(running::get));

      LeiosEbFollower.followInto(
          m.client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID),
          m.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
          consumer,
          8);

      assertEquals(0, txRequests.get(), "a held closure is never re-pulled");
    } finally {
      running.set(false);
    }
  }
}
