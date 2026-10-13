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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.FullNodeRecoveryValidationTestSupport;
import com.zw3rk.bean.node.NodeFollower;
import com.zw3rk.bean.node.SettledSinkReplay;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression — fast-restart RCA <b>part 2</b>: the last-{@code k} VOLATILE window must resume from
 * LOCAL DISK, not be network-re-followed (lode/research/consensus/fast-restart-rca.md; live: the
 * mainnet producer, 2026-07-20).
 *
 * <p><b>What {@code #18} left.</b> {@link SettledSinkReplay} (issue #18) replays the local SETTLED
 * chain into the sink, so the follow no longer re-fetches the settled residue. But the ≤{@code k}
 * volatile fragment lived in memory only and was discarded on close, so the chain store came back
 * at the SETTLED tip ({@code live − k}); the follow then re-fetched the whole last-{@code k} window
 * over the network (~20 slots/s ⇒ ~36 min on mainnet). That was the dominant residual restart cost.
 *
 * <p><b>The fix.</b> {@link ChainDb} now persists the volatile fragment on close and reloads it on
 * open (the {@code volatile-fragment} sidecar). The reloaded window is on local disk, so {@link
 * SettledSinkReplay} — which walks the WHOLE chain store — folds it too, advancing the sink to the
 * VOLATILE tip. {@link NodeFollower#resumeFor} then returns the volatile tip, so the follow fetches
 * only blocks minted during downtime.
 *
 * <p>This pins the extension of #18's replay window from the immutable tip to the volatile tip, and
 * proves byte-identity of the disk-resumed applied tip vs a node that never restarted.
 */
final class Regression_fast_restart_volatile_window_resumed_from_disk {

  private static final int NET = 0;
  private static final int K = 2; // small k: of blocks 0..3, 0,1 settle; 2,3 stay volatile

  @Test
  void volatileWindowResumesFromDiskSoTheReplayReachesTheVolatileTip(@TempDir Path dir)
      throws Exception {
    LedgerPoint snapshot = new LedgerPoint(100L, hashFor(0));
    Point snapshotPoint = Point.at(100L, hashFor(0));

    // ---- run 1: follow four blocks, settle 0,1 to disk, keep 2,3 volatile, then close (persist)
    // ---
    // The ChainDb owns (and closes) the ImmutableDb, so it is not separately managed here.
    List<ChainDb.Block> chain = linkedChain(4);
    Point volatileTip;
    try (ChainDb db = openWithProductionValidator(dir)) {
      for (ChainDb.Block block : chain) {
        db.addBlock(block);
      }
      db.awaitSettled();
      assertEquals(
          1L, db.settledTip().orElseThrow().blockNo(), "blocks 0,1 settled to the ImmutableDb");
      volatileTip = db.tip().map(b -> Point.at(b.slotNo(), b.hash())).orElseThrow();
      assertEquals(104L, volatileTip.slotNo(), "the volatile tip is block 3 at slot 104");
    } // close() persists the ≤k volatile fragment [block 2, block 3]

    // ---- control: a "node that never restarted" folds the same four blocks continuously
    // ----------
    LedgerPoint continuousTip;
    try (RawUtxoStore base =
            RawUtxoStore.build(dir.resolve("cbase"), List.<RawUtxoStore.Entry>of().iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("coverlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm cont = new SnapshotUtxoLsm(null, NET, base, overlay, snapshot, 16, 8, null);
      for (ChainDb.Block block : chain) {
        cont.applyBlock(new LedgerPoint(block.slotNo(), block.hash()), block.body());
      }
      continuousTip = cont.currentPoint();
      assertEquals(104L, continuousTip.slot(), "the continuous fold reaches slot 104");
    }

    // ---- run 2: restart — reopen the chain store (reloads the sidecar) and replay from disk
    // -------
    try (ChainDb db = openWithProductionValidator(dir);
        RawUtxoStore base =
            RawUtxoStore.build(dir.resolve("rbase"), List.<RawUtxoStore.Entry>of().iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("roverlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      // The sidecar reloaded the volatile window, so the chain store resumes at the VOLATILE tip.
      Point chainDbTip = db.tip().map(b -> Point.at(b.slotNo(), b.hash())).orElseThrow();
      assertEquals(
          104L, chainDbTip.slotNo(), "restart resumes the chain store at the volatile tip");
      assertArrayEquals(
          volatileTip.hash(), chainDbTip.hash(), "and it is byte-exactly the pre-restart tip");

      // The producer sink is fresh-folded to the snapshot (#157). Before the replay the follow
      // would
      // resume at the SNAPSHOT — re-fetching everything over the network.
      SnapshotUtxoLsm sink = new SnapshotUtxoLsm(null, NET, base, overlay, snapshot, 16, 8, null);
      Point beforeResume =
          NodeFollower.resumeFor(
              true, chainDbTip, Optional.ofNullable(sink.currentPoint()), snapshotPoint);
      assertEquals(
          100L, beforeResume.slotNo(), "pre-replay: the follow would resume at the snapshot");

      // The fix: SettledSinkReplay folds the WHOLE local chain — settled residue [0,1] AND the
      // reloaded volatile window [2,3] — advancing the sink to the volatile tip at disk speed.
      long folded = SettledSinkReplay.rebuild(db, sink, sink.currentPoint());
      assertEquals(
          4L, folded, "all four local blocks are replayed from disk (not just the settled 2)");
      assertEquals(104L, sink.currentPoint().slot(), "the sink advanced to the VOLATILE tip");
      // Byte-identical to the node that never restarted: same applied tip (slot + hash).
      assertEquals(continuousTip.slot(), sink.currentPoint().slot());
      assertArrayEquals(
          continuousTip.hash(),
          sink.currentPoint().hash(),
          "the disk-resumed applied tip is byte-identical to a node that never restarted");

      // After the replay the follow resumes at the VOLATILE tip — the last-k window is NOT
      // network-re-followed; only blocks minted during downtime are fetched.
      Point afterResume =
          NodeFollower.resumeFor(
              true, chainDbTip, Optional.ofNullable(sink.currentPoint()), snapshotPoint);
      assertEquals(
          104L,
          afterResume.slotNo(),
          "post-replay: the follow resumes at the VOLATILE tip — the ~36-min last-k re-follow is"
              + " eliminated");
    }
  }

  @Test
  void legacyBvf1WindowStillResumesThroughTheProductionValidator(@TempDir Path dir)
      throws Exception {
    List<ChainDb.Block> chain = linkedChain(4);
    byte[] settledAnchor;
    try (ChainDb db = openWithProductionValidator(dir)) {
      for (ChainDb.Block block : chain) {
        db.addBlock(block);
      }
      db.awaitSettled();
      settledAnchor = db.settledTip().orElseThrow().hash();
      assertEquals(1L, db.settledTip().orElseThrow().blockNo());
      assertEquals(104L, db.tip().orElseThrow().slotNo());
    }

    writeLegacyBvf1(
        dir.resolve("volatile-fragment"), settledAnchor, List.of(chain.get(2), chain.get(3)));

    try (ChainDb db = openWithProductionValidator(dir)) {
      assertEquals(
          104L,
          db.tip().orElseThrow().slotNo(),
          "a BVF1 restart must recover the last-k window, not fall back to the settled tip");
      assertEquals(4L, db.size(), "the whole local chain remains available after BVF1 recovery");
      assertArrayEquals(chain.get(3).body(), db.atNumber(3).orElseThrow().body());
      assertEquals(1L, db.settledTip().orElseThrow().blockNo());
    }
  }

  @Test
  void productionValidatorDiscardsAnInvalidLegacyBvf1SuffixAtomically(@TempDir Path dir)
      throws Exception {
    List<ChainDb.Block> chain = linkedChain(4);
    byte[] settledAnchor;
    try (ChainDb db = openWithProductionValidator(dir)) {
      for (ChainDb.Block block : chain) {
        db.addBlock(block);
      }
      db.awaitSettled();
      settledAnchor = db.settledTip().orElseThrow().hash();
    }

    ChainDb.Block first = chain.get(2);
    ChainDb.Block falseIdentity =
        new ChainDb.Block(
            first.blockNo(),
            first.slotNo(),
            hashFor(99),
            first.prevHash(),
            first.header(),
            first.body());
    writeLegacyBvf1(
        dir.resolve("volatile-fragment"), settledAnchor, List.of(falseIdentity, chain.get(3)));

    try (ChainDb db = openWithProductionValidator(dir)) {
      assertEquals(
          102L,
          db.tip().orElseThrow().slotNo(),
          "one invalid BVF1 block must discard the whole suffix and fall back to settled state");
      assertEquals(2L, db.size());
      assertTrue(db.atNumber(2).isEmpty(), "no prefix of an invalid suffix may be published");
    }
  }

  /**
   * Control: WITHOUT the sidecar (the legacy in-memory-only fragment), the restart resumes at the
   * SETTLED tip and the replay reaches only the settled residue — the exact residual cost #18 left,
   * which this fix removes. Pins that the sidecar is the load-bearing difference.
   */
  @Test
  void withoutTheSidecarTheReplayStopsAtTheSettledTip(@TempDir Path dir) throws Exception {
    LedgerPoint snapshot = new LedgerPoint(100L, hashFor(0));
    Point snapshotPoint = Point.at(100L, hashFor(0));

    try (ChainDb db =
        new ChainDb(new ImmutableDb(dir.resolve("immutable")), K)) { // NO sidecar path
      for (ChainDb.Block block : linkedChain(4)) {
        db.addBlock(block);
      }
      db.awaitSettled();
    } // close() discards the volatile fragment (no sidecar)

    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), K);
        RawUtxoStore base =
            RawUtxoStore.build(dir.resolve("rbase"), List.<RawUtxoStore.Entry>of().iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("roverlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      Point chainDbTip = db.tip().map(b -> Point.at(b.slotNo(), b.hash())).orElseThrow();
      assertEquals(
          102L,
          chainDbTip.slotNo(),
          "without the sidecar the chain store comes back at the settled tip");
      SnapshotUtxoLsm sink = new SnapshotUtxoLsm(null, NET, base, overlay, snapshot, 16, 8, null);
      long folded = SettledSinkReplay.rebuild(db, sink, sink.currentPoint());
      assertEquals(2L, folded, "only the settled residue [0,1] is on disk to replay");
      assertEquals(102L, sink.currentPoint().slot(), "the sink stops at the settled tip");
      Point afterResume =
          NodeFollower.resumeFor(
              true, chainDbTip, Optional.ofNullable(sink.currentPoint()), snapshotPoint);
      assertEquals(
          102L,
          afterResume.slotNo(),
          "the last-k volatile window [102,104] would still be network-re-followed (#18 residual)");
    }
  }

  // ---- fixtures (Regression_fast_restart_local_replay_not_network_refollow pattern)
  // --------------

  private static ChainDb openWithProductionValidator(Path dir) {
    return new ChainDb(
        new ImmutableDb(dir.resolve("immutable")),
        K,
        dir.resolve("volatile-fragment"),
        FullNodeRecoveryValidationTestSupport.validator());
  }

  /** Encode the historical pre-checksum sidecar exactly as the shipped BVF1 writer did. */
  private static void writeLegacyBvf1(Path file, byte[] anchorHash, List<ChainDb.Block> blocks)
      throws IOException {
    try (DataOutputStream out =
        new DataOutputStream(
            Files.newOutputStream(
                file, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING))) {
      out.writeInt(0x42564631); // "BVF1"
      out.writeInt(1);
      writeLegacyBytes(out, anchorHash);
      out.writeInt(blocks.size());
      for (ChainDb.Block block : blocks) {
        out.writeLong(block.blockNo());
        out.writeLong(block.slotNo());
        writeLegacyBytes(out, block.hash());
        writeLegacyBytes(out, block.header());
        writeLegacyBytes(out, block.body());
      }
    }
  }

  private static void writeLegacyBytes(DataOutputStream out, byte[] bytes) throws IOException {
    out.writeInt(bytes.length);
    out.write(bytes);
  }

  private static List<ChainDb.Block> linkedChain(int count) {
    List<ChainDb.Block> chain = new ArrayList<>(count);
    byte[] prevHash = hashFor(0);
    for (int n = 0; n < count; n++) {
      ChainDb.Block block = linkedBlock(n, 101L + n, prevHash);
      chain.add(block);
      prevHash = block.hash();
    }
    return List.copyOf(chain);
  }

  private static ChainDb.Block linkedBlock(long blockNo, long slot, byte[] prevHash) {
    byte[] txBodies = new CborWriter().writeArrayHeader(1).writeEncoded(txBody()).toByteArray();
    byte[] witnessSets = new CborWriter().writeArrayHeader(1).writeMapHeader(0).toByteArray();
    byte[] auxiliaryData = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] invalidTransactions = new CborWriter().writeArrayHeader(0).toByteArray();
    List<byte[]> bodySegments = List.of(txBodies, witnessSets, auxiliaryData, invalidTransactions);
    int bodySize = bodySegments.stream().mapToInt(segment -> segment.length).sum();
    byte[] bareHeader = bareHeader(blockNo, slot, prevHash, bodySize, bodyHash(bodySegments));
    byte[] ns8Header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(Era.CONWAY.telescopeIndex())
            .writeCborInCbor(bareHeader)
            .toByteArray();
    byte[] block = conwayBlock(bareHeader, bodySegments);
    BlockHeader decoded = BlockHeader.decode(ns8Header);
    return new ChainDb.Block(
        decoded.blockNo(),
        decoded.slot(),
        decoded.headerHash(),
        decoded.prevHash(),
        ns8Header,
        block);
  }

  private static byte[] conwayBlock(byte[] bareHeader, List<byte[]> bodySegments) {
    CborWriter block =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(1 + bodySegments.size())
            .writeEncoded(bareHeader);
    bodySegments.forEach(block::writeEncoded);
    return block.toByteArray();
  }

  private static byte[] bodyHash(List<byte[]> bodySegments) {
    byte[] concatenated = new byte[bodySegments.size() * 32];
    for (int i = 0; i < bodySegments.size(); i++) {
      System.arraycopy(Blake2b.hash256(bodySegments.get(i)), 0, concatenated, i * 32, 32);
    }
    return Blake2b.hash256(concatenated);
  }

  private static byte[] bareHeader(
      long blockNo, long slot, byte[] prevHash, long bodySize, byte[] bodyHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeBytes(prevHash)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(bodySize)
        .writeBytes(bodyHash)
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }

  /**
   * transaction_body { 0: inputs (empty), 1: outputs (empty) } — a certless, spendless link body.
   */
  private static byte[] txBody() {
    // inputs, outputs and a zero fee: the three fields a transaction body must carry to decode
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] hashFor(long n) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (n >>> (8 * i));
    }
    return h;
  }
}
