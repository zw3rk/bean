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
 * Regression (#200, 2nd pass) — drives the real {@link TurboResidueCatchUp} against THREE in-process
 * N2N peers that mirror the live mainnet 3-relay topology, pinning both live-shadow defects
 * the first hardening pass did not eliminate (lode/plan/turbo-snapshot-residue.md):
 *
 * <ul>
 *   <li><b>Defect 1 — chain-link gaps.</b> One relay resets its ChainSync connection mid-stream
 *       (the header must reconnect and re-intersect at its last produced point) while fetches
 *       interleave across the relays. On a consistent settled chain this must yield {@code
 *       chainLinkViol=0} — the header reconnect + reorder path never deposits a gap. (The store's
 *       #200 halt is the belt-and-braces if a gap ever DID slip through; here we prove none does.)
 *   <li><b>Defect 2 — coverage.</b> One relay LAGS ~half the residue. min-across-peers dragged the
 *       settled boundary down to the laggard's {@code tip − k} (the shadow's ~45k-slots-short
 *       handoff); the majority-quorum tip + the fresh-peer pass filter must instead reach the fresh
 *       relays' {@code tip − k}, handing off at the current settled frontier, not the laggard's.
 * </ul>
 *
 * <p>Synthetic ground truth (no oracle): a linked Conway chain whose settled frontier is known by
 * construction — no snapshot, no live node.
 */
final class Regression_200_turbo_residue_multipeer_coverage {

  private static final long MAGIC = 2L;

  private static LedgerPoint base(Point p) {
    return new LedgerPoint(p.slotNo(), p.hash());
  }

  /** A built chain: the ordered points and the era-tagged block per point, plus a populated db. */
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
  void threeRelaysWithHeaderReconnectsAndALaggard(@TempDir Path dir) throws Exception {
    byte[] issuer = SyntheticConwayChain.filled(32, 0xA0);
    byte[] snapshotHash = SyntheticConwayChain.filled(32, 0xB0);
    long k = 8;
    int unit = 2;
    int freshHeight = 60; // relays A, B carry blocks 0..60
    int lagHeight = 30; // relay C lags: only blocks 0..30

    try (ChainDb dbA = new ChainDb(new ImmutableDb(dir.resolve("A.db")), 2160);
        ChainDb dbB = new ChainDb(new ImmutableDb(dir.resolve("B.db")), 2160);
        ChainDb dbC = new ChainDb(new ImmutableDb(dir.resolve("C.db")), 2160)) {
      Chain a = buildChain(dbA, snapshotHash, issuer, freshHeight);
      buildChain(dbB, snapshotHash, issuer, freshHeight);
      buildChain(dbC, snapshotHash, issuer, lagHeight);
      Point snapshotPoint = a.points().get(0);

      // BOTH fresh relays reset their chain-sync periodically, so whichever one the single header
      // stream lands on exercises the reconnect + re-intersect path (peer selection is not fixed).
      try (Peer peerA = new Peer(dbA, a, 5); // A resets its chain-sync every 5 forwards
          Peer peerB = new Peer(dbB, a, 5); // B resets its chain-sync every 5 forwards
          Peer peerC = new Peer(dbC, a, 0); // C is the laggard (no reset; capped by its short chain)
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

        long freshBoundary = freshHeight - k; // 52 — the fresh relays' settled frontier
        long lagBoundary = lagHeight - k; // 22 — where min-across-peers stranded the pre-fix handoff

        assertTrue(result.ran(), "turbo ran over the settled residue");
        assertTrue(
            peerA.dropsForced() + peerB.dropsForced() > 0,
            "the header-reconnect path was actually exercised (else Defect 1 proves nothing)");

        // Defect 1: zero chain-link gaps despite the mid-stream ChainSync resets + interleaved
        // multi-peer fetch — the header re-intersect + reorder buffer never deposit a gap.
        assertEquals(
            0,
            store.chainLinkViolations(),
            "no chain-link gap deposited under header reconnects + interleaved 3-relay fetch");
        assertEquals(0, store.witnessViolations(), "no witness violation on clean settled blocks");

        // Defect 2: the handoff reaches the FRESH relays' T−k (52), NOT the laggard's T−k (22) that
        // min-across-peers produced — the single lagging relay no longer caps the settled span.
        assertEquals(
            freshBoundary,
            result.handoffBlockNo(),
            "handoff reaches the fresh relays' settled frontier, not the laggard's (was "
                + lagBoundary
                + " with min-across-peers)");
        assertEquals(
            freshBoundary,
            store.storedBlocks(),
            "every settled block up to the fresh frontier was stored");
        assertEquals(
            freshBoundary,
            residueChain.tip().map(StoredBlock::blockNo).orElse(-1L),
            "the live ChainDb tip is contiguous from S up to the fresh settled frontier");
        assertEquals(
            (int) freshBoundary,
            noncesFolded.get(),
            "the Praos nonce folded once per settled header up to the fresh frontier");
      }
    }
  }

  /** An in-process N2N peer over one ChainDb, optionally dropping its chain-sync to force reconnects. */
  private static final class Peer implements AutoCloseable {
    private final ServerSocket serverSocket;
    private final ChainDb chain;
    private final List<Point> orderedPoints;
    private final Map<Point, byte[]> blockByPoint;
    private final int dropEvery; // 0 = never drop
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final AtomicInteger dropsForced = new AtomicInteger();

    Peer(ChainDb chain, Chain wire, int dropEvery) throws Exception {
      this.serverSocket = NodeAppLoopbackBind.serverSocket();
      this.chain = chain;
      this.orderedPoints = wire.points();
      this.blockByPoint = wire.blocks();
      this.dropEvery = dropEvery;
      Thread.ofVirtual().name("probe-accept").start(this::acceptLoop);
    }

    int port() {
      return serverSocket.getLocalPort();
    }

    int dropsForced() {
      return dropsForced.get();
    }

    private void acceptLoop() {
      while (running.get()) {
        try {
          Socket socket = serverSocket.accept();
          Thread.ofVirtual().name("probe-serve").start(() -> serve(socket));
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
        // A reader that closes the socket after `dropEvery` served-forwards, forcing the header
        // stream to reconnect (and re-intersect at its last produced point).
        AtomicInteger forwards = new AtomicInteger();
        ChainReader reader =
            new DropReader(
                new ChainDbChainReader(chain),
                point -> {
                  if (dropEvery > 0 && forwards.incrementAndGet() % dropEvery == 0) {
                    dropsForced.incrementAndGet();
                    try {
                      socket.close(); // reset the whole connection mid-stream
                    } catch (Exception ignored) {
                      // best-effort
                    }
                  }
                });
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
      // Only serve the range if BOTH endpoints are on THIS peer's chain (the laggard lacks the high
      // range → NoBlocks, exactly as a real lagging relay would answer).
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

  /** Delegates every {@link ChainReader} call to an inner reader, hooking {@code onServedForward}. */
  private static final class DropReader implements ChainReader {
    private final ChainReader inner;
    private final java.util.function.Consumer<Point> onForward;

    DropReader(ChainReader inner, java.util.function.Consumer<Point> onForward) {
      this.inner = inner;
      this.onForward = onForward;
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
      return inner.nextHeader(cursor);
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
      return inner.servesCursor(cursor);
    }

    @Override
    public Optional<ServedHeader> awaitNextHeader(Point cursor, Duration timeout) {
      return inner.awaitNextHeader(cursor, timeout);
    }

    @Override
    public void onServedForward(Point point) {
      onForward.accept(point);
    }
  }
}
