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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.NodeFollower;
import com.zw3rk.bean.node.SettledSinkReplay;
import com.zw3rk.bean.node.localclient.SnapshotUtxoLsm;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression — fast-restart RCA <b>part 2</b>: the last-{@code k} VOLATILE window must resume from
 * LOCAL DISK, not be network-re-followed (lode/research/consensus/fast-restart-rca.md; live: ZW3RK
 * mainnet producer, 2026-07-20).
 *
 * <p><b>What {@code #18} left.</b> {@link SettledSinkReplay} (issue #18) replays the local SETTLED
 * chain into the sink, so the follow no longer re-fetches the settled residue. But the ≤{@code k}
 * volatile fragment lived in memory only and was discarded on close, so the chain store came back at
 * the SETTLED tip ({@code live − k}); the follow then re-fetched the whole last-{@code k} window over
 * the network (~20 slots/s ⇒ ~36 min on mainnet). That was the dominant residual restart cost.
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

    // ---- run 1: follow four blocks, settle 0,1 to disk, keep 2,3 volatile, then close (persist) ---
    // The ChainDb owns (and closes) the ImmutableDb, so it is not separately managed here.
    Point volatileTip;
    try (ChainDb db =
        new ChainDb(new ImmutableDb(dir.resolve("immutable")), K, dir.resolve("volatile-fragment"))) {
      for (int n = 0; n < 4; n++) {
        db.addBlock(
            new ChainDb.Block(
                n, 101L + n, hashFor(n + 1), hashFor(n), bareHeader(), conwayBlock(txBody())));
      }
      db.awaitSettled();
      assertEquals(1L, db.settledTip().orElseThrow().blockNo(), "blocks 0,1 settled to the ImmutableDb");
      volatileTip = db.tip().map(b -> Point.at(b.slotNo(), b.hash())).orElseThrow();
      assertEquals(104L, volatileTip.slotNo(), "the volatile tip is block 3 at slot 104");
    } // close() persists the ≤k volatile fragment [block 2, block 3]

    // ---- control: a "node that never restarted" folds the same four blocks continuously ----------
    LedgerPoint continuousTip;
    try (RawUtxoStore base = RawUtxoStore.build(dir.resolve("cbase"), List.<RawUtxoStore.Entry>of().iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("coverlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm cont = new SnapshotUtxoLsm(null, NET, base, overlay, snapshot, 16, 8, null);
      for (int n = 0; n < 4; n++) {
        cont.applyBlock(new LedgerPoint(101L + n, hashFor(n + 1)), conwayBlock(txBody()));
      }
      continuousTip = cont.currentPoint();
      assertEquals(104L, continuousTip.slot(), "the continuous fold reaches slot 104");
    }

    // ---- run 2: restart — reopen the chain store (reloads the sidecar) and replay from disk -------
    try (ChainDb db =
            new ChainDb(new ImmutableDb(dir.resolve("immutable")), K, dir.resolve("volatile-fragment"));
        RawUtxoStore base = RawUtxoStore.build(dir.resolve("rbase"), List.<RawUtxoStore.Entry>of().iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("roverlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      // The sidecar reloaded the volatile window, so the chain store resumes at the VOLATILE tip.
      Point chainDbTip = db.tip().map(b -> Point.at(b.slotNo(), b.hash())).orElseThrow();
      assertEquals(104L, chainDbTip.slotNo(), "restart resumes the chain store at the volatile tip");
      assertArrayEquals(
          volatileTip.hash(), chainDbTip.hash(), "and it is byte-exactly the pre-restart tip");

      // The producer sink is fresh-folded to the snapshot (#157). Before the replay the follow would
      // resume at the SNAPSHOT — re-fetching everything over the network.
      SnapshotUtxoLsm sink = new SnapshotUtxoLsm(null, NET, base, overlay, snapshot, 16, 8, null);
      Point beforeResume =
          NodeFollower.resumeFor(true, chainDbTip, Optional.ofNullable(sink.currentPoint()), snapshotPoint);
      assertEquals(100L, beforeResume.slotNo(), "pre-replay: the follow would resume at the snapshot");

      // The fix: SettledSinkReplay folds the WHOLE local chain — settled residue [0,1] AND the
      // reloaded volatile window [2,3] — advancing the sink to the volatile tip at disk speed.
      long folded = SettledSinkReplay.rebuild(db, sink, sink.currentPoint());
      assertEquals(4L, folded, "all four local blocks are replayed from disk (not just the settled 2)");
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
          NodeFollower.resumeFor(true, chainDbTip, Optional.ofNullable(sink.currentPoint()), snapshotPoint);
      assertEquals(
          104L,
          afterResume.slotNo(),
          "post-replay: the follow resumes at the VOLATILE tip — the ~36-min last-k re-follow is"
              + " eliminated");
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

    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), K)) { // NO sidecar path
      for (int n = 0; n < 4; n++) {
        db.addBlock(
            new ChainDb.Block(
                n, 101L + n, hashFor(n + 1), hashFor(n), bareHeader(), conwayBlock(txBody())));
      }
      db.awaitSettled();
    } // close() discards the volatile fragment (no sidecar)

    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), K);
        RawUtxoStore base = RawUtxoStore.build(dir.resolve("rbase"), List.<RawUtxoStore.Entry>of().iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("roverlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      Point chainDbTip = db.tip().map(b -> Point.at(b.slotNo(), b.hash())).orElseThrow();
      assertEquals(102L, chainDbTip.slotNo(), "without the sidecar the chain store comes back at the settled tip");
      SnapshotUtxoLsm sink = new SnapshotUtxoLsm(null, NET, base, overlay, snapshot, 16, 8, null);
      long folded = SettledSinkReplay.rebuild(db, sink, sink.currentPoint());
      assertEquals(2L, folded, "only the settled residue [0,1] is on disk to replay");
      assertEquals(102L, sink.currentPoint().slot(), "the sink stops at the settled tip");
      Point afterResume =
          NodeFollower.resumeFor(true, chainDbTip, Optional.ofNullable(sink.currentPoint()), snapshotPoint);
      assertEquals(
          102L,
          afterResume.slotNo(),
          "the last-k volatile window [102,104] would still be network-re-followed (#18 residual)");
    }
  }

  // ---- fixtures (Regression_fast_restart_local_replay_not_network_refollow pattern) --------------

  private static byte[] conwayBlock(byte[] txBody) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(bareHeader())
        .writeArrayHeader(1)
        .writeEncoded(txBody)
        .writeArrayHeader(1)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  private static byte[] bareHeader() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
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

  /** transaction_body { 0: inputs (empty), 1: outputs (empty) } — a certless, spendless link body. */
  private static byte[] txBody() {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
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
