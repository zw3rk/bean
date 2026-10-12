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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.relay.NodeAppLoopbackBind;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.ConsumerRegistry;
import com.zw3rk.bean.node.ConsumerTrackingChainReader;
import com.zw3rk.bean.node.DiffusionObserver;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.net.Socket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * End-to-end consumer observability (#48): a peer connects to our {@link RelayServer} over real
 * loopback TCP, catches up to our tip and parks, then disconnects. The {@link ConsumerRegistry}
 * (driven via the per-connection {@link ConsumerTrackingChainReader}) must show the consumer
 * appear, record its RequestNext cadence and blocks served, mark it parked-at-tip once caught up,
 * then drop it on disconnect — all keyed by the connection id, the only thing that distinguishes
 * our tunnelled peers (everything arrives as 127.0.0.1).
 */
final class ConsumerObservabilityTcpTest {

  private static final long MAGIC = 2; // Preview

  private static byte[] hash(int i) {
    byte[] h = new byte[32];
    h[31] = (byte) i;
    return h;
  }

  private static byte[] header(int i) {
    return new CborWriter().writeBytes(("hdr" + i).getBytes()).toByteArray();
  }

  private static Point point(int i) {
    return Point.at(100L * i, hash(i));
  }

  private static void awaitTrue(java.util.function.BooleanSupplier cond)
      throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (!cond.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
  }

  @Test
  @Timeout(30)
  void consumerAppearsParksAtTipAndDropsOnDisconnect(@TempDir Path dir)
      throws IOException, InterruptedException {
    int n = 3;
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2);
    for (int i = 0; i < n; i++) {
      byte[] prev = i == 0 ? new byte[0] : hash(i - 1);
      chainDb.addBlock(
          new ChainDb.Block(i, 100L * i, hash(i), prev, header(i), new byte[] {(byte) i}));
    }

    ConsumerRegistry registry = new ConsumerRegistry();
    // The relay registers/unregisters each connection by its session id and wraps the reader so the
    // per-connection activity (RequestNext / park / served) flows into the registry.
    try (RelayServer relay =
        NodeAppLoopbackBind.relay(
            MAGIC,
            new ChainDbChainReader(chainDb),
            null,
            (base, peer) ->
                new ConsumerTrackingChainReader(
                    new LoggingChainReader(base, peer, DiffusionObserver.NOOP), peer, registry),
            registry::register,
            registry::unregister)) {
      relay.start();

      try (Socket socket = new Socket()) {
        socket.connect(NodeAppLoopbackBind.address(relay.port()), 5000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        HandshakeResult handshake =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC);
        assertInstanceOf(HandshakeResult.Accepted.class, handshake);

        // The connection is now registered as a consumer.
        awaitTrue(() -> registry.size() == 1);
        assertEquals(1, registry.size(), "the connected peer is a tracked consumer");

        ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
        assertInstanceOf(
            ChainSyncMessage.IntersectFound.class, chainSync.findIntersect(List.of(Point.ORIGIN)));
        assertInstanceOf(ChainSyncMessage.RollBackward.class, chainSync.requestNext());
        for (int i = 0; i < n; i++) {
          assertInstanceOf(ChainSyncMessage.RollForward.class, chainSync.requestNext());
        }
        // One more RequestNext: the peer is now caught up to our tip, so the server sends
        // AwaitReply
        // and parks — the consumer should show parked-at-tip. Fire it without waiting (the final
        // Roll* would only follow once our chain grows); we just observe the registry flip parked.
        chainSync.sendRequestNext();
        awaitTrue(() -> registry.parkedAtTipCount() == 1);
        assertEquals(1, registry.parkedAtTipCount(), "a caught-up consumer is parked at our tip");

        ConsumerRegistry.ConsumerSnapshot s = registry.snapshot().get(0);
        assertTrue(s.requestNextCount() >= n + 1, "RequestNext cadence recorded");
        assertTrue(s.id().startsWith("inbound:"), "keyed by the connection id, not the IP");

        mux.close();
      }

      // On disconnect the consumer is unregistered.
      awaitTrue(() -> registry.size() == 0);
      assertEquals(0, registry.size(), "the consumer is dropped when the connection closes");
    }
  }
}
