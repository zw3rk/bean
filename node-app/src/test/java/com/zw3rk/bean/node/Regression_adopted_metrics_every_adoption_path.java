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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotBundleLoader;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.bench.StageTimer;
import com.zw3rk.bean.node.perf.LiveMetrics;
import com.zw3rk.bean.node.perf.MetricsServer;
import com.zw3rk.bean.storage.ChainDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (external mainnet relay report): a relay booted from a Mithril snapshot followed the
 * chain to the tip ({@code cardano-cli query tip} showed it), yet {@code bean_last_adopted_slot}
 * stayed {@code -1} and {@code bean_blocks_adopted_total} stayed {@code 0}.
 *
 * <p>Both series are fed by {@code bean.block.Adopted}, which only the single-peer follower used to
 * emit. The documented relay runs {@code --peers ... --ledger-peers}, so every block arrives
 * through the multi-peer commit ({@link ChainDbReorgExecutor} over {@code
 * ChainDb.switchToForkGuarded}) or the settled catch-up stage ({@code ChainDb.addBlock}), and the
 * forge appends with {@code ChainDb.addBlockTimed}; none of them emitted it. The fix emits it once,
 * at the chain store's adoption seam, so each case below drives the store the full node opens
 * ({@link FullNodeMain#openChainDb}) through the exact call that path makes, with the live metrics
 * consumer {@code ServeStage} starts.
 *
 * <p>Upstream parity (cardano-node 11.0.1 {@code Tracers/ChainDB.hs}): {@code slotNum}/{@code
 * blockNum} are set only by {@code AddedToCurrentChain}/{@code SwitchedToAFork}; initial chain
 * selection sets nothing. So after a restart the gauge stays unset until the next adoption, then
 * reads that adoption's tip.
 */
final class Regression_adopted_metrics_every_adoption_path {

  private static final int PRODUCTION_K =
      com.zw3rk.bean.consensus.ConsensusConstants.MAINNET_SECURITY_PARAM_K;

  private static final NetworkTarget PREVIEW = NetworkTarget.resolve("preview");

  private static final long WAIT_MILLIS = 20_000L;

  private static final List<byte[]> EMPTY_BODY =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  private static final BlockSink NO_OP_SINK =
      new BlockSink() {
        @Override
        public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

        @Override
        public void rollbackTo(LedgerPoint point) {}
      };

  /** RED before the fix: the multi-peer, catch-up and forge adoptions never reach /metrics. */
  @Test
  void relayAdoptionsThroughCatchUpMultiPeerAndForgeReachTheScrape(@TempDir Path dir)
      throws Exception {
    byte[] snapshotHash = filled(32, 0x21);
    SnapshotBundleLoader.Bundle snapshot = snapshot(dir, 99, 100, snapshotHash);
    ChainDb.Block b100 = block(100, 101, snapshotHash, 0);
    ChainDb.Block b101 = block(101, 102, b100.hash(), 0);
    ChainDb.Block b102 = block(102, 103, b101.hash(), 0);
    ChainDb.Block b103 = block(103, 104, b102.hash(), 0);
    // A competing branch off b101 that replaces b102/b103 and grows one block further.
    ChainDb.Block f102 = block(102, 103, b101.hash(), 1);
    ChainDb.Block f103 = block(103, 104, f102.hash(), 1);
    ChainDb.Block f104 = block(104, 105, f103.hash(), 1);
    Map<String, ChainDb.Block> bodies = new ConcurrentHashMap<>();
    for (ChainDb.Block b : List.of(b101, b102, f102, f103, f104)) {
      bodies.put(HexFormat.of().formatHex(b.hash()), b);
    }

    try (ChainDb chainDb = open(dir, snapshot);
        LiveMetrics metrics = new LiveMetrics(2048, PREVIEW.magic())) {
      metrics.start();
      ChainDbReorgExecutor multiPeer =
          new ChainDbReorgExecutor(
              chainDb, new ReorgCoordinator(chainDb, NO_OP_SINK), builder(bodies));

      // Settled catch-up stage (ResidueLedgerStore) appends with ChainDb.addBlock.
      assertTrue(chainDb.addBlock(b100));
      // Multi-peer follower: a forward extend committed through the reorg executor.
      assertEquals(
          ChainSelection.Outcome.SWITCHED,
          multiPeer.executeReport(b100.hash(), headers(b101, b102)).outcome());
      // Forge (ForgeLoop) appends with addBlockTimed.
      assertTrue(chainDb.addBlockTimed(b103, new long[ChainDb.TIMED_LEN]));
      // Multi-peer fork switch: rolls b102/b103 off and adopts f102..f104.
      assertEquals(
          ChainSelection.Outcome.SWITCHED,
          multiPeer.executeReport(b101.hash(), headers(b101, f102, f103, f104)).outcome());
      assertEquals(105, chainDb.tip().orElseThrow().slotNo(), "the store reached the fork tip");

      LiveMetrics.Snapshot s = awaitSnapshot(metrics, x -> x.adoptedCount() >= 7);
      assertEquals(
          7,
          s.adoptedCount(),
          "bean_blocks_adopted_total counts every adopted block on every path: "
              + MetricsServer.summaryLine(s));
      assertEquals(
          105,
          s.lastAdoptedSlot(),
          "bean_last_adopted_slot is the tip the last adoption made: "
              + MetricsServer.summaryLine(s));

      // Negative control: a block that does not link is not adopted and not counted.
      assertFalse(chainDb.addBlock(block(200, 201, filled(32, 0x7e), 0)));
      Thread.sleep(1_500L); // a JFR flush period, so a wrongly emitted event would have landed
      assertEquals(7, metrics.snapshot().adoptedCount(), "a refused append is never counted");
    }
  }

  /** Positive control: the single-peer follower, which always worked, still counts once. */
  @Test
  void singlePeerAdoptionStillCountsExactlyOnce(@TempDir Path dir) throws Exception {
    byte[] snapshotHash = filled(32, 0x21);
    SnapshotBundleLoader.Bundle snapshot = snapshot(dir, 99, 100, snapshotHash);
    ChainDb.Block b100 = block(100, 101, snapshotHash, 0);
    try (ChainDb chainDb = open(dir, snapshot);
        LiveMetrics metrics = new LiveMetrics(2048, PREVIEW.magic())) {
      metrics.start();
      BlockView view = BlockView.decode(b100.body());
      NodeFollower.adoptDecodedBlock(
          PREVIEW.magic(),
          chainDb,
          NO_OP_SINK,
          null,
          null,
          b100.header(),
          new NodeFollower.DecodedBlock(view, ConwayBlockBody.decode(view.bodySegments())),
          StageTimer.NOOP);
      LiveMetrics.Snapshot s = awaitSnapshot(metrics, x -> x.adoptedCount() >= 1);
      Thread.sleep(1_500L); // let a duplicate emission land, if there were one
      s = metrics.snapshot();
      assertEquals(1, s.adoptedCount(), "one adoption, one count: " + MetricsServer.summaryLine(s));
      assertEquals(101, s.lastAdoptedSlot());
    }
  }

  /**
   * Restart from a checkpoint: the resumed tip is not an adoption (cardano-node sets nothing on
   * initial chain selection either), so the series read unset until the next block, then that
   * block's tip — never the stale pre-restart value and never stuck at -1.
   */
  @Test
  void restartReadsUnsetUntilTheNextAdoptionThenTheNewTip(@TempDir Path dir) throws Exception {
    byte[] snapshotHash = filled(32, 0x21);
    SnapshotBundleLoader.Bundle snapshot = snapshot(dir, 99, 100, snapshotHash);
    ChainDb.Block b100 = block(100, 101, snapshotHash, 0);
    ChainDb.Block b101 = block(101, 102, b100.hash(), 0);
    ChainDb.Block b102 = block(102, 103, b101.hash(), 0);
    try (ChainDb first = open(dir, snapshot)) {
      assertTrue(first.addBlock(b100));
      assertTrue(first.addBlock(b101));
    }
    try (ChainDb resumed = open(dir, snapshot);
        LiveMetrics metrics = new LiveMetrics(2048, PREVIEW.magic())) {
      metrics.start();
      assertEquals(102, resumed.tip().orElseThrow().slotNo(), "the restart resumed its tip");
      Thread.sleep(1_500L); // a recovered block emitting an event would have landed by now
      LiveMetrics.Snapshot boot = metrics.snapshot();
      assertEquals(0, boot.adoptedCount(), "recovering the volatile suffix adopts nothing");
      assertEquals(-1, boot.lastAdoptedSlot(), "unset until the next adoption, as upstream");

      assertTrue(resumed.addBlock(b102));
      LiveMetrics.Snapshot s = awaitSnapshot(metrics, x -> x.adoptedCount() >= 1);
      assertEquals(1, s.adoptedCount(), MetricsServer.summaryLine(s));
      assertEquals(103, s.lastAdoptedSlot(), "the first adoption after restart sets the tip");
    }
  }

  // --- fixtures ---------------------------------------------------------------------------------

  private static ChainDb open(Path dir, SnapshotBundleLoader.Bundle snapshot) {
    return FullNodeMain.openChainDb(dir, null, PREVIEW, snapshot, false, PRODUCTION_K);
  }

  private static LiveMetrics.Snapshot awaitSnapshot(
      LiveMetrics metrics, Predicate<LiveMetrics.Snapshot> done) throws InterruptedException {
    long deadline = System.currentTimeMillis() + WAIT_MILLIS;
    LiveMetrics.Snapshot s = metrics.snapshot();
    while (!done.test(s) && System.currentTimeMillis() < deadline) {
      Thread.sleep(100L);
      s = metrics.snapshot();
    }
    return s;
  }

  private static ChainDbReorgExecutor.BranchBuilder builder(Map<String, ChainDb.Block> bodies) {
    return headers -> {
      List<ReorgCoordinator.ForkBlock> out = new ArrayList<>();
      for (BlockHeader h : headers) {
        ChainDb.Block b = bodies.get(HexFormat.of().formatHex(h.headerHash()));
        if (b == null) {
          return Optional.empty();
        }
        out.add(new ReorgCoordinator.ForkBlock(b, new LedgerPoint(b.slotNo(), b.hash()), b.body()));
      }
      return Optional.of(out);
    };
  }

  private static List<BlockHeader> headers(ChainDb.Block... blocks) {
    List<BlockHeader> out = new ArrayList<>(blocks.length);
    for (ChainDb.Block b : blocks) {
      out.add(BlockHeader.decode(b.header()));
    }
    return out;
  }

  private static SnapshotBundleLoader.Bundle snapshot(
      Path dir, long blockNo, long slot, byte[] hash) throws Exception {
    Path state = Files.write(dir.resolve("state"), headerState(blockNo, slot, hash));
    return NodeBootstrap.loadSnapshotBundle(state, null, true);
  }

  private static byte[] headerState(long blockNo, long slot, byte[] hash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(Era.CONWAY.telescopeIndex())
        .writeArrayHeader(3)
        .writeUInt(slot)
        .writeBytes(hash)
        .writeUInt(blockNo)
        .toByteArray();
  }

  /** A linked, body-hash-correct Conway block; {@code variant} makes a distinct fork sibling. */
  private static ChainDb.Block block(long blockNo, long slot, byte[] prevHash, int variant) {
    byte[] bareHeader = bareHeader(blockNo, slot, prevHash, variant);
    byte[] ns8Header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(Era.CONWAY.telescopeIndex())
            .writeCborInCbor(bareHeader)
            .toByteArray();
    CborWriter body =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(1 + EMPTY_BODY.size())
            .writeEncoded(bareHeader);
    EMPTY_BODY.forEach(body::writeEncoded);
    BlockHeader decoded = BlockHeader.decode(ns8Header);
    return new ChainDb.Block(
        decoded.blockNo(),
        decoded.slot(),
        decoded.headerHash(),
        decoded.prevHash(),
        ns8Header,
        body.toByteArray());
  }

  private static byte[] bareHeader(long blockNo, long slot, byte[] prevHash, int variant) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeBytes(prevHash)
        .writeBytes(filled(32, 0x11 + variant))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(4)
        .writeBytes(bodyHash())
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

  private static byte[] bodyHash() {
    byte[] concatenated = new byte[EMPTY_BODY.size() * 32];
    for (int i = 0; i < EMPTY_BODY.size(); i++) {
      System.arraycopy(Blake2b.hash256(EMPTY_BODY.get(i)), 0, concatenated, i * 32, 32);
    }
    return Blake2b.hash256(concatenated);
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
