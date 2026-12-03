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
package com.zw3rk.bean.consensus.utxo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD61: after a rollback onto an on-chain point for which no handle was retained (here a block
 * that carried no diff), {@link MultiForkUtxoSink} used to latch {@code currentHandleExact} false
 * for good: no further handles were recorded and {@code handleAt} answered nothing below the tip,
 * so every non-forward branch was STATE_UNAVAILABLE. The sink now records the (slot, hash) of every
 * applied block, so the slot-truncated handle at a recorded point is hash-exact.
 */
final class Regression_zd61_handle_exact_after_rollback {

  private static LedgerPoint p(long slot) {
    return new LedgerPoint(slot, new byte[] {(byte) slot, 1});
  }

  private static MultiForkUtxoSink sink() {
    SettledStore settled =
        new SettledStore() {
          @Override
          public UtxoLookup lookup(byte[] txId, long ix) {
            return UtxoLookup.ABSENT;
          }

          @Override
          public void put(byte[] txId, long ix, byte[] value, long slot) {}

          @Override
          public void delete(byte[] txId, long ix, long slot) {}

          @Override
          public UtxoRun flush(long slot) {
            return null;
          }

          @Override
          public long highestFlushedSlot() {
            return Long.MIN_VALUE;
          }
        };
    return new MultiForkUtxoSink(new MultiForkUtxo(settled, "main"), "main", null, p(10), 8, 8);
  }

  /** (+) rollback onto a recorded diff-less block stays exact and records onward. */
  @Test
  void rollbackOntoRecordedPointWithoutHandleStaysExactAndRecordsOnward() {
    MultiForkUtxoSink s = sink();
    s.applyForwardDiff(p(20), Map.of());
    s.applyForwardDiff(p(30), null); // on-chain block with no diff: no retained handle
    s.applyForwardDiff(p(40), Map.of());
    s.applyForwardDiff(p(50), Map.of());

    s.rollbackTo(p(30));
    assertTrue(s.handleAt(p(30)).isPresent(), "the rollback target is hash-exact");
    assertTrue(s.handleAt(p(20)).isPresent(), "the ancestor stays available");
    assertEquals(p(30), s.appliedPoint().orElseThrow());

    s.applyForwardDiff(p(60), Map.of());
    s.applyForwardDiff(p(70), Map.of());
    assertTrue(s.handleAt(p(70)).isPresent(), "the new tip is available");
    assertTrue(s.handleAt(p(60)).isPresent(), "handles are recorded again after the rollback");
    assertTrue(s.handleAt(p(30)).isPresent(), "the rollback point is still available");
    assertTrue(s.handleAt(p(20)).isPresent(), "the ancestor is still available");
    assertFalse(s.handleAt(p(40)).isPresent(), "a rolled-back block is gone");
  }

  /** (-) a point that was never recorded (or a same-slot sibling) is not served as exact. */
  @Test
  void rollbackOntoUnrecordedPointIsNotExact() {
    MultiForkUtxoSink s = sink();
    s.applyForwardDiff(p(20), Map.of());
    s.applyForwardDiff(p(40), Map.of());

    LedgerPoint sibling = new LedgerPoint(20, new byte[] {99, 99});
    s.rollbackTo(sibling);
    assertFalse(s.handleAt(sibling).isPresent(), "an unrecorded sibling is never exact");
    assertFalse(s.handleAt(p(20)).isPresent(), "the displaced block is gone");

    s.applyForwardDiff(p(50), Map.of());
    assertFalse(s.handleAt(p(50)).isPresent(), "no exact claim on an inexact base");
  }

  /** (-) a rollback below the settled base is not exact either. */
  @Test
  void rollbackBelowTheBaseIsNotExact() {
    MultiForkUtxoSink s = sink();
    s.applyForwardDiff(p(20), Map.of());
    s.rollbackTo(p(5));
    assertFalse(s.handleAt(p(5)).isPresent());
  }

