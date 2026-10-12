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
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS81 item 1, single-peer ({@code --target}) follow: the check of a fetched body against its
 * header is per-connection work, as upstream's BlockFetch client does it ({@code
 * ouroboros-network-1.2.0.0} {@code ouroboros-network/lib/Ouroboros/Network/BlockFetch/Client.hs:
 * 257-258}).
 *
 * <p>The single-peer follow runs on {@code main}, which WS78 made node-wide ({@code
 * FullNodeMain.followOnMain}): anything that escapes it halts the node. Before WS81 an {@link
 * Error} from the body check escaped the follow, so one peer's body halted the node. Now it ends
 * that peer's connection, counted under {@code fetched-body-check} and logged, and the follow
 * reconnects and goes on adopting.
 *
 * <p>The upstream serves a real chain over ChainSync/BlockFetch. The check is the production check
 * ({@link NodeFollower#validateFetchedBlock(long, byte[], BlockHeader, Point, BlockValidator)});
 * the seam raises the failure inside it on the FIRST body only, so the reconnect then adopts.
 */
final class Regression_ws81_single_peer_body_check_is_per_connection {

  private static final long MAGIC = 2L; // Preview
  private static final String ROLE = "fetched-body-check";

  private final List<Integer> halts = new CopyOnWriteArrayList<>();
  private NodeFatal.Halter previousHalter;
  private NodeFollower.FetchedBodyCheck previousCheck;

  @BeforeEach
  void armRecordingHalter() {
    previousHalter = NodeFatal.arm(halts::add);
  }

  @AfterEach
  void restore() {
    NodeFatal.arm(previousHalter);
    NodeFollower.useFetchedBodyCheckForTest(previousCheck);
  }

  /**
   * − An Error raised by the check of a peer's body ends that connection; no halt; adoption goes
   * on.
   */
  @Test
  @Timeout(90)
  void anErrorInTheBodyCheckEndsTheConnectionAndTheFollowGoesOn(@TempDir Path dir)
      throws Exception {
    Result r = follow(dir, 1, () -> new StackOverflowError("injected in the first body check"));
    assertEquals(List.of(), halts, "a peer's body check failing must never halt the node");
    assertTrue(r.counted >= 1, "the failure is counted under " + ROLE + ": " + r.counted);
    assertTrue(r.accepts >= 2, "the follow reconnected after the failure: " + r.accepts);
    assertEquals(3, r.clientTip, "the follow went on adopting after the reconnect");
    assertTrue(r.followAlive, "the follow is still running");
  }

  /**
   * − An invalid body (the check throws an exception on every fetch of the run) ends the connection
   * counted, as upstream's {@code throwIO} does; the follow reconnects and adopts.
   */
  @Test
  @Timeout(90)
  void anInvalidBodyEndsTheConnectionCounted(@TempDir Path dir) throws Exception {
    Result r = follow(dir, 3, () -> new ProtocolException("injected: the body is invalid"));
    assertEquals(List.of(), halts);
    assertTrue(r.counted >= 1, "the failure is counted under " + ROLE + ": " + r.counted);
    assertTrue(r.accepts >= 2, "the follow reconnected after the failure: " + r.accepts);
    assertEquals(3, r.clientTip, "the follow went on adopting after the reconnect");
  }

  private record Result(long counted, int accepts, long clientTip, boolean followAlive) {}

  /** Follow the upstream; the first {@code failures} body checks raise {@code failure}. */
  private Result follow(Path dir, int failures, Supplier<? extends Throwable> failure)
      throws Exception {
    AtomicInteger failed = new AtomicInteger();
    previousCheck =
        NodeFollower.useFetchedBodyCheckForTest(
            (magic, raw, header, point, validator) -> {
              if (failed.getAndIncrement() < failures) {
                Throwable t = failure.get();
                if (t instanceof Error e) {
                  throw e;
                }
                throw (RuntimeException) t;
              }
              return NodeFollower.validateFetchedBlock(magic, raw, header, point, validator);
            });
    long before = PeerThreadFailures.shared().failures(ROLE);
    AtomicBoolean running = new AtomicBoolean(true);
    AtomicReference<Throwable> escaped = new AtomicReference<>();
    Thread follower = null;
    try (ChainDb serverChain = new ChainDb(new ImmutableDb(dir.resolve("server")), 2160);
        ChainDb clientChain = new ChainDb(new ImmutableDb(dir.resolve("client")), 2160)) {
      // Both hold blocks 0..1; the upstream also holds 2..3, which the follow fetches.
      byte[] prev = new byte[0];
      for (int n = 0; n <= 3; n++) {
        byte[] bare = bare(n, 100L * n, prev);
        ChainDb.Block block = block(bare);
        serverChain.addBlock(block);
        if (n <= 1) {
          clientChain.addBlock(block);
        }
        prev = block.hash();
      }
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
                .build();
        follower =
            Thread.ofVirtual()
                .name("test-ws81-single-peer")
                .start(
                    () -> {
                      try {
                        FullNodeMain.followOnMain(() -> NodeFollower.follow(params));
                      } catch (Throwable t) {
                        escaped.set(t);
                      }
                    });
        await(() -> clientTip(clientChain) == 3 || escaped.get() != null, 30_000);
        Thread.sleep(200); // let a late halt (if any) land before the asserts
        return new Result(
            PeerThreadFailures.shared().failures(ROLE) - before,
            upstream.accepts(),
            clientTip(clientChain),
            follower.isAlive());
      } finally {
        running.set(false);
        if (follower != null) {
          follower.interrupt();
          follower.join(5_000);
        }
      }
    }
  }

  private static long clientTip(ChainDb chain) {
    return chain.tip().map(b -> b.blockNo()).orElse(-1L);
  }

  private static void await(BooleanSupplier cond, long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    while (!cond.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
  }

  /** A ServerSocket upstream serving {@code chain} over ChainSync + BlockFetch; counts accepts. */
  private static final class Upstream implements AutoCloseable {
    private final ServerSocket serverSocket;
    private final ChainDbChainReader reader;
    private final AtomicInteger accepts = new AtomicInteger();
    private final AtomicBoolean running = new AtomicBoolean(true);

    Upstream(ChainDb chain) throws Exception {
      this.serverSocket = NodeAppLoopbackBind.serverSocket();
      this.reader = new ChainDbChainReader(chain);
      Thread.ofVirtual().name("ws81-upstream-accept").start(this::acceptLoop);
    }

    int port() {
      return serverSocket.getLocalPort();
    }

    int accepts() {
      return accepts.get();
    }

    private void acceptLoop() {
      while (running.get()) {
        try {
          Socket socket = serverSocket.accept();
          Thread.ofVirtual().name("ws81-upstream-serve").start(() -> serve(socket));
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
        accepts.incrementAndGet();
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

  // ---- fixtures (as Regression_ws78_thread_error_policy) ---------------------------------------

  private static final byte[] ISSUER = filled(32, 0xA0);
  private static final List<byte[]> EMPTY_BODY_SEGMENTS =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  private static byte[] bare(long blockNo, long slot, byte[] prevHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeEncoded(prevHash.length == 0 ? new byte[] {(byte) 0xf6} : new CborWriter().writeBytes(prevHash).toByteArray())
        .writeBytes(ISSUER)
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x40))
        .writeBytes(filled(80, 0x44))
        .writeUInt(1)
        .writeBytes(bodyHashOf(EMPTY_BODY_SEGMENTS))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  /**
   * The stored block: the ns8 ChainSync header and the full Conway block body BlockFetch serves.
   */
  private static ChainDb.Block block(byte[] bare) {
    byte[] ns8 =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockHeader.CONWAY_ERA)
            .writeEncoded(bare)
            .toByteArray();
    BlockHeader h = BlockHeader.decode(ns8);
    byte[] body =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(bare)
            .writeArrayHeader(0)
            .writeArrayHeader(0)
            .writeMapHeader(0)
            .writeArrayHeader(0)
            .toByteArray();
    return new ChainDb.Block(h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), ns8, body);
  }
}
