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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.node.relay.RelayChainFixtures;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import com.zw3rk.bean.node.relay.RelayFollower;
import com.zw3rk.bean.node.relay.WindowedChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (#32): a non-ingress relay served peers only <b>headers</b> for recent blocks and
 * pulled the bodies <b>slowly on-demand</b> — so a downstream peer waited a full extra round-trip
 * for every body, the relay's governor {@code fetchynessBlocks} stayed low, and the relay was
 * churned out of peers' selections.
 *
 * <p><b>Fix.</b> The follow now runs a <b>hot window</b>: the recent chain is BlockFetched in FULL
 * during the follow, so the relay <b>holds and re-serves those bodies from cache</b> with no extra
 * per-consumer round-trip (older blocks beyond the hot window stay cheap header-only gossip with a
 * lazy on-demand pull).
 *
 * <p>This drives the production {@link RelayFollower#follow} loop against a genesis-holding
 * upstream into a window with <b>no on-demand body fetcher</b>. A body the relay can serve from
 * that window therefore <em>must</em> have been held by the follow (a header-only entry would
 * surface as an empty {@code Optional}, the slow path #32 removes). Asserting every recent body is
 * present, byte-for-byte, captures the "hold and serve full bodies for recent blocks" guarantee
 * end-to-end.
 *
 * <p>The hot/cold routing cutoff is unit-tested in {@code
 * RelayFollowerTest.syncIntoCarriesRecentBodiesAndKeepsTheColdTailHeaderOnly}, and the swarm wiring
 * in {@code RelaySwarmTest} — both in the relay package, which can drive the package-private
 * hot-window {@code syncInto}/{@code RelaySwarm} directly.
 */
final class Regression_32_relay_hot_window_serves_recent_bodies {

  private static final long MAGIC = 2L; // Preview

  private static void await(BooleanSupplier cond, long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + " ms");
      }
      Thread.sleep(20);
    }
  }

  @Test
  @Timeout(30)
  void aFollowingRelayHoldsAndServesRecentBlockBodiesFromCache(@TempDir Path dir) throws Exception {
    ChainDb upstreamDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    List<Blk> chain = RelayChainFixtures.chain(6); // 0..5, all within the hot window
    RelayChainFixtures.seed(upstreamDb, chain);

    try (RelayServer upstream = new RelayServer(0, MAGIC, new ChainDbChainReader(upstreamDb))) {
      upstream.start();
      // No on-demand fetcher: a body this window can serve was HELD by the follow, not lazily
      // pulled.
      WindowedChainReader window = new WindowedChainReader(100, 100);
      AtomicBoolean running = new AtomicBoolean(true);
      Thread follower =
          Thread.ofVirtual()
              .name("reg32-relay-follow")
              .start(
                  () ->
                      RelayFollower.follow(
                          "localhost", upstream.port(), MAGIC, window, running::get, 200));

      await(() -> window.headerCount() == chain.size(), 20_000);

      // Every recent block's body is held and servable from the relay's own window — byte-for-byte,
      // with no on-demand pull (the window has no fetcher, so an absent body would be an empty
      // Optional and orElseThrow would fail).
      for (Blk b : chain) {
        assertArrayEquals(
            b.body(),
            window.block(b.point()).orElseThrow(),
            "the relay holds the recent body for re-serving: block " + b.blockNo());
      }

      running.set(false);
      follower.interrupt();
      follower.join(3_000);
    }
    upstreamDb.close();
  }
}