  /**
   * wbheld: losing exactness is visible in the diagnostic and heals only on a rollback to a
   * retained point <em>before the next settle runs</em>. The held-gate line only names the
   * resulting miss; the sink must name the transition at the source. A later rollback onto a
   * checkpointed ancestor restores exactness while the window is still volatile (proved here);
   * once a settle runs while inexact the remaining checkpoints are dropped and nothing is
   * retained anymore (pinned by {@link #settleAfterLossStaysNonExact}), so this healing path is
   * in-window only.
   */
  @Test
  void exactnessLossIsVisibleInDiagAndHealsOnRollbackToRetained() {
    MultiForkUtxoSink s = sink();
    s.applyForwardDiff(p(20), Map.of());
    s.applyForwardDiff(p(30), Map.of());
    s.applyForwardDiff(p(40), Map.of());
    assertTrue(s.diagRetainedRange().contains("exact=true"), s.diagRetainedRange());

    // Roll back onto a point that was never folded: the layers above are dropped, nothing below
    // is disturbed, but the live handle is no longer hash-exact.
    LedgerPoint missing = new LedgerPoint(35, new byte[] {99, 99});
    s.rollbackTo(missing);
    assertTrue(s.diagRetainedRange().contains("exact=false"), s.diagRetainedRange());
    assertFalse(s.handleAt(missing).isPresent(), "a never-folded point is never exact");
    assertTrue(
        s.handleAt(p(30)).isPresent(), "checkpoints below the target survive the rollback");

    // The next rollback onto a retained checkpoint restores exactness: the latch is not sticky.
    s.rollbackTo(p(30));
    assertTrue(s.diagRetainedRange().contains("exact=true"), s.diagRetainedRange());
    assertTrue(s.handleAt(p(30)).isPresent(), "the retained ancestor is exact again");
    assertTrue(s.handleAt(p(20)).isPresent(), "the earlier ancestor is exact again");

    s.applyForwardDiff(p(50), Map.of());
    assertTrue(s.handleAt(p(50)).isPresent(), "forwards record again once exact");
  }

  /** (-) the realign path loses exactness the same way, naming it in the diagnostic. */
  @Test
  void realignToMissingPointLosesExactness() {
    MultiForkUtxoSink s = sink();
    s.applyForwardDiff(p(20), Map.of());
    s.applyForwardDiff(p(40), Map.of());

    LedgerPoint missing = new LedgerPoint(30, new byte[] {99, 99});
    assertTrue(s.realignTo(missing), "a backward step realigns");
    assertTrue(s.diagRetainedRange().contains("exact=false"), s.diagRetainedRange());
    assertFalse(s.handleAt(missing).isPresent(), "a never-folded point is never exact");
    assertTrue(
        s.handleAt(p(20)).isPresent(), "checkpoints below the target survive the realign");
    assertFalse(s.realignTo(p(50)), "a forward step never realigns");
    // A realign onto the retained checkpoint heals, like the rollback path.
    assertTrue(s.realignTo(p(20)), "a backward step to a retained point realigns");
    assertTrue(s.diagRetainedRange().contains("exact=true"), s.diagRetainedRange());
    s.applyForwardDiff(p(50), Map.of());
    assertTrue(s.handleAt(p(50)).isPresent(), "forwards record again once exact");
  }

