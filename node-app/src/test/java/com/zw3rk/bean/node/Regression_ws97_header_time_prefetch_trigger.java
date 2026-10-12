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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.relay.NodeAppLoopbackBind;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS97 — end-to-end wiring: {@link NodeFollower#follow} must schedule a closure prefetch the
 * instant a Dijkstra announcing header rolls forward over ChainSync, via a real loopback ChainSync
 * + BlockFetch connection (same scaffolding as {@link
 * Regression_ws81_single_peer_body_check_is_per_connection}), not only when the announcing block is
 * later applied. This is a wiring regression: {@link EbFoldingBlockSinkHeaderAnnouncementTest} and
 * {@link com.zw3rk.bean.node.leios.LeiosClosurePrefetchPoolJoinTest} already prove the decode
 * and the join mechanism in isolation; this proves {@code FollowParams.withClosurePrefetcher} and
 * the header-receipt call site in {@link NodeFollower#follow} are actually connected.
 */
final class Regression_ws97_header_time_prefetch_trigger {

  private static final long MAGIC = 2L;

  private record Scheduled(long announceSlot, byte[] ebHash) {}

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** The stored block: the ns8 ChainSync header (era-tagged) and the full wrapped block body. */
  private static ChainDb.Block storedBlock(SyntheticLeiosBlocks.Built built, byte[] chainDbPrev) {
    byte[] headerCbor = BlockView.decode(built.block()).headerCbor();
    byte[] ns8 =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockHeader.DIJKSTRA_ERA)
            .writeEncoded(headerCbor)
            .toByteArray();
    BlockHeader h = BlockHeader.decode(ns8);
    return new ChainDb.Block(
        h.blockNo(), h.slot(), built.headerHash(), chainDbPrev, ns8, built.block());
  }

  @Test
  @Timeout(30)
  void theAnnouncingHeaderSchedulesAPrefetchBeforeTheBlockIsApplied(@TempDir Path dir)
      throws Exception {
    byte[] ebHash = filled(32, 0x0E);
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(ebHash, 1082),
            false,
            null,
            List.of());

    List<Scheduled> scheduled = new CopyOnWriteArrayList<>();
    AtomicBoolean running = new AtomicBoolean(true);
    Thread follower = null;
    try (ChainDb serverChain = new ChainDb(new ImmutableDb(dir.resolve("server")), 2160);
        ChainDb clientChain = new ChainDb(new ImmutableDb(dir.resolve("client")), 2160)) {
      serverChain.addBlock(storedBlock(announcer, new byte[0]));

      try (Upstream upstream = new Upstream(serverChain)) {
        FollowParams params =
            FollowParams.builder(
                    NodeAppLoopbackBind.host(),
                    upstream.port(),
                    MAGIC,
                    clientChain,
                    running::get,
                    200)
                .withFallbackStart(Point.ORIGIN)
                .withDumpDir(dir.resolve("dump"))
                .withClosurePrefetcher(
                    (announceSlot, eb) -> scheduled.add(new Scheduled(announceSlot, eb)))
                .build();
        follower =
            Thread.ofVirtual()
                .name("test-ws97-header-prefetch")
                .start(
                    () -> {
                      try {
                        FullNodeMain.followOnMain(() -> NodeFollower.follow(params));
                      } catch (Exception ignored) {
                        // the follow stopped (socket closed at shutdown) — nothing to assert here
                      }
                    });

        await(() -> !scheduled.isEmpty(), 20_000);
        assertEquals(1, scheduled.size(), "exactly one header-time schedule() for the announcer");
        assertEquals(100, scheduled.get(0).announceSlot());
        assertTrue(Arrays.equals(ebHash, scheduled.get(0).ebHash()));
      } finally {
        running.set(false);
        if (follower != null) {
          follower.interrupt();
          follower.join(5_000);
        }
      }
    }
  }

  private static void await(BooleanSupplier cond, long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    while (!cond.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
  }

  /** A ServerSocket upstream serving {@code chain} over ChainSync + BlockFetch. */
  private static final class Upstream implements AutoCloseable {
    private final ServerSocket serverSocket;
    private final ChainDbChainReader reader;
    private final AtomicBoolean running = new AtomicBoolean(true);

    Upstream(ChainDb chain) throws Exception {
      this.serverSocket = NodeAppLoopbackBind.serverSocket();
      // relayBackfill=true: this synthetic test chain does not hold genesis (it starts at block
      // 1 with a dummy prevHash), so an origin sync would be refused under the ADR-0020-strict
      // public-reader default. This is a unit-test fixture, not a public untrusted reader.
      this.reader = new ChainDbChainReader(chain, true);
      Thread.ofVirtual().name("ws97-upstream-accept").start(this::acceptLoop);
    }

    int port() {
      return serverSocket.getLocalPort();
    }

    private void acceptLoop() {
      while (running.get()) {
        try {
          Socket socket = serverSocket.accept();
          Thread.ofVirtual().name("ws97-upstream-serve").start(() -> serve(socket));
        } catch (Exception closed) {
          return;
        }
      }
    }

    private void serve(Socket socket) {
      try {
        socket.setTcpNoDelay(true);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        HandshakeResult hs =
            HandshakeServer.respond(mux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC);
        if (!(hs instanceof HandshakeResult.Accepted)) {
          return;
        }
        Thread.ofVirtual()
            .start(new KeepAliveServer(mux.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);
        Thread.ofVirtual()
            .start(
                new ChainSyncServer(mux.responderChannel(MiniProtocolId.CHAIN_SYNC), reader)::run);
        Thread.ofVirtual()
            .start(
                new BlockFetchServer(mux.responderChannel(MiniProtocolId.BLOCK_FETCH), reader)
                    ::run);
        while (running.get() && !mux.isClosed()) {
          Thread.sleep(50);
        }
      } catch (Exception ended) {
        // the follow dropped us / we were closed
      } finally {
        try {
          socket.close();
        } catch (Exception ignored) {
          // best effort
        }
      }
    }

    @Override
    public void close() {
      running.set(false);
      try {
        serverSocket.close();
      } catch (Exception ignored) {
        // best effort
      }
    }
  }
}
