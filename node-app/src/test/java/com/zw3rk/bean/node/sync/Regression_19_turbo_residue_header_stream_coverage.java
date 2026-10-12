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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetch;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchRequest;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.relay.NodeAppLoopbackBind;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (#19) — the TURBO snapshot-residue coverage cap that the #200 quorum-tip / fresh-peer
 * fix did <b>not</b> close: the <b>single header stream paces how much of the settled span a pass
 * enumerates</b> (lode/plan/turbo-snapshot-residue.md, turbo-p2p-sync.md "single header stream paces
 * everything"). {@link FromGenesisSync}'s header thread stops the pass the moment its connected peer
 * reaches <em>that peer's</em> served tip (a {@code collectUnit} that returns fewer points than
 * asked, driven by an {@code MsgAwaitReply}) — even when the requested {@code maxBlocks} (the quorum
 * {@code T−k}) is still far above it. On the live mainnet shadow the header connection landed
 * on a lagging / anycast-stale relay whose served header tip sat below the settled frontier, so the
 * pass handed off ~45k slots short of the freshest relay's {@code T−k}, stranding the tail for the
 * serial follower. The #200 fix moved the boundary and the pass's <em>peer set</em>, but not the
 * header stream's termination, so the cap survived.
 *
 * <p>This drives the real {@link TurboResidueCatchUp} against THREE in-process N2N relays, each of
 * which <b>advertises the full settled tip</b> (so all pass the fresh-peer probe) but whose
 * <b>ChainSync header stream serves only a bounded run of forwards per connection</b> before parking
 * in {@code MsgAwaitReply} — the faithful model of a header connection reaching a stale/anycast
 * machine's served tip below the target while the blocks remain fetchable from the swarm. No single
 * header connection covers the settled span {@code [S, T−k]}, so the pass can only reach the frontier
 * if the header stream <b>migrates to a fresher peer and continues from its last point</b> when it
 * taps out below the target. Before the fix the header {@code break}s at the first peer's served tip
 * and the pass hands off short; after it, the stream migrates across relays and reaches the quorum
 * {@code T−k}.
 *
 * <p>Synthetic ground truth (no oracle): a linked Conway chain whose settled frontier is known by
 * construction — no snapshot, no live node.
 */
final class Regression_19_turbo_residue_header_stream_coverage {

  private static final long MAGIC = 2L;

  private static LedgerPoint base(Point p) {
    return new LedgerPoint(p.slotNo(), p.hash());
  }

  /** A built chain: the ordered points and the era-tagged block per point. */
  private record Chain(List<Point> points, Map<Point, byte[]> blocks) {}

  private static Chain buildChain(ChainDb db, byte[] snapshotHash, byte[] issuer, int height) {
    List<Point> points = new ArrayList<>();
    Map<Point, byte[]> blocks = new HashMap<>();
    byte[] prev = snapshotHash;
    for (int i = 0; i <= height; i++) {
      long slot = 500 + i * 20L;
      byte[] block = SyntheticConwayChain.block(i, slot, prev, 0x30 + (i & 0x3f), issuer, 3);
      byte[] hash = SyntheticConwayChain.hashOf(block);
      byte[] ns8 = SyntheticConwayChain.ns8Header(i, slot, prev, 0x30 + (i & 0x3f), issuer, 3);
      db.addBlock(new ChainDb.Block(i, slot, hash, prev, ns8, block));
      Point p = Point.at(slot, hash);
      points.add(p);
      blocks.put(p, block);
      prev = hash;
    }
    return new Chain(points, blocks);
  }

  @Test
  @Timeout(180)
  void headerStreamMigratesAcrossPeersToCoverTheWholeSettledSpan(@TempDir Path dir)
      throws Exception {
    byte[] issuer = SyntheticConwayChain.filled(32, 0xA0);
    byte[] snapshotHash = SyntheticConwayChain.filled(32, 0xB0);
    long k = 8;
    int unit = 2;
    int freshHeight = 60; // every relay carries (and advertises) blocks 0..60
    // Each relay serves at most this many header forwards per ChainSync connection, then parks in
    // AwaitReply — BELOW the target T−k (52). No single header connection covers [S, T−k], so the
    // pass reaches the frontier ONLY if the header stream migrates to a fresh peer and continues.
    int headerForwardCap = 25;

    try (ChainDb dbA = new ChainDb(new ImmutableDb(dir.resolve("A.db")), 2160);
        ChainDb dbB = new ChainDb(new ImmutableDb(dir.resolve("B.db")), 2160);
        ChainDb dbC = new ChainDb(new ImmutableDb(dir.resolve("C.db")), 2160)) {
      Chain a = buildChain(dbA, snapshotHash, issuer, freshHeight);
      buildChain(dbB, snapshotHash, issuer, freshHeight);
      buildChain(dbC, snapshotHash, issuer, freshHeight);
      Point snapshotPoint = a.points().get(0);

      // Total header forwards served over the wire across ALL relays. The header stream re-intersects
      // at its last point on a migration (rolls forward from lastPoint+1, re-serving nothing), so the
      // whole settled span [S, T−k] is enumerated exactly once — reaching it despite every single
      // connection being capped BELOW the target proves the stream migrated + resumed.
      AtomicInteger totalForwards = new AtomicInteger();

      try (Peer peerA = new Peer(dbA, a, headerForwardCap, totalForwards);
          Peer peerB = new Peer(dbB, a, headerForwardCap, totalForwards);
          Peer peerC = new Peer(dbC, a, headerForwardCap, totalForwards);
          ChainDb residueChain = new ChainDb(new ImmutableDb(dir.resolve("residue.db")), 2160);
          RawUtxoStore rbase = RawUtxoStore.build(dir.resolve("base"), Collections.emptyIterator());
          LsmUtxoStore overlay =
              LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
        SnapshotUtxoLsm lsm =
            new SnapshotUtxoLsm(null, 0, rbase, overlay, base(snapshotPoint), 2160, null);
        AtomicInteger noncesFolded = new AtomicInteger();
        ResidueLedgerStore store =
            new ResidueLedgerStore(
                residueChain, lsm, blocks -> 0L, raw -> noncesFolded.incrementAndGet(),
                snapshotPoint);

        TurboResidueCatchUp.Config cfg =
            new TurboResidueCatchUp.Config(
                List.of(
                    new FromGenesisSync.Peer(NodeAppLoopbackBind.host(), peerA.port()),
                    new FromGenesisSync.Peer(NodeAppLoopbackBind.host(), peerB.port()),
                    new FromGenesisSync.Peer(NodeAppLoopbackBind.host(), peerC.port())),
                MAGIC, 21600, unit, 6, k, 8);
        TurboResidueCatchUp.Result result = new TurboResidueCatchUp(cfg).run(store, snapshotPoint);

        long frontier = freshHeight - k; // 52 — the settled frontier every relay can serve

        assertTrue(result.ran(), "turbo ran over the settled residue");
        assertTrue(
            totalForwards.get() >= frontier,
            "the whole settled span was enumerated over the wire ("
                + totalForwards.get()
                + " forwards ≥ frontier "
                + frontier
                + ") — pre-fix the header broke at one capped connection (~"
                + headerForwardCap
                + ")");

        // The header stream must MIGRATE across the capped relays and CONTINUE, so the pass reaches
        // the quorum T−k (52) even though NO single header connection served past headerForwardCap
        // (25). Before the fix the header broke at the first peer's served tip (~25) and the pass
        // handed off there — ~half the settled span stranded for the serial follower.
        assertEquals(
            frontier,
            result.handoffBlockNo(),
            "the header stream migrated across peers to reach the settled frontier, not the first"
                + " connection's capped tip (was ~"
                + headerForwardCap
                + " when the header broke at one peer's tip)");
        assertEquals(
            frontier, store.storedBlocks(), "every settled block up to the frontier was stored");
        assertEquals(
            frontier,
            residueChain.tip().map(StoredBlock::blockNo).orElse(-1L),
            "the live ChainDb tip is contiguous from S up to the settled frontier");
        assertEquals(
            0, store.chainLinkViolations(), "no chain-link gap across the header migrations");
        assertEquals(0, store.witnessViolations(), "no witness violation on clean settled blocks");
        assertEquals(
            (int) frontier,
            noncesFolded.get(),
            "the Praos nonce folded once per settled header up to the frontier");
      }
    }
  }

  /**
   * An in-process N2N peer over one full ChainDb whose ChainSync header stream serves at most {@code
   * headerForwardCap} forwards PER CONNECTION (then parks in AwaitReply) while advertising the full
   * tip and serving every block over BlockFetch — the anycast-stale / lagging header source. Each
   * connection gets a fresh forward budget (the header stream can migrate back and continue).
   */
  private static final class Peer implements AutoCloseable {
    private final ServerSocket serverSocket;
    private final ChainDb chain;
    private final List<Point> orderedPoints;
    private final Map<Point, byte[]> blockByPoint;
    private final int headerForwardCap;
    private final AtomicInteger totalForwards;
    private final AtomicBoolean running = new AtomicBoolean(true);

    Peer(ChainDb chain, Chain wire, int headerForwardCap, AtomicInteger totalForwards)
        throws Exception {
      this.serverSocket = NodeAppLoopbackBind.serverSocket();
      this.chain = chain;
      this.orderedPoints = wire.points();
      this.blockByPoint = wire.blocks();
      this.headerForwardCap = headerForwardCap;
      this.totalForwards = totalForwards;
      Thread.ofVirtual().name("cap-accept").start(this::acceptLoop);
    }

    int port() {
      return serverSocket.getLocalPort();
    }

    private void acceptLoop() {
      while (running.get()) {
        try {
          Socket socket = serverSocket.accept();
          Thread.ofVirtual().name("cap-serve").start(() -> serve(socket));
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
        Thread.ofVirtual()
            .start(new KeepAliveServer(mux.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);
        // A reader that advertises the full tip but stops serving forwards past the per-connection
        // cap — so the header cursor reaches AwaitReply BELOW the target, forcing a migration.
        ChainReader reader =
            new CappedHeaderReader(new ChainDbChainReader(chain), headerForwardCap, totalForwards);
        Thread.ofVirtual()
            .start(new ChainSyncServer(mux.responderChannel(MiniProtocolId.CHAIN_SYNC), reader)::run);
        Thread.ofVirtual()
            .start(() -> serveBlockFetch(mux.responderChannel(MiniProtocolId.BLOCK_FETCH)));
        while (running.get() && !mux.isClosed() && !socket.isClosed()) {
          Thread.sleep(20);
        }
      } catch (Exception ended) {
        // client dropped / we closed — expected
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
        // channel closed — expected
      }
    }

    private List<byte[]> rangeBlocks(Point from, Point to) {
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

    /**
     * Delegates to an inner reader but serves at most {@code cap} header forwards for this
     * connection, then reports "no next header" (an on-chain cursor at our tip) so the {@link
     * com.zw3rk.bean.network.protocols.chainsync.ChainSyncResponder} parks in {@code
     * MsgAwaitReply} — modelling the header stream reaching THIS connection's served tip below the
     * target. {@link #tip()} still reports the full chain tip, so the fresh-peer probe sees the peer
     * as fresh; blocks stay fully fetchable.
     */
    private static final class CappedHeaderReader implements ChainReader {
      private final ChainReader inner;
      private final int cap;
      private final AtomicInteger served = new AtomicInteger();
      private final AtomicInteger totalForwards;

      CappedHeaderReader(ChainReader inner, int cap, AtomicInteger totalForwards) {
        this.inner = inner;
        this.cap = cap;
        this.totalForwards = totalForwards;
      }

      @Override
      public Tip tip() {
        return inner.tip();
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return inner.findIntersect(points);
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        if (served.get() >= cap) {
          return Optional.empty(); // this connection's served tip: park in AwaitReply
        }
        Optional<ServedHeader> h = inner.nextHeader(cursor);
        h.ifPresent(x -> served.incrementAndGet());
        return h;
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return inner.block(point);
      }

      @Override
      public Optional<Point> rollbackPoint(Point cursor) {
        return inner.rollbackPoint(cursor);
      }

      @Override
      public boolean servesCursor(Point cursor) {
        return true; // append-only: park (AwaitReply) rather than end the connection
      }

      @Override
      public Optional<ServedHeader> awaitNextHeader(Point cursor, Duration timeout) {
        // Capped: never yields more this connection — the header stream migrates elsewhere.
        return Optional.empty();
      }

      @Override
      public void onServedForward(Point point) {
        totalForwards.incrementAndGet();
        inner.onServedForward(point);
      }
    }
  }
}
