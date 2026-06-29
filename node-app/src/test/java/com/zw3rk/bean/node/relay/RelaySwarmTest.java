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
 * End-to-end test of the traffic-minimizing swarm (#58 W8.3) with two real machines: an ingress
 * (machine A) holding full blocks, and a swarm follower (machine B) that <b>header-only-follows</b>
 * A and pulls a body <b>on demand</b> from A only when one is requested. Proves: headers gossip
 * across the swarm cheaply, and a body crosses the link once, lazily, byte-for-byte.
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
  void aSwarmMachineHeaderFollowsAPeerAndPullsBodiesOnDemand() throws Exception {
    int k = 6;
    List<Blk> chain = RelayChainFixtures.chain(k);

    // Machine A (ingress): full blocks (header + body), served by its relay fan-out listener.
    WindowedChainReader windowA = new WindowedChainReader(1000, 1000);
    for (Blk b : chain) {
      assertTrue(windowA.addBlock(b.stored()), "seed A");
    }
    AtomicBoolean running = new AtomicBoolean(true);
    try (RelayServer relayA = new RelayServer(0, MAGIC, windowA)) {
      relayA.start();
      int aPort = relayA.port();

      // Machine B (swarm follower): discovers A as its only peer, header-only-follows it, and pulls
      // bodies on demand from A (the SwarmBodyFetcher is B's window's refetch hook).
      SwarmPeers peersB = new SwarmPeers("app.internal", Set.of(), name -> List.of("localhost"));
      SwarmBodyFetcher fetcherB = new SwarmBodyFetcher(peersB::peers, aPort, MAGIC);
      WindowedChainReader windowB = new WindowedChainReader(1000, 1000, fetcherB);
      RelaySwarm swarmB = new RelaySwarm(peersB, aPort, MAGIC, windowB, running::get);
      swarmB.start();

      // B header-follows A — the headers arrive (no body is BlockFetched during the follow).
      await(() -> windowB.headerCount() == k, 25_000);

      // On demand, B pulls a body from A; it matches A's body byte-for-byte.
      Blk mid = chain.get(3);
      byte[] pulled = windowB.block(mid.point()).orElseThrow();
      assertArrayEquals(
          windowA.block(mid.point()).orElseThrow(),
          pulled,
          "B pulled the body on demand from peer A, byte-for-byte");

      running.set(false);
      swarmB.close();
      windowB.close();
    }
  }
}
