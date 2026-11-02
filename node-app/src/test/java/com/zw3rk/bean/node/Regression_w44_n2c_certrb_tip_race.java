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
        N2cCertRbClosures.of(s.db(), store, progress, stats, waitMillis),
        stats);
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

  @Test
  @Timeout(60)
  void aConcededClosureEndsTheConnectionOnceTheFoldIsDoneNotAtTheCap() throws Exception {
    Setup s = setup();
    Path socket = Path.of("/tmp", "cb-w44-race-" + System.nanoTime() + ".sock");
    CertRbFoldProgress progress = new CertRbFoldProgress();
    N2cCertRbStats stats = new N2cCertRbStats(false);
    try (EbTxStore store = new EbTxStore(dir.resolve("eb-txs"));
        NodeToClientServer server = server(socket, s, store, progress, stats, 60_000)) {
      server.start();
      Mux mux = parkedAtTheTip(socket, s);
      // No source has the closure: the fold concedes body-only after its (short) budget.
      EbFoldingBlockSink fold = fold(s.db(), store, (slot, hash) -> false);
      fold.setFoldObserver(progress);
      long start = System.nanoTime();
      Thread adopting = adopt(s, fold);

      assertThrows(MuxException.class, () -> mux.channel(5).receive(ChainSync::decode));
      long millis = (System.nanoTime() - start) / 1_000_000;
      adopting.join();
      assertTrue(millis < 30_000, "decided when the fold conceded, not at the 60 s cap: " + millis);
      assertTrue(progress.foldedThrough(110));
      assertEquals(1, stats.endedCount(CertRbWithoutEbTxs.Reason.EB_TXS_UNAVAILABLE));
      assertTrue(
          stats
              .prometheus()
              .contains("bean_n2c_certrb_without_eb_txs_total{reason=\"eb_txs_unavailable\"} 1"));
      assertFalse(stats.prometheus().contains("_micros"), "timers off by default");
      mux.close();
    } finally {
      Files.deleteIfExists(socket);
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
      assertEquals(1, stats.endedCount(CertRbWithoutEbTxs.Reason.EB_TXS_UNAVAILABLE));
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
      assertTrue(
          N2cCertRbClosures.lookup(
                  store, progress, h -> true, 100, EB, 110, start + 60_000_000_000L)
              .isEmpty());
      assertTrue((System.nanoTime() - start) / 1_000_000 < 5_000, "no wait for history");
      store.put(100, EB, List.of(TX0));
      assertArrayEquals(
          TX0,
          N2cCertRbClosures.lookup(store, progress, h -> true, 100, EB, 110, System.nanoTime())
              .orElseThrow()
              .get(0));
      // A rollback below the CertRB makes it unfinished again.
      progress.rolledBack(new LedgerPoint(105, new byte[32]));
      assertFalse(progress.foldedThrough(110));
    }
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
          N2cCertRbClosures.lookup(store, progress, onChain, 100, EB, 110, start + 30_000_000_000L)
              .orElseThrow()
              .get(0),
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
