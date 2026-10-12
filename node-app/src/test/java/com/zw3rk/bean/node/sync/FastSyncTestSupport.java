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
package com.zw3rk.bean.node.sync;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetch;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchRequest;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.relay.NodeAppLoopbackBind;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * In-process peers and chains for the settled catch-up stage tests (workstream W4 of
 * lode/plan/2026-10-07-fast-sync-node-default.md): real N2N handshakes, ChainSync and BlockFetch
 * over loopback sockets, served from a synthetic linked Conway chain. No connection leaves the
 * machine.
 */
final class FastSyncTestSupport {

  static final long MAGIC = 2L;

  private FastSyncTestSupport() {}

  /** A built chain: the ordered points and the era-tagged block per point. */
  record Chain(List<Point> points, Map<Point, byte[]> blocks) {}

  /**
   * Build a linked chain of {@code height + 1} blocks into {@code db} (block 0 is the snapshot
   * point). From block {@code forkFrom} on (negative: never) the VRF seed differs, so the blocks
   * and their hashes differ from the plain chain while sharing every block below {@code forkFrom}.
   */
  static Chain buildChain(
      ChainDb db, byte[] snapshotHash, byte[] issuer, int height, int forkFrom) {
    List<Point> points = new ArrayList<>();
    Map<Point, byte[]> blocks = new HashMap<>();
    byte[] prev = snapshotHash;
    for (int i = 0; i <= height; i++) {
      long slot = 500 + i * 20L;
      int vrf = 0x30 + (i & 0x3f) + (forkFrom >= 0 && i >= forkFrom ? 0x40 : 0);
      byte[] block = SyntheticConwayChain.block(i, slot, prev, vrf, issuer, 3);
      byte[] hash = SyntheticConwayChain.hashOf(block);
      byte[] ns8 = SyntheticConwayChain.ns8Header(i, slot, prev, vrf, issuer, 3);
      db.addBlock(new ChainDb.Block(i, slot, hash, prev, ns8, block));
      Point p = Point.at(slot, hash);
      points.add(p);
      blocks.put(p, block);
      prev = hash;
    }
    return new Chain(points, blocks);
  }

  /** A sink that records the points it applied, in order. */
  static class RecordingSink implements BlockSink {
    final List<LedgerPoint> applied = Collections.synchronizedList(new ArrayList<>());

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      while (!applied.isEmpty() && applied.get(applied.size() - 1).slot() > point.slot()) {
        applied.remove(applied.size() - 1);
      }
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return applied.isEmpty() ? Optional.empty() : Optional.of(applied.get(applied.size() - 1));
    }
  }

  /**
   * An in-process N2N peer over one ChainDb. {@code stall} accepts the handshake and then never
   * answers.
   */
  static final class Peer implements AutoCloseable {
    private final ServerSocket serverSocket;
    private final ChainDb chain;
    private final List<Point> orderedPoints;
    private final Map<Point, byte[]> blockByPoint;
    private final boolean stall;
    private final AtomicBoolean running = new AtomicBoolean(true);

    Peer(ChainDb chain, Chain wire, boolean stall) throws Exception {
      this.serverSocket = NodeAppLoopbackBind.serverSocket();
      this.chain = chain;
      this.orderedPoints = wire.points();
      this.blockByPoint = wire.blocks();
      this.stall = stall;
      Thread.ofVirtual().name("w4-accept").start(this::acceptLoop);
    }

    int port() {
      return serverSocket.getLocalPort();
    }

    String hostPort() {
      return NodeAppLoopbackBind.host() + ":" + port();
    }

    private void acceptLoop() {
      while (running.get()) {
        try {
          Socket socket = serverSocket.accept();
          Thread.ofVirtual().name("w4-serve").start(() -> serve(socket));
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
        if (!(HandshakeServer.respond(mux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC)
            instanceof HandshakeResult.Accepted)) {
          return;
        }
        if (!stall) {
          Thread.ofVirtual()
              .start(new KeepAliveServer(mux.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);
          Thread.ofVirtual()
              .start(
                  new ChainSyncServer(
                          mux.responderChannel(MiniProtocolId.CHAIN_SYNC),
                          new ChainDbChainReader(chain))
                      ::run);
          Thread.ofVirtual()
              .start(() -> serveBlockFetch(mux.responderChannel(MiniProtocolId.BLOCK_FETCH)));
        }
        while (running.get() && !mux.isClosed() && !socket.isClosed()) {
          Thread.sleep(20);
        }
      } catch (Exception ended) {
        // client dropped or we closed: expected
      } finally {
        try {
          socket.close();
        } catch (Exception ignored) {
          // best-effort
        }
      }
    }

    private void serveBlockFetch(MuxChannel channel) {
      try {
        while (true) {
          BlockFetchRequest request = channel.receive(BlockFetch::decodeRequest);
          if (request instanceof BlockFetchRequest.ClientDone) {
            return;
          }
          BlockFetchRequest.RequestRange range = (BlockFetchRequest.RequestRange) request;
          List<byte[]> blocks = rangeBlocks(range.from(), range.to());
          if (blocks.isEmpty()) {
            channel.send(BlockFetch.noBlocks());
          } else {
            channel.send(BlockFetch.startBatch());
            for (byte[] b : blocks) {
              channel.send(BlockFetch.block(b));
            }
            channel.send(BlockFetch.batchDone());
          }
        }
      } catch (Exception disconnected) {
        // channel closed: expected
      }
    }

    private List<byte[]> rangeBlocks(Point from, Point to) {
      // Serve only a range whose endpoints are both on THIS peer's chain, as a real relay does.
      if (chain.get(from.hash()).isEmpty() || chain.get(to.hash()).isEmpty()) {
        return List.of();
      }
      int a = orderedPoints.indexOf(from);
      int b = orderedPoints.indexOf(to);
      if (a < 0 || b < 0 || b < a) {
        return List.of();
      }
      List<byte[]> out = new ArrayList<>(b - a + 1);
      for (int i = a; i <= b; i++) {
        out.add(blockByPoint.get(orderedPoints.get(i)));
      }
      return out;
    }

    @Override
    public void close() {
      running.set(false);
      try {
        serverSocket.close();
      } catch (Exception ignored) {
        // best-effort
      }
    }
  }
}
