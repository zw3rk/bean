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

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression: a relay's ChainSync server must wind down promptly when its store / the relay is
 * closed — it must not pin a virtual-thread carrier with a CPU-bound busy-spin.
 *
 * <p><b>The bug.</b> {@code ChainDbChainReader.awaitNextHeader} holds a ChainSync reply open at the
 * tip by parking in {@code ChainDb.awaitTipChange}. That wait <em>short-circuits</em> once the
 * store is closed (it returns immediately instead of parking). The reader looped back into it
 * without noticing the close, so a closed-store reader stopped parking and started
 * <b>busy-spinning</b> — and {@code RelayServer.close()} closed only the listen socket, never the
 * active connection muxes, so the responder's {@code while (channel.isOpen())} loop kept the spin
 * alive. Accumulated across the relay suite within one JVM, those spinners saturated <em>every</em>
 * virtual-thread carrier (all 8 on an 8-core box), so a fresh test's relay could never get a
 * carrier to answer the handshake — the suite hung forever in {@code HandshakeClient.negotiate}.
 *
 * <p><b>The fix.</b> (1) {@code ChainDbChainReader.awaitNextHeader} bails on {@code
 * ChainDb.isClosed()} (mirroring {@code WindowedChainReader}) so a closed store never busy-spins;
 * (2) {@code RelayServer.close()} closes every active connection's mux so the responder's channel
 * is torn down and the serving thread exits at once. Both touch only the shutdown / closed-store
 * path, never how a live healthy peer is served.
 */
final class Regression_159_relay_server_exits_on_close {

  private static final long MAGIC = 2L; // Preview

  private static byte[] hash(int i) {
    byte[] h = new byte[32];
    h[31] = (byte) i;
    return h;
  }

  private static byte[] header(int i) {
    return new CborWriter().writeBytes(("hdr" + i).getBytes()).toByteArray();
  }

  private static byte[] body(int i) {
    return new CborWriter().writeBytes(("blk" + i).getBytes()).toByteArray();
  }

  private static ChainDb chainOf(Path dir, int n) {
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2);
    for (int i = 0; i < n; i++) {
      byte[] prev = i == 0 ? new byte[0] : hash(i - 1);
      chainDb.addBlock(new ChainDb.Block(i, 100L * i, hash(i), prev, header(i), body(i)));
    }
    return chainDb;
  }

  private static void await(BooleanSupplier cond, long timeoutMillis) {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        fail("condition not met within " + timeoutMillis + " ms");
      }
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  /**
   * The precise busy-spin guard (fix #1): with the store closed and the cursor at the tip, {@code
   * awaitNextHeader} must return <em>empty and promptly</em> — never burn the whole timeout
   * spinning. Before the fix this looped for the full 10 s (a closed-store {@code awaitTipChange}
   * returns at once), pinning a carrier; after it, it returns near-instantly.
   */
  @Test
  @Timeout(30)
  void closedChainDbReaderDoesNotBusySpinHoldingTheReplyOpen(@TempDir Path dir) {
    ChainDb chainDb = chainOf(dir, 3);
    try {
      ChainDbChainReader reader = new ChainDbChainReader(chainDb);
      Point tip = reader.tip().point(); // cursor AT the tip ⇒ nextHeader() is empty ⇒ we'd park
      chainDb.close();

      long startNanos = System.nanoTime();
      Optional<?> served = reader.awaitNextHeader(tip, Duration.ofSeconds(10));
      long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;

      assertTrue(served.isEmpty(), "a closed store serves no header");
      assertTrue(
          elapsedMillis < 4_000,
          "awaitNextHeader on a closed store must return promptly (no busy-spin); took "
              + elapsedMillis
              + " ms of the 10 s budget");
    } finally {
      if (!chainDb.isClosed()) {
        chainDb.close(); // close() is not idempotent — only if the body did not already close it
      }
    }
  }

  /**
   * The deterministic teardown (fix #2): a real peer connects over TCP, handshakes and syncs our
   * whole chain, leaving a ChainSync server parked for the next request. {@code relay.close()} must
   * tear that connection down at once so the serving thread exits and releases its slot — proving
   * no lingering thread. Before the fix, close() left the active mux open, so the server stayed
   * parked and {@code activeConnections()} never returned to 0.
   */
  @Test
  @Timeout(30)
  void relayServingThreadExitsWhenRelayClosed(@TempDir Path dir) throws IOException {
    int n = 5;
    ChainDb chainDb = chainOf(dir, n);
    try (Socket socket = new Socket()) {
      RelayServer relay = new RelayServer(0, MAGIC, new ChainDbChainReader(chainDb));
      relay.start();

      socket.connect(new InetSocketAddress("localhost", relay.port()), 5000);
      Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
      mux.start();

      // Handshake, then sync the whole chain so the server's ChainSync responder is parked waiting
      // for our next request (the steady state in which the bug pinned a carrier).
      assertInstanceOf(
          HandshakeResult.Accepted.class,
          HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC));
      ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      assertInstanceOf(
          ChainSyncMessage.IntersectFound.class, chainSync.findIntersect(List.of(Point.ORIGIN)));
      assertInstanceOf(ChainSyncMessage.RollBackward.class, chainSync.requestNext());
      for (int i = 0; i < n; i++) {
        assertInstanceOf(ChainSyncMessage.RollForward.class, chainSync.requestNext());
      }

      await(() -> relay.activeConnections() == 1, 5_000); // the connection is being served
      relay.close(); // must drop the active connection, not just stop new accepts
      await(
          () -> relay.activeConnections() == 0,
          5_000); // the serving thread exited promptly — no lingering thread / busy-spin

      mux.close();
    } finally {
      chainDb.close();
    }
  }
}
