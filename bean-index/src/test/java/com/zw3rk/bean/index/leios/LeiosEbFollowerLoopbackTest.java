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
package com.zw3rk.bean.index.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetchServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The bean-index {@link LeiosEbFollower} against an in-process Leios relay over a <b>loopback</b>
 * mux (plan §5 B.6) — no live network. It mirrors {@code
 * network-protocols/.../leios/DemoLeiosRelayLoopbackTest}: the demo-wire responders ({@link
 * DemoLeiosFetchServer} on mux 19, {@link DemoLeiosNotifyServer} on mux 18) serve a held EB + its
 * transactions + a committee vote to the bean-index follower, which feeds them into a {@link
 * LeiosEbIndex}. Asserting the index's final state proves the follower → {@link LeiosEbSink} →
 * index path end to end without a relay.
 *
 * <p>The {@code LoopbackMuxes} helper lives in {@code network-protocols} test sources (off this
 * module's classpath), so this test stands up the same socket-pair {@link Mux} bearer inline.
 */
final class LeiosEbFollowerLoopbackTest {

  /**
   * A connected pair of {@link Mux}es over a loopback TCP socket pair (kernel-buffered, clean EOF).
   */
  private static final class Loopback implements AutoCloseable {
    final Mux client;
    final Mux server;
    private final ServerSocket listener;
    private final Socket clientSocket;
    private final Socket serverSocket;

    Loopback() throws IOException {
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
  void followerFeedsTheIndexFromALoopbackRelay() throws Exception {
    // The EB the relay holds: 3 tx references + their raw bodies, addressed by its real ebHash.
    DemoLeiosFetch.Block eb =
        new DemoLeiosFetch.Block(
            List.of(
                new DemoLeiosFetch.TxRef(h(1), 3),
                new DemoLeiosFetch.TxRef(h(2), 2),
                new DemoLeiosFetch.TxRef(h(3), 4)));
    DemoPoint point = new DemoPoint(4242, eb.computeEbHash());
    List<byte[]> txBodies =
        List.of(new byte[] {1, 2, 3}, new byte[] {4, 5}, new byte[] {6, 7, 8, 9});

    // The relay's store-and-forward state: an EB (→ BlockOffer), its txs (→ BlockTxsOffer).
    LeiosRelayStore relay = new LeiosRelayStore();
    relay.putEb(point, eb);
    relay.putTxs(point, txBodies);

    LeiosEbIndex index = new LeiosEbIndex(LeiosEbIndex.UNBOUNDED);
    AtomicBoolean running = new AtomicBoolean(true);

    try (Loopback loop = new Loopback();
        LeiosEbFollower follower =
            new LeiosEbFollower("loopback", 0, DemoLeiosNotify.MINI_PROTOCOL_ID, index)) {
      MuxChannel fetchResponder = loop.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID);
      MuxChannel notifyResponder = loop.server.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID);

      // Subscribe (seeded with offers for the held EB) before broadcasting the vote, so the vote
      // arrives after the seeded BlockOffer + BlockTxsOffer — 3 notifications in total.
      DemoLeiosNotifyServer.Source notifySource = relay.notificationSource();
      relay.putVotes(List.of(new DemoLeiosNotify.Vote(4242, point.ebHash(), 7, new byte[48])));
      Thread.ofVirtual()
          .start(() -> new DemoLeiosFetchServer(fetchResponder, relay).serve(running::get));
      Thread.ofVirtual()
          .start(
              () -> new DemoLeiosNotifyServer(notifyResponder, notifySource).serve(running::get));

      // Drive the real bean-index follower path against the loopback relay: 3 notifications
      // (BlockOffer, BlockTxsOffer, Votes) → it stores + re-broadcasts each, then forwards exactly
      // 3 into the sink (one putEb, one putTxs, one putVotes).
      var stats = follower.drainBatch(loop.client, 3, 3);

      // The EB body is fetched + hash-verified against its offered point before being stored (the
      // fixture's tx references are synthetic placeholders, so per-tx verification — separate from
      // this assertion — is exercised by the network-protocols driver tests, not here).
      assertEquals(1, stats.ebsStored(), "the EB was fetched + hash-verified + stored");
    } finally {
      running.set(false);
    }

    // ---- the index ended up populated via the follower → sink path ----
    assertEquals(1, index.ebCount());
    assertEquals(1, index.endorserBlocksAt(4242).size());
    EbRecord rec = index.endorserBlocksAt(4242).get(0);
    assertEquals(3, rec.refCount());
    assertEquals(3, index.ebTxRefs(point.ebHash()).orElseThrow().size());
    // The vote was forwarded and deduped under the EB hash.
    assertEquals(1, index.votesFor(point.ebHash()).size());
    assertEquals(7, index.votesFor(point.ebHash()).get(0).voterId());
    // The synthetic tx bodies hash-verify but do not decode as Conway → 0/3.
    LeiosEbIndex.DecodeRate rate = index.decodeRate(point.ebHash()).orElseThrow();
    assertEquals(0, rate.decodedTxs());
    assertEquals(3, rate.totalTxs());
    assertTrue(index.voterParticipation(0, 10_000).containsKey(7), "voter 7 participated");
  }
}
