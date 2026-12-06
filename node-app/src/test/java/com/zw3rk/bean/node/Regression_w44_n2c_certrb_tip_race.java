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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSync;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import com.zw3rk.bean.network.protocols.localchainsync.CertRbWithoutEbTxs;
import com.zw3rk.bean.node.localclient.NodeToClientServer;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.EbTxStore;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.ByteArrayOutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Review H1 of 63f24069b (rc-2026w44 N2C CertRB inlining): bean stores a block in the ChainDb, and
 * so wakes a LocalChainSync client parked at the tip, BEFORE the fold has obtained a CertRB's
 * closure ({@code NodeFollower.persistFollowedBlock}: {@code chainDb.addBlock}, then the sinks).
 * The first cut looked the closure up at once, found nothing, and ended the client's connection
 * although the closure landed a second later. Upstream adopts a CertRB only with its closure, so
 * its N2C server never meets that gap.
 *
 * <p>Drives the real adoption order (persistFollowedBlock), the real {@link EbFoldingBlockSink}
 * whose targeted fetch lands the closure in the real {@code eb-txs} store 1 s into the apply (the
 * reviewer's probe), the real {@link NodeToClientServer} over a Unix socket and the node's wiring
 * ({@link CertRbFoldProgress}, {@link N2cCertRbClosures}, {@link N2cCertRbStats}).
 */
final class Regression_w44_n2c_certrb_tip_race {

  private static final HexFormat HEX = HexFormat.of();
  private static final long MAGIC = 164;
  private static final byte[] EB = filled(32, 0xEB);
  private static final byte[] TX0 = HEX.parseHex("84a10000a0f6f5");
  private static final byte[] CERT =
      new CborWriter()
          .writeArrayHeader(2)
          .writeBytes(new byte[] {(byte) 0x80, 0, 0, 0})
          .writeBytes(filled(48, 0xC0))
          .toByteArray();

  @TempDir Path dir;
  private boolean dijkstraWas;

  @BeforeEach
  void dijkstraOn() {
    dijkstraWas = Era.dijkstraEnabled();
    Era.enableDijkstra(true);
  }

  @AfterEach
  void restore() {
    Era.enableDijkstra(dijkstraWas);
  }

  private record Built(byte[] block, byte[] header, byte[] hash) {}

  private static Built block(
      long no, long slot, byte[] prev, byte[] ann, boolean cert, byte[] body) {
    byte[] hb =
        BlockForge.headerBodyV2(
            no,
            slot,
            prev,
            filled(32, 0x21),
            filled(32, 0x22),
            new BlockForge.VrfCert(filled(64, 0x23), filled(80, 0x24)),
            body.length,
            Blake2b.hash256(body),
            new OperationalCert(filled(32, 0x25), 0, 0, filled(64, 0x26)),
            12,
            0,
            cert,
            Optional.ofNullable(ann));
    byte[] h =
        new CborWriter()
            .writeArrayHeader(2)
            .writeEncoded(hb)
            .writeBytes(filled(448, 0x27))
            .toByteArray();
    byte[] b =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(8)
            .writeArrayHeader(2)
            .writeEncoded(h)
            .writeEncoded(body)
            .toByteArray();
    return new Built(b, h, Blake2b.hash256(h));
  }

  private static byte[] ns8(Built b) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.DIJKSTRA_ERA)
        .writeCborInCbor(b.header())
        .toByteArray();
  }

  /** The parent (announces EB at slot 100) stored and folded; the CertRB (slot 110) built. */
  private record Setup(ChainDb db, Built parent, Built certRb) {}

  private Setup setup() {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] genesis = new byte[32];
    byte[] ann = new CborWriter().writeArrayHeader(2).writeBytes(EB).writeUInt(1000).toByteArray();
    Built parent = block(0, 100, genesis, ann, false, HEX.parseHex("8380f6f6"));
    Built certRb =
        block(1, 110, parent.hash(), null, true, cat(HEX.parseHex("8380"), CERT, hex("f6")));
    db.addBlock(new ChainDb.Block(0, 100, parent.hash(), genesis, ns8(parent), parent.block()));
    return new Setup(db, parent, certRb);
  }

  /** The real certified-EB fold over a no-op ledger: its targeted fetch is {@code fetcher}. */
  private static EbFoldingBlockSink fold(
      ChainDb db, EbTxStore store, EbFoldingBlockSink.ClosureFetcher fetcher) {
    BlockSink ledger =
        new BlockSink() {
          @Override
          public void applyBlock(LedgerPoint p, byte[] raw) {}

          @Override
          public void rollbackTo(LedgerPoint p) {}
        };
    return new EbFoldingBlockSink(
        ledger,
        (slot, hash) -> store.get(slot, hash).filter(txs -> !txs.isEmpty()),
        FoldSinkStage.parentAnnouncement(db),
        100, // per-round wait for the closure
        fetcher);
  }

  /** Connect, intersect at origin, take the parent, and park at the tip (AwaitReply). */
  private static Mux parkedAtTheTip(Path socket, Setup s) throws Exception {
    SocketChannel ch = SocketChannel.open(StandardProtocolFamily.UNIX);
    ch.connect(UnixDomainSocketAddress.of(socket));
    Mux mux = new Mux(new StreamBearer(Channels.newInputStream(ch), Channels.newOutputStream(ch)));
    mux.start();
    MuxChannel hs = mux.channel(0);
    hs.send(
        NodeToClientHandshake.proposeVersions(
            MAGIC, NodeToClientHandshake.MAX_VERSION, NodeToClientHandshake.MAX_VERSION));
    assertTrue(hs.receive(NodeToClientHandshake::decodeResponse).accepted());
    MuxChannel cs = mux.channel(5);
    cs.send(ChainSync.findIntersect(List.of(Point.ORIGIN)));
    cs.receive(ChainSync::decode);
    cs.send(ChainSync.requestNext());
    cs.receive(ChainSync::decode); // the rollback to the intersection
    cs.send(ChainSync.requestNext());
    ChainSyncMessage.RollForward parent =
        (ChainSyncMessage.RollForward) cs.receive(ChainSync::decode);
    assertArrayEquals(
        new CborWriter().writeCborInCbor(s.parent().block()).toByteArray(), parent.header());
    cs.send(ChainSync.requestNext());
    assertInstanceOf(ChainSyncMessage.AwaitReply.class, cs.receive(ChainSync::decode));
    return mux;
  }

  private Thread adopt(Setup s, BlockSink fold) {
    return Thread.ofVirtual()
        .start(
            () ->
                NodeFollower.persistFollowedBlock(
                    s.db(),
                    fold,
                    new LedgerPoint(110, s.certRb().hash()),
                    new ChainDb.Block(
                        1,
                        110,
                        s.certRb().hash(),
                        s.parent().hash(),
                        ns8(s.certRb()),
                        s.certRb().block()),
                    s.certRb().block()));
  }

  private static NodeToClientServer server(
      Path socket,
      Setup s,
      EbTxStore store,
      CertRbFoldProgress progress,
      N2cCertRbStats stats,
      long waitMillis)
      throws Exception {
    return new NodeToClientServer(
        socket,
        MAGIC,
        Mempool.witnessesValid(1 << 20),
        q -> {
          throw new IllegalStateException("no queries");
        },
        new ChainDbChainReader(s.db()),
        N2cCertRbClosures.of(
            s.db(), new ChainDbChainReader(s.db()), store, progress, stats, waitMillis),
        stats);
  }

  /** The source's lookup for the CertRB at slot 110 (EB announced at 100), always served. */
  private static Optional<List<byte[]>> lookup(
      EbTxStore store,
      CertRbFoldProgress progress,
      java.util.function.Predicate<byte[]> onChain,
      long deadlineNanos) {
    return N2cCertRbClosures.lookup(
        store,
        progress,
        onChain,
        () -> true,
        () -> true,
        100,
        EB,
        Point.at(110, new byte[32]),
        deadlineNanos);
  }

  @Test
  @Timeout(60)
  void aClientParkedAtTheTipGetsTheCertRbOnceTheFoldHasItsClosure() throws Exception {
    Setup s = setup();
    Path socket = Path.of("/tmp", "cb-w44-race-" + System.nanoTime() + ".sock");
    CertRbFoldProgress progress = new CertRbFoldProgress();
    N2cCertRbStats stats = new N2cCertRbStats(true);
    try (EbTxStore store = new EbTxStore(dir.resolve("eb-txs"));
        NodeToClientServer server = server(socket, s, store, progress, stats, 60_000)) {
      server.start();
      Mux mux = parkedAtTheTip(socket, s);
      AtomicBoolean persisted = new AtomicBoolean();
      // The fold's targeted fetch: the closure lands (and is persisted) 1 s into the apply.
      EbFoldingBlockSink fold =
          fold(
              s.db(),
              store,
              (slot, hash) -> {
                try {
                  Thread.sleep(1_000);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return false;
                }
                store.put(slot, hash, List.of(TX0));
                persisted.set(true);
                return true;
              });
      fold.setFoldObserver(progress);
      Thread adopting = adopt(s, fold);

      ChainSyncMessage.RollForward f =
          (ChainSyncMessage.RollForward) mux.channel(5).receive(ChainSync::decode);
      assertTrue(persisted.get(), "served once the closure was held");
      byte[] expected = cat(hex("820882"), s.certRb().header(), hex("8381"), TX0, CERT, hex("f6"));
      assertEquals(
          HEX.formatHex(new CborWriter().writeCborInCbor(expected).toByteArray()),
          HEX.formatHex(f.header()));
      adopting.join();
      assertEquals(0, stats.endedCount(CertRbWithoutEbTxs.Reason.EB_TXS_UNAVAILABLE));
      assertEquals(1, stats.servedCount(), "the serve timer recorded it");
      assertTrue(stats.prometheus().contains("bean_n2c_certrb_closure_lookup_micros_count 1"));
      mux.close();
    } finally {
      Files.deleteIfExists(socket);
    }
  }

  /**
   * CN26 (OWNER 2026-12-06, supersedes the body-only concession this test used to pin): a CertRB
   * whose closure no source has is HELD. The fold throws, {@code persistFollowedBlock} rolls the
   * chain store back to the parent, and the fold never reports the block as finished, so the N2C
   * server is never told the block was folded and the block is not on the chain it serves.
   */
  @Test
  @Timeout(60)
  void anUnobtainableClosureHoldsTheCertRbAndTheChainStoreRollsBack() throws Exception {
    Setup s = setup();
    CertRbFoldProgress progress = new CertRbFoldProgress();
    try (EbTxStore store = new EbTxStore(dir.resolve("eb-txs"))) {
      // No source has the closure: the fold holds the block after its (short) budget.
      EbFoldingBlockSink fold = fold(s.db(), store, (slot, hash) -> false);
      fold.setFoldObserver(progress);
      java.util.concurrent.atomic.AtomicReference<RuntimeException> held =
          new java.util.concurrent.atomic.AtomicReference<>();
      Thread adopting =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      NodeFollower.persistFollowedBlock(
                          s.db(),
                          fold,
                          new LedgerPoint(110, s.certRb().hash()),
                          new ChainDb.Block(
                              1,
                              110,
                              s.certRb().hash(),
                              s.parent().hash(),
                              ns8(s.certRb()),
                              s.certRb().block()),
                          s.certRb().block());
                    } catch (RuntimeException e) {
                      held.set(e);
                    }
                  });
      adopting.join();

      assertTrue(
          held.get() instanceof com.zw3rk.bean.node.leios.LeiosClosureNotHeldException,
          String.valueOf(held.get()));
      assertFalse(progress.foldedThrough(110), "a held block is not a finished fold");
      assertTrue(
          s.db().get(s.certRb().hash()).isEmpty(), "the chain store rolled the held block back");
    }
  }

  @Test
  @Timeout(60)
  void withNoFoldReportingTheWaitIsBoundedByTheCap() throws Exception {
    Setup s = setup();
    Path socket = Path.of("/tmp", "cb-w44-race-" + System.nanoTime() + ".sock");
    CertRbFoldProgress progress = new CertRbFoldProgress(); // nothing ever reports here
    N2cCertRbStats stats = new N2cCertRbStats(false);
    try (EbTxStore store = new EbTxStore(dir.resolve("eb-txs"));
        NodeToClientServer server = server(socket, s, store, progress, stats, 1_000)) {
      server.start();
      Mux mux = parkedAtTheTip(socket, s);
      s.db()
          .addBlock(
              new ChainDb.Block(
                  1,
                  110,
                  s.certRb().hash(),
                  s.parent().hash(),
                  ns8(s.certRb()),
                  s.certRb().block()));
      long start = System.nanoTime();
      assertThrows(MuxException.class, () -> mux.channel(5).receive(ChainSync::decode));
      long millis = (System.nanoTime() - start) / 1_000_000;
      assertTrue(millis >= 900, "waited for the closure up to the cap: " + millis);
      // Its own reason: bean cannot tell whether the closure is coming (not upstream's verdict).
      assertEquals(1, stats.endedCount(CertRbWithoutEbTxs.Reason.TIMED_OUT));
      assertEquals(0, stats.endedCount(CertRbWithoutEbTxs.Reason.EB_TXS_UNAVAILABLE));
      mux.close();
    } finally {
      Files.deleteIfExists(socket);
    }
  }

  @Test
  void aBlockTheFoldFinishedBeforeAnswersAtOnce() throws Exception {
    Setup s = setup();
    CertRbFoldProgress progress = new CertRbFoldProgress();
    progress.folded(new LedgerPoint(200, new byte[32])); // e.g. the point the fold resumed at
    try (EbTxStore store = new EbTxStore(dir.resolve("eb-txs"))) {
      long start = System.nanoTime();
      assertTrue(lookup(store, progress, h -> true, start + 60_000_000_000L).isEmpty());
      assertTrue((System.nanoTime() - start) / 1_000_000 < 5_000, "no wait for history");
      store.put(100, EB, List.of(TX0));
      assertArrayEquals(
          TX0, lookup(store, progress, h -> true, System.nanoTime()).orElseThrow().get(0));
      // A rollback below the CertRB makes it unfinished again.
      progress.rolledBack(new LedgerPoint(105, new byte[32]));
      assertFalse(progress.foldedThrough(110));
    }
  }

  /**
   * Re-review L3: the seed is the slot the fold resumes at, not a block: a resume point that is no
   * stored block (an overlay ahead of the chain store, a snapshot anchor) still marks history, and
   * a realign below it (EbFoldingBlockSink.realignTo, REALIGN_TO_TIP) un-marks what will be folded
   * again.
   */
  @Test
  void theResumeSeedIsASlotAndARealignLowersIt() throws Exception {
    CertRbFoldProgress progress = new CertRbFoldProgress();
    progress.resumedAt(200);
    assertTrue(progress.foldedThrough(110, h -> false), "history, whatever chain the hash is on");
    Setup s = setup();
    try (EbTxStore store = new EbTxStore(dir.resolve("eb-txs"))) {
      BlockSink rewinding =
          new BlockSink() {
            @Override
            public void applyBlock(LedgerPoint p, byte[] raw) {}

            @Override
            public void rollbackTo(LedgerPoint p) {}

            @Override
            public boolean realignTo(LedgerPoint resumePoint) {
              return true; // the overlay rewound its applied point
            }
          };
      EbFoldingBlockSink fold =
          new EbFoldingBlockSink(
              rewinding,
              (slot, hash) -> store.get(slot, hash),
              FoldSinkStage.parentAnnouncement(s.db()),
              100,
              EbFoldingBlockSink.ClosureFetcher.NONE);
      fold.setFoldObserver(progress);
      assertTrue(fold.realignTo(new LedgerPoint(100, s.parent().hash())));
      assertFalse(progress.foldedThrough(110), "above the realign point it will be folded again");
      assertTrue(progress.foldedThrough(100));
    }
    // With no UTxO overlay the seed falls back to the fold's applied point, then the chain tip.
    Setup t = s;
    BlockSink noPoint =
        new BlockSink() {
          @Override
          public void applyBlock(LedgerPoint p, byte[] raw) {}

          @Override
          public void rollbackTo(LedgerPoint p) {}
        };
    assertEquals(100, FoldSinkStage.foldResumeSlot(null, noPoint, t.db()));
    assertEquals(Long.MIN_VALUE, FoldSinkStage.foldResumeSlot(null, noPoint, null));
  }

  /**
   * Re-review L2 (the reviewer's probe A): a client that leaves while the server waits for a
   * CertRB's closure must not keep the server waiting to the cap, and nothing is counted for it.
   */
  @Test
  @Timeout(60)
  void aClientThatLeavesDuringTheWaitEndsItQuietly() throws Exception {
    Setup s = setup();
    Path socket = Path.of("/tmp", "cb-w44-left-" + System.nanoTime() + ".sock");
    CertRbFoldProgress progress = new CertRbFoldProgress();
    progress.folded(new LedgerPoint(100, s.parent().hash())); // the fold has not reached 110
    N2cCertRbStats stats = new N2cCertRbStats(true);
    try (EbTxStore store = new EbTxStore(dir.resolve("eb-txs"));
        NodeToClientServer server = server(socket, s, store, progress, stats, 3_000)) {
      server.start();
      Mux mux = parkedAtTheTip(socket, s);
      s.db()
          .addBlock(
              new ChainDb.Block(
                  1,
                  110,
                  s.certRb().hash(),
                  s.parent().hash(),
                  ns8(s.certRb()),
                  s.certRb().block()));
      Thread.sleep(200); // the server is now waiting for the fold
      long left = System.nanoTime();
      mux.close();
      // The lookup ends within a recheck of the client leaving, long before the 3 s cap.
      long deadline = left + 2_000_000_000L;
      while (stats.lookupCount() == 0 && System.nanoTime() < deadline) {
        Thread.sleep(20);
      }
      assertEquals(1, stats.lookupCount(), "the wait ended");
      assertTrue((System.nanoTime() - left) / 1_000_000 < 2_000, "well before the 3 s cap");
      Thread.sleep(3_000); // past the cap
      for (CertRbWithoutEbTxs.Reason r : CertRbWithoutEbTxs.Reason.values()) {
        assertEquals(0, stats.endedCount(r), "nothing counted for a gone client: " + r);
      }
    } finally {
      Files.deleteIfExists(socket);
    }
  }

  /**
   * Re-review L1 (the reviewer's probe B): the fold parks the CertRB (its apply throws), the
   * follower drops it from the chain. The client is not left waiting to the cap and then
   * disconnected; the server answers its request from the chain as it now is (here: keep waiting at
   * the tip), and the CertRB goes out once it is adopted again with its closure.
   */
  @Test
  @Timeout(60)
  void aParkedCertRbLeavesTheChainAndTheClientIsAnsweredFromTheNewChain() throws Exception {
    Setup s = setup();
    Path socket = Path.of("/tmp", "cb-w44-park-" + System.nanoTime() + ".sock");
    CertRbFoldProgress progress = new CertRbFoldProgress();
    progress.folded(new LedgerPoint(100, s.parent().hash()));
    N2cCertRbStats stats = new N2cCertRbStats(false);
    try (EbTxStore store = new EbTxStore(dir.resolve("eb-txs"));
        NodeToClientServer server = server(socket, s, store, progress, stats, 2_000)) {
      server.start();
      Mux mux = parkedAtTheTip(socket, s);
      java.util.concurrent.CompletableFuture<Object> next =
          java.util.concurrent.CompletableFuture.supplyAsync(
              () -> mux.channel(5).receive(ChainSync::decode),
              java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
      BlockSink parking =
          new BlockSink() {
            @Override
            public void applyBlock(LedgerPoint p, byte[] raw) {
              try {
                Thread.sleep(300);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              throw new IllegalStateException("LEIOS ENFORCE PARK (test)");
            }

            @Override
            public void rollbackTo(LedgerPoint p) {
              progress.rolledBack(p);
            }
          };
      assertThrows(IllegalStateException.class, () -> adoptInline(s, parking));
      assertFalse(s.db().contains(s.certRb().hash()), "the follower dropped the parked CertRB");
      Thread.sleep(3_000); // past the 2 s cap
      assertFalse(next.isDone(), "the client is still waiting at the tip, not disconnected");
      for (CertRbWithoutEbTxs.Reason r : CertRbWithoutEbTxs.Reason.values()) {
        assertEquals(0, stats.endedCount(r), "nothing counted: " + r);
      }
      // The follower retries and this time the fold has the closure.
      EbFoldingBlockSink fold =
          fold(
              s.db(),
              store,
              (slot, hash) -> {
                store.put(slot, hash, List.of(TX0));
                return true;
              });
      fold.setFoldObserver(progress);
      adoptInline(s, fold);
      ChainSyncMessage.RollForward f =
          (ChainSyncMessage.RollForward) next.get(10, java.util.concurrent.TimeUnit.SECONDS);
      byte[] expected = cat(hex("820882"), s.certRb().header(), hex("8381"), TX0, CERT, hex("f6"));
      assertEquals(
          HEX.formatHex(new CborWriter().writeCborInCbor(expected).toByteArray()),
          HEX.formatHex(f.header()));
      mux.close();
    } finally {
      Files.deleteIfExists(socket);
    }
  }

  /** The CertRB adopted on this thread, as the follower does. */
  private static void adoptInline(Setup s, BlockSink fold) {
    NodeFollower.persistFollowedBlock(
        s.db(),
        fold,
        new LedgerPoint(110, s.certRb().hash()),
        new ChainDb.Block(
            1, 110, s.certRb().hash(), s.parent().hash(), ns8(s.certRb()), s.certRb().block()),
        s.certRb().block());
  }

  /**
   * The reorg path stores the new branch before it rolls the fold back ({@code switchToFork}, then
   * {@code sink.rollbackTo}). In that gap the fold's last block, above the new CertRB's slot, is on
   * the displaced branch: it must not count as having finished the new CertRB.
   */
  @Test
  void aFoldOnTheDisplacedBranchHasNotFinishedTheNewBranchesCertRb() throws Exception {
    byte[] displaced = filled(32, 0xD1);
    byte[] selected = filled(32, 0x5E);
    java.util.function.Predicate<byte[]> onChain = h -> Arrays.equals(h, selected);
    CertRbFoldProgress progress = new CertRbFoldProgress();
    progress.folded(new LedgerPoint(120, displaced)); // the old branch's tip, folded
    assertFalse(progress.foldedThrough(110, onChain), "the old branch does not count");
    try (EbTxStore store = new EbTxStore(dir.resolve("eb-txs"))) {
      long start = System.nanoTime();
      Thread later =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      Thread.sleep(500);
                    } catch (InterruptedException e) {
                      return;
                    }
                    progress.rolledBack(new LedgerPoint(100, selected)); // the reorg's rollback
                    store.put(100, EB, List.of(TX0)); // then the new branch's fold gets it
                    progress.folded(new LedgerPoint(110, selected));
                  });
      assertArrayEquals(
          TX0,
          lookup(store, progress, onChain, start + 30_000_000_000L).orElseThrow().get(0),
          "waited through the reorg gap for the new branch's fold");
      later.join();
      assertTrue(progress.foldedThrough(110, onChain));
    }
  }

  private static byte[] hex(String s) {
    return HEX.parseHex(s);
  }

  private static byte[] cat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.writeBytes(p);
    }
    return out.toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
