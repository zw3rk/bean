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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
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
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (#200): the TURBO snapshot-residue catch-up must be <b>watertight against a
 * short-fetch chain gap</b> before folding it into the Praos nonce a producer forges with — a
 * <em>wrong</em> η fold at the handoff = an orphaned epoch (lode/plan/turbo-snapshot-residue.md,
 * Defect 1). The live shadow (2026-07-20, mainnet) reported {@code chainLinkViol=80
 * witnessViol=20} over 2721 blocks: a batch carrying a gap (a peer served a partial range / {@code
 * NoBlocks} — lacks the range or on a fork — so the blocks did not chain-link) was still folded
 * into the live nonce/UTxO instead of halting.
 *
 * <p>The store already halts on a <b>witness</b> violation before touching live state; the
 * <b>chain-link</b> path did not — it counted the violation and folded η/UTxO over the gap anyway
 * (an asymmetry). This pins the symmetric halt: {@link ResidueLedgerStore#applyAndStore} must throw
 * on a broken link <em>before</em> folding the nonce over the non-linking block, so a gap can never
 * corrupt the handoff η. Combined with the shared {@code FromGenesisSync.fetchedAllBlocks} retry
 * guard (a short/partial/NoBlocks fetch is retried on another peer, never deposited), a normal
 * settled catch-up reaches the handoff with {@code chainLinkViol=0} and never mis-folds.
 *
 * <p>Synthetic ground truth (no oracle): a linked Conway chain with one block omitted is a gap
 * whose corruption is known by construction — no snapshot, no live node.
 */
final class Regression_200_turbo_residue_short_fetch_gap {

  private static LedgerPoint base(Point p) {
    return new LedgerPoint(p.slotNo(), p.hash());
  }

  private static ResidueLedgerStore store(
      ChainDb chainDb, SnapshotUtxoLsm lsm, AtomicInteger noncesFolded, Point snapshotPoint) {
    return new ResidueLedgerStore(
        chainDb,
        lsm,
        blocks -> 0L, // pass-through witness verification (synthetic blocks carry no witnesses)
        raw -> noncesFolded.incrementAndGet(), // count each header folded into the Praos nonce
        snapshotPoint);
  }

  @Test
  void aGappedBatchHaltsBeforeFoldingTheNonceOverTheGap(@TempDir Path dir) throws Exception {
    byte[] issuer = SyntheticConwayChain.filled(32, 0xA0);
    byte[] snapshotHash = SyntheticConwayChain.filled(32, 0xB0);
    // Four linked Conway blocks 0..3 off the snapshot; then feed [b0, b1, b3] — b2 is MISSING (the
    // short-fetch gap). b3.prevHash = hash(b2) != hash(b1), so b3 does not link onto the stored b1.
    byte[] b0 = SyntheticConwayChain.block(0, 500, snapshotHash, 0x30, issuer, 3);
    byte[] b1 =
        SyntheticConwayChain.block(1, 505, SyntheticConwayChain.hashOf(b0), 0x31, issuer, 3);
    byte[] b2 =
        SyntheticConwayChain.block(2, 510, SyntheticConwayChain.hashOf(b1), 0x32, issuer, 3);
    byte[] b3 =
        SyntheticConwayChain.block(3, 515, SyntheticConwayChain.hashOf(b2), 0x33, issuer, 3);
    Point snapshotPoint = Point.at(0, snapshotHash);

    AtomicInteger noncesFolded = new AtomicInteger();
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160);
        RawUtxoStore rawBase =
            RawUtxoStore.build(dir.resolve("base"), Collections.emptyIterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm lsm =
          new SnapshotUtxoLsm(null, 0, rawBase, overlay, base(snapshotPoint), 2160, null);
      ResidueLedgerStore store = store(chainDb, lsm, noncesFolded, snapshotPoint);

      // THE BUG: pre-fix this counted the chain-link violation but STILL folded the nonce over b3
      // (and stored it, and advanced lastHash to b3) — corrupting the handoff η. It must HALT.
      assertThrows(
          RuntimeException.class,
          () -> store.applyAndStore(List.of(b0, b1, b3)),
          "a gapped settled batch must halt before advancing live state (like a witness"
              + " violation)");

      assertEquals(
          2,
          noncesFolded.get(),
          "η is folded only over the linking prefix b0,b1 — NEVER over the gap block b3");
      assertEquals(2, store.storedBlocks(), "only the linking prefix advanced the store");
      assertArrayEquals(
          SyntheticConwayChain.hashOf(b1),
          chainDb.tip().orElseThrow().hash(),
          "the live ChainDb tip is the last linking block, not the gap block");
    }
  }

  @Test
  void aCleanContiguousBatchFoldsEveryHeaderAndReportsNoViolation(@TempDir Path dir)
      throws Exception {
    // The positive twin: a fully-linked settled batch folds η once per header, stores every block,
    // and reports zero chain-link violations — the state a real settled catch-up reaches.
    byte[] issuer = SyntheticConwayChain.filled(32, 0xA0);
    byte[] snapshotHash = SyntheticConwayChain.filled(32, 0xB0);
    byte[] b0 = SyntheticConwayChain.block(0, 500, snapshotHash, 0x30, issuer, 3);
    byte[] b1 =
        SyntheticConwayChain.block(1, 505, SyntheticConwayChain.hashOf(b0), 0x31, issuer, 3);
    byte[] b2 =
        SyntheticConwayChain.block(2, 510, SyntheticConwayChain.hashOf(b1), 0x32, issuer, 3);
    Point snapshotPoint = Point.at(0, snapshotHash);

    AtomicInteger noncesFolded = new AtomicInteger();
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160);
        RawUtxoStore rawBase =
            RawUtxoStore.build(dir.resolve("base"), Collections.emptyIterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm lsm =
          new SnapshotUtxoLsm(null, 0, rawBase, overlay, base(snapshotPoint), 2160, null);
      ResidueLedgerStore store = store(chainDb, lsm, noncesFolded, snapshotPoint);

      store.applyAndStore(List.of(b0, b1, b2));

      assertEquals(3, store.storedBlocks(), "every linking block advanced the store");
      assertEquals(0, store.chainLinkViolations(), "a contiguous settled batch links cleanly");
      assertEquals(0, store.witnessViolations(), "no witness violation");
      assertEquals(3, noncesFolded.get(), "η folded once per settled header");
      assertArrayEquals(
          SyntheticConwayChain.hashOf(b2), chainDb.tip().orElseThrow().hash(), "tip is the last");
    }
  }

  // ---------------------------------------------------------------------------------------------
  // End-to-end fetch retry: the residue catch-up drives the reused FromGenesisSync pipeline against
  // a real (in-process) peer that serves PARTIAL and EMPTY (NoBlocks) BlockFetch ranges. The shared
  // fetchedAllBlocks guard must treat those as failed fetches and RETRY (a short/empty batch is
  // never deposited), so the settled catch-up reaches the boundary with chainLinkViol=0 — no gap
  // ever reaches the store. This is the network twin of the pure store-level halt above.
  // ---------------------------------------------------------------------------------------------

  private static final long MAGIC = 2L; // Preview

  @Test
  @Timeout(120)
  void residueCatchUpRetriesShortAndEmptyRangesAndReachesTheBoundaryWithNoGap(@TempDir Path dir)
      throws Exception {
    byte[] issuer = SyntheticConwayChain.filled(32, 0xA0);
    byte[] snapshotHash = SyntheticConwayChain.filled(32, 0xB0);
    long k = 8;
    int unit = 4;
    int tipHeight = 30; // blocks 0..30; block 0 is the snapshot base S
    long boundary = tipHeight - k; // 22 — the settled boundary the residue must reach

    // The peer's chain: linked Conway blocks 0..30. Block 0 is S (the snapshot base); the residue
    // is
    // (S, T−k] = blocks 1..22. Its BlockFetch responder short-serves the first few ranges.
    Point snapshotPoint;
    try (ChainDb peerChain = new ChainDb(new ImmutableDb(dir.resolve("peer.db")), 2160)) {
      List<Point> orderedPoints = new ArrayList<>();
      Map<Point, byte[]> eraBlockByPoint = new HashMap<>();
      byte[] prev = snapshotHash;
      for (int i = 0; i <= tipHeight; i++) {
        long slot = 500 + i * 20L;
        byte[] block = SyntheticConwayChain.block(i, slot, prev, 0x30 + i, issuer, 3);
        byte[] hash = SyntheticConwayChain.hashOf(block);
        byte[] ns8 = SyntheticConwayChain.ns8Header(i, slot, prev, 0x30 + i, issuer, 3);
        peerChain.addBlock(new ChainDb.Block(i, slot, hash, prev, ns8, block));
        Point p = Point.at(slot, hash);
        orderedPoints.add(p);
        eraBlockByPoint.put(p, block);
        prev = hash;
      }
      snapshotPoint = orderedPoints.get(0); // S = block 0

      try (MockResidueUpstream peer =
              new MockResidueUpstream(peerChain, orderedPoints, eraBlockByPoint);
          ChainDb residueChain = new ChainDb(new ImmutableDb(dir.resolve("residue.db")), 2160);
          RawUtxoStore base = RawUtxoStore.build(dir.resolve("base"), Collections.emptyIterator());
          LsmUtxoStore overlay =
              LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
        SnapshotUtxoLsm lsm =
            new SnapshotUtxoLsm(null, 0, base, overlay, base(snapshotPoint), 2160, null);
        AtomicInteger noncesFolded = new AtomicInteger();
        ResidueLedgerStore store =
            new ResidueLedgerStore(
                residueChain,
                lsm,
                blocks -> 0L, // pass-through witnesses (synthetic empty-tx blocks) — isolate fetch
                raw -> noncesFolded.incrementAndGet(),
                snapshotPoint);

        // A single peer, unit=4, 2 fetch connections; it short/empty-serves the first ranges.
        TurboResidueCatchUp.Config cfg =
            new TurboResidueCatchUp.Config(
                List.of(new FromGenesisSync.Peer(NodeAppLoopbackBind.host(), peer.port())),
                MAGIC,
                21600,
                unit,
                2,
                k,
                8);
        TurboResidueCatchUp.Result result = new TurboResidueCatchUp(cfg).run(store, snapshotPoint);

        assertTrue(result.ran(), "turbo ran over the settled residue");
        assertTrue(
            peer.shortServesSent() > 0,
            "the short/empty-serve path was actually exercised (else the test proves nothing)");
        assertEquals(
            boundary,
            store.storedBlocks(),
            "the residue reached the settled boundary despite the short/empty ranges — every one"
                + " was retried, not deposited");
        assertEquals(
            0,
            store.chainLinkViolations(),
            "no chain gap deposited (the #200 live-shadow defect: chainLinkViol must be 0)");
        assertEquals(0, store.witnessViolations(), "no witness violation on clean settled blocks");
        assertEquals(boundary, result.handoffBlockNo(), "handoff at the settled boundary T−k");
        assertEquals(
            boundary,
            residueChain.tip().orElseThrow().blockNo(),
            "the live ChainDb tip is the last settled block, contiguous from S");
        assertEquals((int) boundary, noncesFolded.get(), "η folded once per stored settled header");
      }
    }
  }

  /**
   * An in-process N2N peer that serves a settled Conway chain (handshake + keep-alive + ChainSync
   * via the proven {@link ChainDbChainReader}) but whose <b>BlockFetch</b> responder deliberately
   * serves the first {@code shortServeBudget} ranges <em>short</em> (a partial batch) or
   * <em>empty</em> ({@code MsgNoBlocks} — the "lacks the range / on a fork" case) before serving
   * full — so the client's fetch guard must retry. Modelled on the loopback upstream in {@code
   * Regression_single_peer_follow_stall_forces_reconnect}.
   */
  private static final class MockResidueUpstream implements AutoCloseable {
    private final ServerSocket serverSocket;
    private final ChainDbChainReader reader;
    private final List<Point> orderedPoints;
    private final Map<Point, byte[]> eraBlockByPoint;
    private final AtomicBoolean running = new AtomicBoolean(true);
    // How many more incoming ranges to serve short/empty before serving full (shared across
    // reconnects, so a retried unit lands in the full-serve zone and the catch-up terminates).
    private final AtomicInteger shortServeBudget = new AtomicInteger(4);
    private final AtomicInteger shortServesSent = new AtomicInteger();

    MockResidueUpstream(
        ChainDb serverChain, List<Point> orderedPoints, Map<Point, byte[]> eraBlockByPoint)
        throws Exception {
      this.serverSocket = NodeAppLoopbackBind.serverSocket();
      this.reader = new ChainDbChainReader(serverChain);
      this.orderedPoints = orderedPoints;
      this.eraBlockByPoint = eraBlockByPoint;
      Thread.ofVirtual().name("mock-residue-accept").start(this::acceptLoop);
    }

    int port() {
      return serverSocket.getLocalPort();
    }

    int shortServesSent() {
      return shortServesSent.get();
    }

    private void acceptLoop() {
      while (running.get()) {
        try {
          Socket socket = serverSocket.accept();
          Thread.ofVirtual().name("mock-residue-serve").start(() -> serve(socket));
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
        Thread.ofVirtual()
            .start(
                new ChainSyncServer(mux.responderChannel(MiniProtocolId.CHAIN_SYNC), reader)::run);
        Thread.ofVirtual()
            .start(() -> serveBlockFetch(mux.responderChannel(MiniProtocolId.BLOCK_FETCH)));
        while (running.get() && !mux.isClosed()) {
          Thread.sleep(50);
        }
      } catch (Exception ended) {
        // the client dropped us (a guard-triggered reconnect) or we were closed — expected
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
          int budget = shortServeBudget.getAndDecrement();
          if (budget > 0 && blocks.size() > 1) {
            shortServesSent.incrementAndGet();
            if (budget % 2 == 0) {
              channel.send(BlockFetch.noBlocks()); // empty — "lacks the range / on a fork"
            } else {
              channel.send(BlockFetch.startBatch()); // partial — one block short of the range
              for (int i = 0; i < blocks.size() - 1; i++) {
                channel.send(BlockFetch.block(blocks.get(i)));
              }
              channel.send(BlockFetch.batchDone());
            }
          } else {
            channel.send(BlockFetch.startBatch());
            for (byte[] b : blocks) {
              channel.send(BlockFetch.block(b));
            }
            channel.send(BlockFetch.batchDone());
          }
        }
      } catch (Exception disconnected) {
        // peer/channel closed (a retry reconnect) — expected, quiet
      }
    }

    /** The era-tagged blocks in the inclusive point range {@code [from, to]} on our chain. */
    private List<byte[]> rangeBlocks(Point from, Point to) {
      int a = orderedPoints.indexOf(from);
      int b = orderedPoints.indexOf(to);
      if (a < 0 || b < 0 || b < a) {
        return List.of();
      }
      List<byte[]> out = new ArrayList<>(b - a + 1);
      for (int i = a; i <= b; i++) {
        out.add(eraBlockByPoint.get(orderedPoints.get(i)));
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
