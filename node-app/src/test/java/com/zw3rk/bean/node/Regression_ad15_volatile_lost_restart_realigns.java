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

import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.GenesisOverlayResume.Action;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * AD15 (liveness): a post-crash restart whose chain store lost its volatile blocks (overlay
 * checkpoint written at the live tip, store durable tip behind it, both on the SAME chain) must
 * REALIGN to the tip, not reset to genesis; a fork that diverged below the tip, or a checkpoint
 * with no recorded lineage (older build), must still reset. Exercised through the real persist,
 * reopen and {@code SnapshotBoot.reconcileFromGenesisOverlay} path.
 */
class Regression_ad15_volatile_lost_restart_realigns {
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final LedgerPoint ORIGIN = new LedgerPoint(0, new byte[32]);

  private static byte[] hashOf(int fill) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) fill);
    return h;
  }

  private static LedgerPoint pt(long slot, int fill) {
    return new LedgerPoint(slot, hashOf(fill));
  }

  /** The overlay as a node left it: blocks at slots 10..60 (hash fill = slot), persisted. */
  private static void leaveOverlayAtLiveTip(Path dir) throws Exception {
    try (LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm lsm =
          new SnapshotUtxoLsm(null, 0, null, overlay, ORIGIN, 2160, 500, dir.resolve("point"));
      MultiForkUtxoSink sink =
          new MultiForkUtxoSink(
              new MultiForkUtxo(lsm.settledBacking(), "main"), "main", lsm, ORIGIN);
      for (long s = 10; s <= 60; s += 10) {
        sink.applyDecoded(
            new PreDecodedBlock(pt(s, (int) s), new byte[0], List.of(), true, null, null, Map.of()));
      }
      sink.persist();
    }
  }

  /** A chain store holding slots 10..tipSlot, the block at {@code tipSlot} hashed {@code tipFill}. */
  private static ChainDb storeUpTo(Path dir, long tipSlot, int tipFill) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    long blockNo = 0;
    for (long s = 10; s <= tipSlot; s += 10) {
      byte[] hash = hashOf(s == tipSlot ? tipFill : (int) s);
      db.addBlock(new ChainDb.Block(blockNo++, s, hash, prev, new byte[] {1}, new byte[] {2}));
      prev = hash;
    }
    return db;
  }

  private static LedgerPoint reconcile(Path dir, ChainDb chain) throws Exception {
    try (LsmUtxoStore overlay = LsmUtxoStore.open(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm lsm =
          new SnapshotUtxoLsm(null, 0, null, overlay, ORIGIN, 2160, 500, dir.resolve("point"));
      assertEquals(pt(60, 60), lsm.currentPoint(), "the checkpoint is ahead of the store tip");
      SnapshotBoot.reconcileFromGenesisOverlay(lsm, chain, dir);
      return lsm.currentPoint();
    }
  }

  /** (+) AD15: store tip (30) is on the overlay's recorded chain: realign, keep the runs. */
  @Test
  void volatileLostRestartRealignsToTheTip(@TempDir Path dir) throws Exception {
    leaveOverlayAtLiveTip(dir);
    try (ChainDb chain = storeUpTo(dir, 30, 30)) {
      assertEquals(pt(30, 30), reconcile(dir, chain), "realigned to the tip, not reset to genesis");
    }
  }

  /** (-) AD15: a fork that diverged below the tip (same slot 30, other hash) resets. */
  @Test
  void forkDivergedBelowTheTipStillResets(@TempDir Path dir) throws Exception {
    leaveOverlayAtLiveTip(dir);
    try (ChainDb chain = storeUpTo(dir, 30, 99)) {
      assertEquals(0, reconcile(dir, chain).slot(), "no proof of descent: reset to genesis");
    }
  }

  /** (-) AD15: a checkpoint from a build with no lineage is unproven and resets (unchanged). */
  @Test
  void legacyCheckpointWithoutLineageResets(@TempDir Path dir) throws Exception {
    leaveOverlayAtLiveTip(dir);
    Files.delete(dir.resolve("point.lineage"));
    try (ChainDb chain = storeUpTo(dir, 30, 30)) {
      assertEquals(0, reconcile(dir, chain).slot());
    }
  }

  /** The decision itself: proof gates the realign; the unproven default path is the reset. */
  @Test
  void decisionRealignsOnlyWithProof() {
    Optional<LedgerPoint> overlay = Optional.of(pt(60, 60));
    Optional<LedgerPoint> tip = Optional.of(pt(30, 30));
    assertEquals(
        Action.REALIGN_TO_TIP, GenesisOverlayResume.decide(overlay, tip, p -> false, false, true));
    assertEquals(
        Action.RESET_TO_GENESIS,
        GenesisOverlayResume.decide(overlay, tip, p -> false, false, false));
  }
}
