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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Wiring/acceptance test for package B: the {@link RelayServer} connect/disconnect callbacks the
 * {@link RelayService} configures must actually drive a {@link RelayPeerRegistry}, so a real
 * downstream peer pulling on the public fan-out port moves the external-peer count — the direct
 * measurement of #89 (is the relay carrying real external peers?). Loopback is non-{@code fdaa:},
 * so a localhost peer counts as external, exactly as a real pool would.
 */
final class RelayServiceHeartbeatTest {

  private static final long MAGIC = 2L; // Preview

  private static void await(BooleanSupplier condition, long timeoutMillis)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + " ms");
      }
      Thread.sleep(20);
    }
  }

  @Test
  @Timeout(30)
  void aRealExternalPeerPullingMovesTheRegistryAndHeartbeat(@TempDir Path dir) throws Exception {
    int kBlocks = 4;
    ChainDb upstreamDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    List<Blk> chain = RelayChainFixtures.chain(kBlocks);
    RelayChainFixtures.seed(upstreamDb, chain);
    try (RelayServer upstream = new RelayServer(0, MAGIC, new ChainDbChainReader(upstreamDb))) {
      upstream.start();
      RelayService.Config cfg =
          new RelayService.Config(
              MAGIC, "localhost", upstream.port(), 0, 1000, 1000, 0, 100, "mem", null);
      try (RelayService relay = new RelayService(cfg)) {
        relay.start();
        await(() -> relay.window().headerCount() == kBlocks, 20_000);
        assertEquals(
            0,
            relay.peerRegistry().snapshot().externalPeers(),
            "no external peers before any dial");

        // A real downstream peer connects to the RELAY's public fan-out port and pulls its chain.
        Mux peer = Mux.connectTcp("localhost", relay.listenPort(), 5_000);
        assertInstanceOf(
            HandshakeResult.Accepted.class,
            HandshakeClient.negotiate(peer.channel(MiniProtocolId.HANDSHAKE), MAGIC));
        ChainSyncClient chainSync = new ChainSyncClient(peer.channel(MiniProtocolId.CHAIN_SYNC));
        assertInstanceOf(
            ChainSyncMessage.IntersectFound.class, chainSync.findIntersect(List.of(Point.ORIGIN)));

        // The connect callback registered the loopback peer as ONE distinct external peer.
        await(() -> relay.peerRegistry().snapshot().externalPeers() == 1, 10_000);
        RelayHeartbeat.Sample sample = relay.heartbeatTick();
        assertEquals(1, sample.externalPeers(), "the heartbeat reports the external peer");
        assertEquals(0, sample.internalPeers(), "loopback is external, not a fly-6PN sibling");
        assertTrue(sample.activeConnections() >= 1);

        // On disconnect the count returns to zero (the disconnect callback unregistered it).
        peer.close();
        await(() -> relay.peerRegistry().snapshot().externalPeers() == 0, 10_000);
      }
    }
    upstreamDb.close();
  }

  @Test
  @Timeout(30)
  void anExternalPeerCaughtUpAtTheTipSurfacesInTheExtParkedGauge(@TempDir Path dir)
      throws Exception {
    int kBlocks = 3;
    ChainDb upstreamDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    List<Blk> chain = RelayChainFixtures.chain(kBlocks);
    RelayChainFixtures.seed(upstreamDb, chain);
    try (RelayServer upstream = new RelayServer(0, MAGIC, new ChainDbChainReader(upstreamDb))) {
      upstream.start();
      RelayService.Config cfg =
          new RelayService.Config(
              MAGIC, "localhost", upstream.port(), 0, 1000, 1000, 0, 100, "mem", null);
      try (RelayService relay = new RelayService(cfg)) {
        relay.start();
        await(() -> relay.window().headerCount() == kBlocks, 20_000);
        assertEquals(0, relay.peerRegistry().snapshot().externalParkedPeers(), "none parked yet");

        Mux peer = Mux.connectTcp("localhost", relay.listenPort(), 5_000);
        assertInstanceOf(
            HandshakeResult.Accepted.class,
            HandshakeClient.negotiate(peer.channel(MiniProtocolId.HANDSHAKE), MAGIC));
        ChainSyncClient chainSync = new ChainSyncClient(peer.channel(MiniProtocolId.CHAIN_SYNC));
        assertInstanceOf(
            ChainSyncMessage.IntersectFound.class, chainSync.findIntersect(List.of(Point.ORIGIN)));

        // Drain to our tip: the first requestNext is a RollBackward to the intersection, then one
        // RollForward per block.
        chainSync.requestNext(); // RollBackward → origin
        for (int i = 0; i < kBlocks; i++) {
          chainSync.requestNext(); // RollForward each block
        }
        // The next requestNext reaches the tip: the relay sends AwaitReply and parks, marking this
        // peer parked-at-tip. It blocks until the chain grows, so drive it on a background thread.
        Thread parkPoll = Thread.ofVirtual().start(chainSync::requestNext);
        try {
          await(() -> relay.peerRegistry().snapshot().externalParkedPeers() == 1, 10_000);
          RelayHeartbeat.Sample sample = relay.heartbeatTick();
          assertEquals(
              1,
              sample.externalParkedPeers(),
              "an external peer caught up + parked at the served tip is counted");
          assertTrue(sample.logLine().contains("ext-parked=1"));
        } finally {
          peer.close(); // unblocks the parked requestNext (onTipAvailable clears the mark)
          parkPoll.join(2_000);
        }
        // Once it disconnects, ext-parked returns to zero.
        await(() -> relay.peerRegistry().snapshot().externalParkedPeers() == 0, 10_000);
      }
    }
    upstreamDb.close();
  }
}
