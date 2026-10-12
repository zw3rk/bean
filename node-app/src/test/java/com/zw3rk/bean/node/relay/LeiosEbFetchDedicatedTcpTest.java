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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.network.protocols.relay.NodeAppLoopbackBind;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * EB1 (#131): the <b>dedicated-connection EB fetch</b> ({@link LeiosEbFollower#follow}) that the
 * producer/follower opens to pull the live Leios EB layer — separate from the chain-sync link (the
 * relay withholds LeiosNotify on a chain-syncing connection; {@code testnet-wire.md}).
 *
 * <p>The inverse of {@link RelayLeiosTcpTest}: a listening demo relay ({@link RelayServer#leiosRelay}
 * over a {@link LeiosRelayStore}) holds one EB + its tx bodies; {@code follow} dials it on its own
 * thread, drains LeiosNotify(18)/LeiosFetch(19), hash-verifies, and deposits into a <em>client</em>
 * store. We assert that store fills — which is exactly what {@code EbFoldingBlockSink}'s {@code
 * txsForSlot} feeder reads to fold each RB's EB spends into the UTxO (the from-genesis EB-gap fix).
 */
final class LeiosEbFetchDedicatedTcpTest {

  private static final long MAGIC = 164; // Leios testnet magic

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  @Test
  @Timeout(30)
  void dedicatedFollowFetchesAndStoresTheEbLayer(@TempDir Path dir) throws Exception {
    // A relay holding one EB (2 tx refs) + the raw tx bodies — what a peer serves us. The refs
    // carry the REAL Blake2b-256 of each body (IOG's full-tx-hash convention): the follower
    // verifies-as-it-goes and (since the WP4 proactive closure pull) only a hash-verified closure
    // reaches the store — a fixture with fabricated hashes would (rightly) never complete.
    List<byte[]> txBodies = List.of(new byte[] {1, 2, 3}, new byte[] {4, 5});
    DemoLeiosFetch.Block eb =
        new DemoLeiosFetch.Block(
            List.of(
                new DemoLeiosFetch.TxRef(
                    com.zw3rk.bean.crypto.Blake2b.hash256(txBodies.get(0)), 3),
                new DemoLeiosFetch.TxRef(
                    com.zw3rk.bean.crypto.Blake2b.hash256(txBodies.get(1)), 2)));
    DemoPoint point = new DemoPoint(4242, eb.computeEbHash());

    LeiosRelayStore serverStore = new LeiosRelayStore();
    serverStore.putEb(point, eb); // → a BlockOffer for each subscriber
    serverStore.putTxs(point, txBodies); // → a BlockTxsOffer

    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2);
    LeiosRelayStore clientStore = new LeiosRelayStore(); // what the dedicated follow deposits into
    AtomicBoolean running = new AtomicBoolean(true);
    Thread follower = null;
    try (RelayServer relay =
        NodeAppLoopbackBind.relay(MAGIC, new ChainDbChainReader(chainDb)).leiosRelay(serverStore)) {
      relay.start();

      // The producer opens this on its own virtual thread (FullNodeMain), separate from chain-sync.
      follower =
          Thread.ofVirtual()
              .name("test-eb-follow")
              .start(
                  () ->
                      LeiosEbFollower.follow(
                          NodeAppLoopbackBind.host(),
                          relay.port(),
                          MAGIC,
                          clientStore,
                          running::get));

      // Poll until the dedicated follow has fetched + hash-verified + stored the EB AND its full
      // tx closure (the WP4 proactive pull lands them via putTxs), bounded by the @Timeout.
      for (int i = 0; i < 200 && !clientStore.hasTxs(point); i++) {
        Thread.sleep(50);
      }

      assertTrue(
          clientStore.block(point).isPresent(),
          "the dedicated follow fetched + stored the EB the relay served");
      assertArrayEquals(
          eb.computeEbHash(),
          clientStore.block(point).orElseThrow().computeEbHash(),
          "the stored EB is byte-exact (hash matches the offered point)");
      // EbFoldingBlockSink reads txsForSlot — the fetched EB's tx bodies must be resolvable by slot.
      assertEquals(
          2,
          clientStore.txsFor(point.slot(), point.ebHash()).map(List::size).orElse(0),
          "the EB's tx bodies are available for the fold, keyed by (slot, EB hash)");
    } finally {
      running.set(false);
      if (follower != null) {
        follower.interrupt();
      }
      chainDb.close();
    }
  }

  @Test
  @Timeout(30)
  void targetedFetchClosurePullsOneEbOnDemand(@TempDir Path dir) throws Exception {
    // WP9: the certification-gated fold's on-demand fetch — one short-lived connection pulls ONE
    // announced EB + its closure by point (announce slot + announced hash) and deposits at the
    // standard populate point, without any LeiosNotify offer traffic.
    List<byte[]> bodies = List.of(new byte[] {7, 7, 7}, new byte[] {8, 8});
    DemoLeiosFetch.Block eb =
        new DemoLeiosFetch.Block(
            List.of(
                new DemoLeiosFetch.TxRef(
                    com.zw3rk.bean.crypto.Blake2b.hash256(bodies.get(0)), 3),
                new DemoLeiosFetch.TxRef(
                    com.zw3rk.bean.crypto.Blake2b.hash256(bodies.get(1)), 2)));
    DemoPoint point = new DemoPoint(571_219, eb.computeEbHash());
    LeiosRelayStore serverStore = new LeiosRelayStore();
    serverStore.putEb(point, eb);
    serverStore.putTxs(point, bodies);

    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2);
    LeiosRelayStore clientStore = new LeiosRelayStore();
    try (RelayServer relay =
        NodeAppLoopbackBind.relay(MAGIC, new ChainDbChainReader(chainDb)).leiosRelay(serverStore)) {
      relay.start();

      assertTrue(
          LeiosEbFollower.fetchClosure(
              NodeAppLoopbackBind.host(), relay.port(), MAGIC, point, clientStore),
          "the targeted fetch pulls the EB + closure on demand");
      assertTrue(clientStore.hasTxs(point), "deposited at the standard populate point");
      assertArrayEquals(
          bodies.get(0), clientStore.txsFor(point.slot(), point.ebHash()).orElseThrow().get(0));

      // A point the peer does not serve fails CLEANLY (false — the caller banners + continues).
      DemoPoint unknown = new DemoPoint(999_999, h(9));
      assertTrue(
          !LeiosEbFollower.fetchClosure(
              NodeAppLoopbackBind.host(), relay.port(), MAGIC, unknown, clientStore),
          "an unserved EB fails the fetch without throwing");
    } finally {
      chainDb.close();
    }
  }
}
