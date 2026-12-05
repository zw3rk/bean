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
package com.zw3rk.bean.diagnostics.checkpoint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * RT3 (release item 3, history truncation): the history pruner may only go as far as the point a
 * TRUST restart resumes from. That restart needs the checkpoint's pulser sidecar ({@code
 * SnapshotBoot.trustLedger}); without it the boot folds from the snapshot. A node booted from a
 * Mithril snapshot has no pulser freeze until it crosses an epoch boundary, and each write replaces
 * the previous checkpoint, so {@link SettledLedgerCheckpointer#resumableSlot} names the checkpoint
 * on disk only when that write carried the sidecar.
 */
final class Regression_rt3_resumable_slot_needs_the_pulser_sidecar {

  @Test
  void aCheckpointIsResumableOnlyWhenItsWriteCarriedThePulserSidecar(@TempDir Path dir) {
    try (ChainDb db = chain(dir.resolve("chain"))) {
      long settledSlot = db.settledTip().orElseThrow().slotNo();
      writeEtaCheckpoint(dir, settledSlot, db.settledTip().orElseThrow().hash());

      SettledLedgerCheckpointer noFreeze =
          new SettledLedgerCheckpointer(tracker(), gov(), dir, new LedgerPoint(100, hashFor(0)));
      assertTrue(noFreeze.advance(db).isPresent(), "the checkpoint is written");
      assertEquals(
          OptionalLong.empty(),
          noFreeze.resumableSlot(),
          "no pulser freeze: a TRUST restart would fold from the snapshot, so nothing above it may"
              + " be pruned");

      SettledLedgerCheckpointer withFreeze =
          new SettledLedgerCheckpointer(tracker(), gov(), dir, new LedgerPoint(100, hashFor(0)));
      withFreeze.setPulserSidecar(point -> Optional.of(new byte[] {1, 2, 3}));
      assertTrue(withFreeze.advance(db).isPresent());
      assertEquals(
          OptionalLong.of(settledSlot),
          withFreeze.resumableSlot(),
          "with the sidecar the restart resumes at the checkpoint");
    }
  }

  // ── fixtures (after SettledLedgerCheckpointerTest) ─────────────────────────────────────────────

  /** A 3-block k=1 chain of empty Conway blocks: blocks 0..1 settle. */
  private static ChainDb chain(Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1);
    byte[] plain = emptyConwayBlock();
    db.addBlock(new ChainDb.Block(0, 101, hashFor(1), hashFor(0), bareHeader(), plain));
    db.addBlock(new ChainDb.Block(1, 102, hashFor(2), hashFor(1), bareHeader(), plain));
    db.addBlock(new ChainDb.Block(2, 103, hashFor(3), hashFor(2), bareHeader(), plain));
    db.awaitSettled();
    return db;
  }

  private static LedgerStateTracker tracker() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    return new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
  }

  private static GovernanceTracker gov() {
    return new GovernanceTracker(
        GovState.EMPTY.withDRepActivity(DRepActivity.EMPTY), VoteDelegationState.EMPTY);
  }

  private static void writeEtaCheckpoint(Path dir, long slot, byte[] hash) {
    Nonce n = Nonce.NEUTRAL;
    new PraosNonceCheckpoint(slot, hash, 0L, new PraosNonces(n, n, n, n, n), Map.of())
        .writeTo(PraosNonceCheckpoint.defaultPath(dir));
  }

  private static byte[] emptyConwayBlock() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(bareHeader())
        .writeArrayHeader(0)
        .writeArrayHeader(0)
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

  private static byte[] hashFor(long n) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (n >>> (8 * i));
    }
    return h;
  }
}
