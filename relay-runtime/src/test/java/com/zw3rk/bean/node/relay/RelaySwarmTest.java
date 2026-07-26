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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * End-to-end test of the hot-window swarm (#32) with two real machines: an ingress (machine A)
 * holding full blocks, and a swarm follower (machine B) that <b>hot-window-follows</b> A. The
 * recent chain is well within {@link RelaySwarm#HOT_WINDOW_BLOCKS}, so B BlockFetches every block's
 * FULL body during the follow and <b>holds it for re-serving</b> — no slow per-consumer on-demand
 * pull. windowB has <b>no</b> on-demand fetcher, so a body it serves can ONLY have come from the
 * hot-window follow's cache — exactly the property #32 adds over the old header-only swarm. (The
 * cold-tail header-only + lazy-pull behaviour beyond the hot window is unit-tested by {@code
 * RelayFollowerTest.syncIntoCarriesRecentBodiesAndKeepsTheColdTailHeaderOnly}.)
 */
final class RelaySwarmTest {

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
  @Timeout(40)
  void aSwarmMachineHotWindowFollowsAPeerAndHoldsFullBodiesForRecentBlocks() throws Exception {
    int k = 6;
    List<Blk> chain = RelayChainFixtures.chain(k);

    // Machine A (ingress): full blocks (header + body), served by its relay fan-out listener.
    WindowedChainReader windowA = new WindowedChainReader(1000, 1000);
    for (Blk b : chain) {
      assertTrue(windowA.addBlock(b.followBlock()), "seed A");
    }
    AtomicBoolean running = new AtomicBoolean(true);
    try (RelayServer relayA = new RelayServer(0, MAGIC, windowA)) {
      relayA.start();
      int aPort = relayA.port();

      // Machine B (swarm follower): discovers A as its only peer and hot-window-follows it. All k
      // blocks are within the hot window, so B BlockFetches their FULL bodies during the follow.
      // windowB has NO on-demand fetcher — so any body it serves must be a held (cached) one.
      SwarmPeers peersB = new SwarmPeers("app.internal", Set.of(), name -> List.of("localhost"));
      WindowedChainReader windowB = new WindowedChainReader(1000, 1000); // no refetch hook
      RelaySwarm swarmB = new RelaySwarm(peersB, aPort, MAGIC, windowB, running::get);
      swarmB.start();

      // B follows A — the recent chain arrives with bodies (BlockFetched during the follow).
      await(() -> windowB.headerCount() == k, 25_000);

      // Every recent block's body is HELD by B, byte-for-byte — served from cache, not pulled on
      // demand (windowB has no fetcher, so an absent body would surface as an empty Optional).
      for (Blk b : chain) {
        assertArrayEquals(
            windowA.block(b.point()).orElseThrow(),
            windowB.block(b.point()).orElseThrow(),
            "B holds the recent body (hot-window full fetch), byte-for-byte: block " + b.blockNo());
      }

      running.set(false);
      swarmB.close();
      windowB.close();
    }
  }
}
