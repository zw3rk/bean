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
import com.zw3rk.bean.observability.trace.LocliTraceEmitter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ChainExtension;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.AbstractList;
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
    /** Round 11 item 2: observes each apply (and the batch close) for trace-ordering tests. */
    java.util.function.Consumer<Long> onApply;
    Runnable onBatchClose;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point.slot());
      if (onApply != null) {
        onApply.accept(point.slot());
      }
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      rolledBackTo.add(point.slot());
      applied.removeIf(slot -> slot > point.slot());
    }

    @Override
    public void endReorgBatch() {
      if (onBatchClose != null) {
        onBatchClose.run();
      }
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

  /**
   * Round 11 item 2: the adoption event is emitted post-commit — after the store switch AND the
   * sink fold, but before the batch close (where the mempool sink flushes RemoveTxs in
   * production) — like upstream (ChainSel.switchTo traces AddedToCurrentChain after the ledger
   * commit, before the mempool sync). The sink observes whether the line is already present at
   * every apply (it must not be: the branch may still fail) and at the batch close (it must be),
   * so the test pins fold-before-emit-before-RemoveTxs. A rejected branch emits nothing here;
   * its kept prefix is traced post-hoc by the follower.
   */
  private static String newtip(int n, int variant) {
    return LocliTraceHookup.hex(hashV(n, variant)) + "@" + (100L * n);
  }

  @Test
  void forwardSwitchEmitsAdoptionAfterTheFoldBeforeTheBatchClose(
      @TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      applyMainChain(db, sink);
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);
      StringBuilder out = new StringBuilder();
      List<Boolean> adoptVisibleAtApply = new ArrayList<>();
      List<Boolean> adoptVisibleAtBatchClose = new ArrayList<>();
      sink.onApply = slot -> adoptVisibleAtApply.add(out.toString().contains(newtip(4, 0)));
      sink.onBatchClose =
          () -> adoptVisibleAtBatchClose.add(out.toString().contains(newtip(4, 0)));
      LocliTraceEmitter previous =
          LocliTraceHookup.setInstalledForTests(new LocliTraceEmitter(out));
      try {
        // The production multi-peer path: the guarded switch.
        ReorgCoordinator.GuardedSwitch guarded =
            coordinator.reorgReportingGuarded(
                hash(3), point(3, 0), List.of(fork(4, 0, hash(3))), false, () -> true, List::of);
        assertTrue(guarded.result().switched(), "the forward extension switches");
      } finally {
        if (previous == null) {
          LocliTraceHookup.clearInstalledForTests();
        } else {
          LocliTraceHookup.setInstalledForTests(previous);
        }
      }
      List<String> lines = out.toString().lines().filter(l -> l.contains("AddBlockEvent")).toList();
      assertEquals(1, lines.size(), "one adoption line, at the switch: " + out);
      assertTrue(
          lines.get(0).contains("\"kind\":\"AddedToCurrentChain\""), "forward extend: " + lines);
      assertTrue(lines.get(0).contains(newtip(4, 0)), "the new tip, not the ancestor: " + lines);
      assertEquals(
          List.of(false),
          adoptVisibleAtApply,
          "the branch may still fail during the fold: no line yet: " + out);
      assertEquals(
          List.of(true),
          adoptVisibleAtBatchClose,
          "the line precedes the batch close (RemoveTxs flush point): " + out);
    }
  }

  @Test
  void displacingSwitchEmitsSwitchedToAForkAfterTheFoldBeforeTheBatchClose(
      @TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      applyMainChain(db, sink);
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);
      StringBuilder out = new StringBuilder();
      List<Boolean> adoptVisibleAtApply = new ArrayList<>();
      List<Boolean> adoptVisibleAtBatchClose = new ArrayList<>();
      sink.onApply = slot -> adoptVisibleAtApply.add(out.toString().contains(newtip(4, 1)));
      sink.onBatchClose =
          () -> adoptVisibleAtBatchClose.add(out.toString().contains(newtip(4, 1)));
      LocliTraceEmitter previous =
          LocliTraceHookup.setInstalledForTests(new LocliTraceEmitter(out));
      try {
        List<ReorgCoordinator.ForkBlock> branch =
            List.of(fork(2, 1, hash(1)), fork(3, 1, hashV(2, 1)), fork(4, 1, hashV(3, 1)));
        assertTrue(coordinator.reorg(hash(1), point(1, 0), branch), "the longer branch switches");
      } finally {
        if (previous == null) {
          LocliTraceHookup.clearInstalledForTests();
        } else {
          LocliTraceHookup.setInstalledForTests(previous);
        }
      }
      List<String> lines = out.toString().lines().filter(l -> l.contains("AddBlockEvent")).toList();
      assertEquals(1, lines.size(), "one adoption line, at the switch: " + out);
      assertTrue(lines.get(0).contains("SwitchedToAFork"), "displacing switch: " + lines);
      assertTrue(lines.get(0).contains(newtip(4, 1)), "the new tip, not the ancestor: " + lines);
      assertTrue(
          adoptVisibleAtApply.stream().noneMatch(b -> b),
          "the branch may still fail during the fold: no line yet: " + out);
      assertEquals(
          List.of(true),
          adoptVisibleAtBatchClose,
          "the line precedes the batch close (RemoveTxs flush point): " + out);
    }
  }

  @Test
  void singlePeerSwitchClassifiesAForgeAfterTheTipReadAsDisplacement(
      @TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      applyMainChain(db, sink);
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);
      List<ReorgCoordinator.ForkBlock> candidate =
          List.of(fork(4, 1, hash(3)), fork(5, 1, hashV(4, 1)));
      List<ReorgCoordinator.ForkBlock> branch =
          new AbstractList<>() {
            private boolean forged;

            @Override
            public ReorgCoordinator.ForkBlock get(int index) {
              if (!forged) {
                // Materializing the candidate runs after the coordinator's early tip read,
                // before the store acquires its switch monitor. Pin that interleaving.
                forged = true;
                assertTrue(db.addBlock(storedBlock(4, 0, hash(3))), "the local forge linked");
              }
              return candidate.get(index);
            }

            @Override
            public int size() {
              return candidate.size();
            }
          };

      StringBuilder out = new StringBuilder();
      LocliTraceEmitter previous =
          LocliTraceHookup.setInstalledForTests(new LocliTraceEmitter(out));
      try {
        assertTrue(coordinator.reorg(hash(3), point(3, 0), branch));
      } finally {
        if (previous == null) {
          LocliTraceHookup.clearInstalledForTests();
        } else {
          LocliTraceHookup.setInstalledForTests(previous);
        }
      }
      List<String> lines = out.toString().lines().filter(l -> l.contains("AddBlockEvent")).toList();
      assertEquals(1, lines.size(), "one event for the committed branch: " + out);
      assertTrue(
          lines.get(0).contains("SwitchedToAFork"), "the local forge was displaced: " + lines);
      assertTrue(lines.get(0).contains(newtip(5, 1)), "the new branch tip: " + lines);
    }
  }

  @Test
  void refusedSwitchEmitsNothing(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 2)) {
      RecordingSink sink = new RecordingSink();
      for (int n = 0; n <= 4; n++) {
        byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
        db.addBlock(storedBlock(n, 0, prev));
        sink.applyBlock(point(n, 0), new byte[] {(byte) n});
      }
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);
      StringBuilder out = new StringBuilder();
      LocliTraceEmitter previous =
          LocliTraceHookup.setInstalledForTests(new LocliTraceEmitter(out));
      try {
        // Block 1 is >k deep from tip 4: the switch is refused, nothing is committed.
        assertFalse(coordinator.reorg(hash(1), point(1, 0), List.of(fork(2, 9, hash(1)))));
      } finally {
        if (previous == null) {
          LocliTraceHookup.clearInstalledForTests();
        } else {
          LocliTraceHookup.setInstalledForTests(previous);
        }
      }
      assertTrue(
          out.toString().lines().noneMatch(l -> l.contains("AddBlockEvent")),
          "a refused switch emits nothing: " + out);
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

  /**
   * M1 (round-11 review): a switch to a genesis-rooted fork that displaces our own block 0 (the
   * P7 partition: two nodes each forge block 0, the loser switches with ancestor Origin) emits
   * {@code SwitchedToAFork}, as upstream does ({@code ChainSel} classifies by {@code getRollback
   * chainDiff > 0}). The kind comes from the blocks the store actually displaced (the guarded
   * report's displaced list, atomic with the switch), not from the ancestor hash.
   */
  @Test
  void genesisRootedForkDisplacingOurBlockZeroEmitsSwitchedToAFork(
      @TempDir java.nio.file.Path dir) {
    try (ChainDb db =
        new ChainDb(
            new ImmutableDb(dir.resolve("immutable")),
            100,
            new ChainExtension.Parent(-1, -1, new byte[0]),
            false)) {
      RecordingSink sink = new RecordingSink();
      // Our own block 0 above Origin.
      db.addBlock(storedBlock(0, 0, new byte[0]));
      sink.applyBlock(point(0, 0), new byte[] {(byte) 0});
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);
      StringBuilder out = new StringBuilder();
      LocliTraceEmitter previous =
          LocliTraceHookup.setInstalledForTests(new LocliTraceEmitter(out));
      try {
        // The competing genesis-rooted fork: block 0' (same slot, different hash) + block 1'.
        List<ReorgCoordinator.ForkBlock> branch =
            List.of(fork(0, 1, new byte[0]), fork(1, 1, hashV(0, 1)));
        ReorgCoordinator.GuardedSwitch guarded =
            coordinator.reorgReportingGuarded(
                new byte[0],
                LedgerPoint.ORIGIN,
                branch,
                false,
                () -> true,
                // Mirrors ChainDbReorgExecutor.displacedAbove for this single-block chain: our
                // whole chain sits above Origin.
                () -> db.tip().map(List::of).orElse(List.of()));
        assertTrue(guarded.result().switched(), "the genesis-rooted fork switches");
        assertFalse(guarded.displaced().isEmpty(), "our block 0 was displaced by the switch");
      } finally {
        if (previous == null) {
          LocliTraceHookup.clearInstalledForTests();
        } else {
          LocliTraceHookup.setInstalledForTests(previous);
        }
      }
      List<String> lines = out.toString().lines().filter(l -> l.contains("AddBlockEvent")).toList();
      assertEquals(1, lines.size(), "one adoption line: " + out);
      assertTrue(lines.get(0).contains("SwitchedToAFork"), "displacing switch: " + lines);
      assertTrue(lines.get(0).contains(newtip(1, 1)), "the new tip, not the ancestor: " + lines);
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
