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

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.NodeFollower;
import com.zw3rk.bean.node.SettledSinkReplay;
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
 * Regression — the ~28-minute producer restart re-fold (lode/research/consensus/fast-restart-rca.md;
 * live: mainnet producer node-1, 2026-07-20).
 *
 * <p><b>The bug.</b> On a snapshot-bootstrapped producer, #157 fresh-folds the UTxO sink to the
 * SNAPSHOT (σ is not persisted, so resuming the overlay ahead of it desyncs σ). The single-peer
 * follow's resume then never starts ahead of the sink — {@link NodeFollower#resumeFor} returns the
 * EARLIER of the chain-store tip and the sink's applied point — so with the sink at the snapshot the
 * follow {@code findIntersect}s at the snapshot and re-fetches the ENTIRE [snapshot, tip] residue
 * over the network (~23 slots/s), even though that settled residue is already on local disk.
 *
 * <p><b>The fix.</b> {@link SettledSinkReplay} replays the local settled chain through the sink on
 * boot, advancing it to the chain-store tip at disk speed. After the replay {@code resumeFor}
 * returns the TIP, so the follow fetches only the small volatile tail — no network re-follow of the
 * settled residue.
 *
 * <p>This pins the exact resume-point flip using the production {@code resumeFor} function: BEFORE
 * the replay it resolves to the snapshot (the bug); AFTER it resolves to the tip (the fix).
 */
final class Regression_fast_restart_local_replay_not_network_refollow {

  private static final int NET = 0;

  @Test
  void resumePointFlipsFromSnapshotToTipAfterLocalReplay(@TempDir Path dir) throws Exception {
    // A snapshot at slot 100; a local settled chain [slot 101, 102] a prior run followed + persisted;
    // the UTxO sink reset to the snapshot (the #157 fresh-fold). This is the live restart shape.
    LedgerPoint snapshot = new LedgerPoint(100L, hashFor(0));
    Point snapshotPoint = Point.at(100L, hashFor(0));

    byte[] fundingOut = conwayTxOut(9);
    byte[] bodyA = txBody(); // certless/spendless link body — resume-point behaviour is UTxO-agnostic
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(new RawUtxoStore.Entry(txid(0xAA), 0, fundingOut)).iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
        ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      db.addBlock(new ChainDb.Block(0, 101L, hashFor(1), hashFor(0), bareHeader(), conwayBlock(bodyA)));
      db.addBlock(new ChainDb.Block(1, 102L, hashFor(2), hashFor(1), bareHeader(), conwayBlock(bodyA)));
      Point chainDbTip = db.tip().map(b -> Point.at(b.slotNo(), b.hash())).orElseThrow();

      SnapshotUtxoLsm sink = new SnapshotUtxoLsm(null, NET, base, overlay, snapshot, 16, 8, null);

      // BEFORE the fix: the sink sits at the snapshot, so the follow would resume at the snapshot —
      // re-fetching the whole [snapshot, tip] residue from the network (the ~28-min re-follow).
      Point beforeResume =
          NodeFollower.resumeFor(
              true,
              chainDbTip,
              Optional.ofNullable(sink.currentPoint()),
              snapshotPoint);
      assertEquals(
          100L,
          beforeResume.slotNo(),
          "pre-replay: the follow resumes at the SNAPSHOT — the whole residue would be re-followed"
              + " from the network (the bug)");

      // Apply the fix: replay the local settled chain into the sink.
      long folded = SettledSinkReplay.rebuild(db, sink, sink.currentPoint());
      assertEquals(2L, folded, "the two local settled blocks are replayed from disk");
      assertEquals(
          102L,
          sink.currentPoint().slot(),
          "the sink advanced to the chain-store tip via the local replay");

      // AFTER the fix: the sink is at the tip, so the follow resumes at the tip — only the volatile
      // tail is fetched from the network. No re-follow of the settled residue.
      Point afterResume =
          NodeFollower.resumeFor(
              true,
              chainDbTip,
              Optional.ofNullable(sink.currentPoint()),
              snapshotPoint);
      assertEquals(
          102L,
          afterResume.slotNo(),
          "post-replay: the follow resumes at the TIP — the settled residue is NOT re-followed"
              + " (the ~28-min network re-fold is eliminated)");
    }
  }

  // ---- fixtures (Regression_wp11 pattern) --------------------------------------------------------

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

  private static byte[] conwayTxOut(int fill) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    java.util.Arrays.fill(addr, 1, 29, (byte) fill);
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(1_000_000L)
        .toByteArray();
  }

  private static byte[] txid(int fill) {
    byte[] id = new byte[32];
    java.util.Arrays.fill(id, (byte) fill);
    return id;
  }

  private static byte[] hashFor(long n) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (n >>> (8 * i));
    }
    return h;
  }
}
