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
    // A relay holding one EB (2 tx refs) + the raw tx bodies — what a peer serves us.
    DemoLeiosFetch.Block eb =
        new DemoLeiosFetch.Block(
            List.of(new DemoLeiosFetch.TxRef(h(1), 3), new DemoLeiosFetch.TxRef(h(2), 2)));
    DemoPoint point = new DemoPoint(4242, eb.computeEbHash());
    List<byte[]> txBodies = List.of(new byte[] {1, 2, 3}, new byte[] {4, 5});

    LeiosRelayStore serverStore = new LeiosRelayStore();
    serverStore.putEb(point, eb); // → a BlockOffer for each subscriber
    serverStore.putTxs(point, txBodies); // → a BlockTxsOffer

    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2);
    LeiosRelayStore clientStore = new LeiosRelayStore(); // what the dedicated follow deposits into
    AtomicBoolean running = new AtomicBoolean(true);
    Thread follower = null;
    try (RelayServer relay =
        new RelayServer(0, MAGIC, new ChainDbChainReader(chainDb)).leiosRelay(serverStore)) {
      relay.start();

      // The producer opens this on its own virtual thread (FullNodeMain), separate from chain-sync.
      follower =
          Thread.ofVirtual()
              .name("test-eb-follow")
              .start(
                  () ->
                      LeiosEbFollower.follow(
                          "localhost", relay.port(), MAGIC, clientStore, running::get));

      // Poll until the dedicated follow has fetched + hash-verified + stored the EB (bounded by the
      // @Timeout). followInto blocks on the relay's next notification after the two seeded offers.
      for (int i = 0; i < 200 && clientStore.block(point).isEmpty(); i++) {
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
          clientStore.txsForSlot(point.slot()).map(List::size).orElse(0),
          "the EB's tx bodies are available for the fold, keyed by slot");
    } finally {
      running.set(false);
      if (follower != null) {
        follower.interrupt();
      }
      chainDb.close();
    }
  }
}
