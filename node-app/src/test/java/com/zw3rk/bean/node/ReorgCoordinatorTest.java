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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Stage B2: {@link ReorgCoordinator} drives {@link ChainDb#switchToFork} and every {@link
 * BlockSink} together through a reorg — roll back to the common ancestor, re-apply the chosen
 * branch — so the storage and the derived state stay consistent. The per-sink rollback
 * <em>precision</em> is pinned in each sink's own test ({@code GovernanceTrackerTest}, {@code
 * LedgerStateTrackerTest}, {@code SnapshotUtxo}); here we pin the orchestration: switch + rollback
 * + re-apply in the right order, leaving each sink in the state it would hold had the new branch
 * been applied from the ancestor.
 */
final class ReorgCoordinatorTest {

  /** A sink that records the sequence of applied points and rolls them back precisely. */
  private static final class RecordingSink implements BlockSink {
    final List<Long> applied = new ArrayList<>();
    final List<Long> rolledBackTo = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point.slot());
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      rolledBackTo.add(point.slot());
      applied.removeIf(slot -> slot > point.slot());
    }
  }

  private static byte[] hashV(int n, int variant) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) variant;
    return h;
  }

  private static byte[] hash(int n) {
    return hashV(n, 0);
  }

  private static LedgerPoint point(int n, int variant) {
    return new LedgerPoint(100L * n, hashV(n, variant));
  }

  private static ChainDb.Block storedBlock(int n, int variant, byte[] prev) {
    return new ChainDb.Block(
        n, 100L * n, hashV(n, variant), prev, new byte[] {(byte) n}, new byte[] {(byte) (n + 50)});
  }

  private static ReorgCoordinator.ForkBlock fork(int n, int variant, byte[] prev) {
    return new ReorgCoordinator.ForkBlock(
        storedBlock(n, variant, prev), point(n, variant), new byte[] {(byte) (n + 200)});
  }

  private static ChainDb open(java.nio.file.Path dir, int k) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), k);
  }

  /** Seed the main chain 0..3 into the ChainDb + sink, the way the follow loop would. */
  private static void applyMainChain(ChainDb db, BlockSink sink) {
    for (int n = 0; n <= 3; n++) {
      byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
      ChainDb.Block b = storedBlock(n, 0, prev);
      db.addBlock(b);
      sink.applyBlock(point(n, 0), new byte[] {(byte) n});
    }
  }

  @Test
  void reorgSwitchesStorageAndLeavesSinksAsIfTheBranchAppliedFromTheAncestor(
      @TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      applyMainChain(db, sink);
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);

      // Reorg off block 1 to a longer branch 2',3',4'.
      List<ReorgCoordinator.ForkBlock> branch =
          List.of(fork(2, 1, hash(1)), fork(3, 1, hashV(2, 1)), fork(4, 1, hashV(3, 1)));
      assertTrue(coordinator.reorg(hash(1), point(1, 0), branch));

      // Storage switched to the new tip.
      assertEquals(4, db.tip().orElseThrow().blockNo());
      assertTrue(java.util.Arrays.equals(hashV(4, 1), db.tip().orElseThrow().hash()));

      // The sink rolled back to the ancestor (slot 100) then re-applied the branch: the net applied
      // sequence equals applying the branch from the ancestor.
      assertEquals(List.of(100L), sink.rolledBackTo);
      assertEquals(List.of(0L, 100L, 200L, 300L, 400L), sink.applied);
    }
  }

  @Test
  void aRefusedStorageSwitchLeavesSinksUntouched(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 2)) {
      RecordingSink sink = new RecordingSink();
      // Apply 0..4. Block 1 is >k deep (depth 3 from tip 4); the >k reorg refusal is DEPTH-based,
      // so
      // it holds whether or not the async settler has drained those blocks to disk — no await.
      for (int n = 0; n <= 4; n++) {
        byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
        db.addBlock(storedBlock(n, 0, prev));
        sink.applyBlock(point(n, 0), new byte[] {(byte) n});
      }
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);

      // A reorg off block 1 is >k deep (settled, not the settled tip) → switchToFork refuses, and
      // the
      // coordinator must NOT touch the sinks (no rollback, no apply).
      assertFalse(coordinator.reorg(hash(1), point(1, 0), List.of(fork(2, 9, hash(1)))));
      assertEquals(4, db.tip().orElseThrow().blockNo());
      assertTrue(sink.rolledBackTo.isEmpty(), "no sink rollback on a refused switch");
      assertEquals(List.of(0L, 1L, 2L, 3L, 4L).size(), sink.applied.size());
    }
  }

  /** A sink whose apply and (post-apply) rollback both throw, for the T14 double-failure path. */
  private static final class FailApplyFailRollbackSink implements BlockSink {
    final RuntimeException applyFailure = new RuntimeException("boom-apply");
    final RuntimeException rollbackFailure = new RuntimeException("boom-rollback");
    boolean armed;
    boolean applyAttempted;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      if (armed) {
        applyAttempted = true;
        throw applyFailure;
      }
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      if (armed && applyAttempted) {
        throw rollbackFailure;
      }
    }
  }

  @Test
  void aFailingSinkRollbackStillRestoresTheChainStoreAndIsSuppressedOnTheApplyFailure(
      @TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      FailApplyFailRollbackSink sink = new FailApplyFailRollbackSink();
      applyMainChain(db, sink);
      sink.armed = true;
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);

      // Reorg off block 1; the first branch block fails to apply AND the sink rollback
      // back to the ancestor fails too. The chain store must still be restored (no σ-drift),
      // and the rollback failure must be attached as suppressed on the apply failure.
      List<ReorgCoordinator.ForkBlock> branch =
          List.of(fork(2, 1, hash(1)), fork(3, 1, hashV(2, 1)));
      ReorgCoordinator.SwitchResult result =
          coordinator.reorgReporting(hash(1), point(1, 0), branch, false);

      assertFalse(result.switched());
      ReorgCoordinator.RejectedBlock rejected = result.rejected();
      assertEquals(0, rejected.index());
      assertSame(sink.applyFailure, rejected.cause());
      assertEquals(List.of(sink.rollbackFailure), List.of(rejected.cause().getSuppressed()));
      assertEquals(1, db.tip().orElseThrow().blockNo());
      assertTrue(java.util.Arrays.equals(hash(1), db.tip().orElseThrow().hash()));
    }
  }

  @Test
  void persistOnlyReorgJustSwitchesStorage(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      applyMainChain(db, sink);
      ReorgCoordinator coordinator = new ReorgCoordinator(db, null); // no sink (persist-only)
      assertTrue(coordinator.reorg(hash(1), point(1, 0), List.of(fork(2, 1, hash(1)))));
      assertTrue(java.util.Arrays.equals(hashV(2, 1), db.tip().orElseThrow().hash()));
    }
  }
}
