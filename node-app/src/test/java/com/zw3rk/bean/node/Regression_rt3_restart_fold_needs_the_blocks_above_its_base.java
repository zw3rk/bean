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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.RetentionPolicy;
import com.zw3rk.bean.storage.SealPolicy;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * RT3 (release item 3, history truncation). Found on preview on 2026-11-22 (darwin-1): a restart of
 * a snapshot node whose store had been pruned folded the ledger from the Mithril snapshot (the #157
 * fresh-fold; TRUST ledger checkpoints are off by default) over the retained blocks only. The UTxO
 * lacked every pruned block, the node refused the canonical chain ("tx with redeemers has no
 * collateral inputs in the UTxO") and stopped following. The pruner's floor was the UTxO overlay's
 * resume point, but this restart does not resume from it.
 *
 * <p>Now the pruner never goes below the point the next boot folds from, the boot refuses a store
 * that does not reach back to its fold point, and the node warns that without TRUST ledger
 * checkpoints a snapshot node cannot prune above the snapshot.
 */
final class Regression_rt3_restart_fold_needs_the_blocks_above_its_base {

  private static final byte[] BASE_HASH = filled(32, 0xB0); // the unstored snapshot point
  private static final LedgerPoint BASE = new LedgerPoint(1, BASE_HASH);
  private static final long[] SLOTS = {5, 15, 25, 35};

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] hdr(long blockNo, long slot, byte[] prevHash) {
    byte[] bare =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(blockNo)
            .writeUInt(slot)
            .writeBytes(prevHash)
            .writeBytes(filled(32, 0xA0))
            .writeBytes(filled(32, 0x22))
            .writeArrayHeader(2)
            .writeBytes(filled(64, 0x30))
            .writeBytes(filled(80, 0x44))
            .writeUInt(1)
            .writeBytes(filled(32, 0xEE))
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
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bare)
        .toByteArray();
  }

  /** A chain above the snapshot point, one block per 10-slot segment, k=1. */
  private static ChainDb chain(Path dir) {
    ChainDb db =
        new ChainDb(
            new ImmutableDb(dir.resolve("immutable"), new SealPolicy(Long.MAX_VALUE, 10, 0)), 1);
    byte[] prev = BASE_HASH;
    for (int i = 0; i < SLOTS.length; i++) {
      byte[] ns8 = hdr(i, SLOTS[i], prev);
      BlockHeader h = BlockHeader.decode(ns8);
      assertTrue(
          db.addBlock(
              new ChainDb.Block(i, SLOTS[i], h.headerHash(), prev, ns8, new byte[] {0x01})));
      prev = h.headerHash();
    }
    db.awaitSettled();
    return db;
  }

  @Test
  void theBootRefusesToFoldAStoreThatNoLongerReachesItsFoldPoint(@TempDir Path dir) {
    try (ChainDb db = chain(dir)) {
      assertDoesNotThrow(
          () -> SnapshotBoot.refuseGappedReplay(db, BASE), "the intact store folds from the base");
      assertEquals(1L, db.pruneBelow(10L), "the snapshot's successor is pruned");
      IllegalStateException refused =
          assertThrows(
              IllegalStateException.class, () -> SnapshotBoot.refuseGappedReplay(db, BASE));
      assertTrue(
          refused.getMessage().contains("-Dcardano.bean.ledger.checkpoint.trust=true"),
          "the refusal names the way to keep a pruned store restartable");
    }
  }

  @Test
  void thePrunerFloorIsWhereTheNextBootFoldsFrom() {
    assertEquals(
        1L,
        LocalServicesStage.restartFoldFloor(true, BASE, false, OptionalLong.of(30L)),
        "without TRUST ledger checkpoints the next boot folds from the snapshot");
    assertEquals(
        1L,
        LocalServicesStage.restartFoldFloor(true, BASE, true, OptionalLong.empty()),
        "TRUST, but no ledger checkpoint written yet: still the snapshot");
    assertEquals(
        30L,
        LocalServicesStage.restartFoldFloor(true, BASE, true, OptionalLong.of(30L)),
        "TRUST with a written checkpoint: the restart resumes there");
    assertEquals(
        Long.MAX_VALUE,
        LocalServicesStage.restartFoldFloor(false, BASE, false, OptionalLong.empty()),
        "no ledger tracker: no fresh-fold to protect");
  }

  @Test
  void aSnapshotNodeWithoutTrustCheckpointsIsWarnedThatItCannotPrune() {
    RetentionPolicy window = RetentionPolicy.ofSlots(3_600);
    assertTrue(HistoryRetention.snapshotBoundWarning(window, true, false).isPresent());
    assertTrue(HistoryRetention.snapshotBoundWarning(window, true, true).isEmpty());
    assertTrue(
        HistoryRetention.snapshotBoundWarning(RetentionPolicy.none(), true, false).isEmpty());
    assertTrue(HistoryRetention.snapshotBoundWarning(window, false, false).isEmpty());
  }
}