  /**
   * wbheld: once the settle frontier passes the loss point while the latch is lost, the remaining
   * checkpoints are dropped and the settled point serves nothing — the blindness is permanent
   * until a restart re-folds the window. In this fixture the settle target (30) sits at the loss
   * point's surviving checkpoint, so both checkpoints go. This is the production shape of "held
   * forever while forwards keep working": with a ~k-block window the frontier passes the loss
   * point almost at once, so the in-window healing above is the exception, not the rule. Pins
   * the behavior; the latch itself is deliberately not "fixed" here.
   */
  @Test
  void settleAfterLossStaysNonExact(@TempDir Path dir) throws Exception {
    byte[] txidA = new byte[32];
    txidA[31] = (byte) 0xAA;
    byte[] addr = new byte[29];
    addr[0] = 0x60; // enterprise, testnet
    byte[] txOut =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addr)
            .writeUInt(1)
            .writeUInt(5_000_000)
            .toByteArray();
    LedgerPoint basePoint = new LedgerPoint(10, new byte[] {10, 1});
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(new RawUtxoStore.Entry(txidA, 0, txOut)).iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm lsm = new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 3, 1, null);
      MultiForkUtxoSink s =
          new MultiForkUtxoSink(
              new MultiForkUtxo(lsm.settledBacking(), "main"), "main", lsm, basePoint, 8, 8);
      s.applyForwardDiff(p(20), Map.of());
      s.applyForwardDiff(p(30), Map.of());
      s.applyForwardDiff(p(40), Map.of());
      // Lose exactness on a never-folded point, then settle past the remaining checkpoints.
      s.rollbackTo(new LedgerPoint(35, new byte[] {99, 99}));
      assertTrue(s.diagRetainedRange().contains("exact=false"), s.diagRetainedRange());
      s.persistUpTo(40);
      // The settle dropped the remaining checkpoints and the settled point serves nothing while
      // inexact: no later rollback can heal this, and forwards record nothing.
      assertTrue(s.diagRetainedRange().contains("exact=false"), s.diagRetainedRange());
      assertFalse(
          s.handleAt(p(30)).isPresent(), "the settled point serves nothing while inexact");
      s.rollbackTo(p(20));
      assertTrue(s.diagRetainedRange().contains("exact=false"), s.diagRetainedRange());
      assertFalse(s.handleAt(p(20)).isPresent(), "nothing retained, nothing restored");
      s.applyForwardDiff(p(50), Map.of());
      assertFalse(s.handleAt(p(50)).isPresent(), "forwards on an inexact base record nothing");
    }
  }

  /**
   * wbheld: the settle frontier only drops the checkpoints at or below its target — a checkpoint
   * between the target and the loss point survives, and a rollback onto it heals even after a
   * settle ran while inexact. Pins the real boundary of {@link #settleAfterLossStaysNonExact}:
   * permanence needs the frontier to pass the loss point, not just any settle.
   */
  @Test
  void settleBelowSurvivingCheckpointStillHeals(@TempDir Path dir) throws Exception {
    byte[] txidA = new byte[32];
    txidA[31] = (byte) 0xAA;
    byte[] addr = new byte[29];
    addr[0] = 0x60; // enterprise, testnet
    byte[] txOut =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addr)
            .writeUInt(1)
            .writeUInt(5_000_000)
            .toByteArray();
    LedgerPoint basePoint = new LedgerPoint(10, new byte[] {10, 1});
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(new RawUtxoStore.Entry(txidA, 0, txOut)).iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm lsm = new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 3, 1, null);
      MultiForkUtxoSink s =
          new MultiForkUtxoSink(
              new MultiForkUtxo(lsm.settledBacking(), "main"), "main", lsm, basePoint, 8, 8);
      s.applyForwardDiff(p(20), Map.of());
      s.applyForwardDiff(p(30), Map.of());
      s.applyForwardDiff(p(40), Map.of());
      // Lose exactness, then settle with a target below the 30 checkpoint: 30 survives.
      s.rollbackTo(new LedgerPoint(35, new byte[] {99, 99}));
      assertTrue(s.diagRetainedRange().contains("exact=false"), s.diagRetainedRange());
      s.persistUpTo(20);
      assertTrue(s.diagRetainedRange().contains("exact=false"), s.diagRetainedRange());
      assertTrue(
          s.handleAt(p(30)).isPresent(), "a checkpoint above the settle target survives");
      // A rollback onto the survivor heals, even though a settle ran while inexact.
      s.rollbackTo(p(30));
      assertTrue(s.diagRetainedRange().contains("exact=true"), s.diagRetainedRange());
      assertTrue(s.handleAt(p(30)).isPresent(), "the survivor is exact again");
      s.applyForwardDiff(p(50), Map.of());
      assertTrue(s.handleAt(p(50)).isPresent(), "forwards record again once exact");
    }
  }
}
