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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.node.ReorgCoordinator;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A branch block that fails when it is applied to the ledger sinks is REPORTED by {@link
 * ReorgCoordinator#reorgReporting}, after the same per-block rollback of the store and the sinks
 * that {@link ReorgCoordinator#reorg} does. {@code reorg} itself still throws, unchanged.
 *
 * <p>This is the seam for chain selection that continues with the other candidates after one
 * candidate's block is refused (ouroboros-consensus {@code release-ouroboros-consensus-4.2.0.0},
 * {@code Storage/ChainDB/Impl/ChainSel.hs:1313-1344}: an invalid block ends only that candidate).
 * Everything that says nothing about the candidate's block (an {@link Error}, a node-wide failure,
 * a refused chain rollback, a failure of the sink rollback or of the batch open or close) is still
 * thrown. Inputs are hand-built.
 */
final class Regression_cbd_reorg_reports_a_rejected_block {

  /** Records its calls; throws where arranged. */
  private static final class Sink implements BlockSink {
    long failApplyAtSlot = -1;
    RuntimeException applyFailure = new IllegalStateException("synthetic apply failure");
    Error applyError;
    RuntimeException rollbackFailure;
    RuntimeException beginFailure;
    RuntimeException endFailure;
    final List<String> calls = new CopyOnWriteArrayList<>();
    LedgerPoint appliedPoint;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      if (point.slot() == failApplyAtSlot) {
        calls.add("apply:" + point.slot() + ":THROW");
        if (applyError != null) {
          throw applyError;
        }
        throw applyFailure;
      }
      calls.add("apply:" + point.slot());
      appliedPoint = point;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      calls.add("rollback:" + point.slot());
      if (rollbackFailure != null) {
        throw rollbackFailure;
      }
      appliedPoint = point;
    }

    @Override
    public void beginReorgBatch() {
      calls.add("begin");
      if (beginFailure != null) {
        throw beginFailure;
      }
    }

    @Override
    public void endReorgBatch() {
      calls.add("end");
      if (endFailure != null) {
        throw endFailure;
      }
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.ofNullable(appliedPoint);
    }
  }

  private static byte[] hashV(int n, int variant) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) variant;
    return h;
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

  /** Blocks 0..tip on the main chain (variant 0). */
  private static ChainDb chainTo(Path dir, int tip, int k) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), k);
    byte[] prev = new byte[0];
    for (int n = 0; n <= tip; n++) {
      db.addBlock(storedBlock(n, 0, prev));
      prev = hashV(n, 0);
    }
    return db;
  }

  /** A three-block branch (variant 1) forking above block 1 (blocks 2, 3, 4). */
  private static List<ReorgCoordinator.ForkBlock> branch() {
    return List.of(fork(2, 1, hashV(1, 0)), fork(3, 1, hashV(2, 1)), fork(4, 1, hashV(3, 1)));
  }

  private static long tipNo(ChainDb db) {
    return db.tip().orElseThrow().blockNo();
  }

  // ------------------------------------------------------------------ minus

  @Test
  void aRejectedBranchBlockIsReportedWithTheStoreAndSinksAtTheBlockBeforeIt(@TempDir Path dir) {
    try (ChainDb db = chainTo(dir, 2, 100)) {
      Sink sink = new Sink();
      sink.appliedPoint = point(2, 0);
      sink.failApplyAtSlot = 300; // the SECOND branch block (block 3)
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);

      ReorgCoordinator.SwitchResult result =
          coordinator.reorgReporting(hashV(1, 0), point(1, 0), branch(), false);

      assertFalse(result.switched());
      ReorgCoordinator.RejectedBlock rejected = assertNotNull2(result.rejected());
      assertEquals(1, rejected.index());
      assertEquals(point(3, 1), rejected.point());
      assertSame(sink.applyFailure, rejected.cause());
      assertEquals(2, tipNo(db), "the store is at the branch block before the rejected one");
      assertTrue(db.get(hashV(2, 1)).isPresent());
      assertFalse(db.get(hashV(3, 1)).isPresent());
      assertEquals(
          List.of("rollback:100", "begin", "apply:200", "apply:300:THROW", "rollback:200", "end"),
          sink.calls,
          "the sinks were rolled back to the block before the rejected one, then the batch closed");
    }
  }

  @Test
  void aRejectedFirstBranchBlockLeavesTheStoreAtTheCommonAncestor(@TempDir Path dir) {
    try (ChainDb db = chainTo(dir, 1, 100)) {
      Sink sink = new Sink();
      sink.failApplyAtSlot = 200;
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);

      ReorgCoordinator.SwitchResult result =
          coordinator.reorgReporting(hashV(1, 0), point(1, 0), branch(), false);

      assertFalse(result.switched());
      assertEquals(0, result.rejected().index());
      assertEquals(1, tipNo(db));
    }
  }

  // ------------------------------------------------------------------- plus

  @Test
  void aSuccessfulSwitchIsReportedAsSwitchedWithNothingRejected(@TempDir Path dir) {
    try (ChainDb db = chainTo(dir, 2, 100)) {
      ReorgCoordinator coordinator = new ReorgCoordinator(db, new Sink());

      ReorgCoordinator.SwitchResult result =
          coordinator.reorgReporting(hashV(1, 0), point(1, 0), branch(), false);

      assertTrue(result.switched());
      assertNull(result.rejected());
      assertEquals(4, tipNo(db));
    }
  }

  @Test
  void reorgStillThrowsTheSinksOwnExceptionInstance(@TempDir Path dir) {
    try (ChainDb db = chainTo(dir, 2, 100)) {
      Sink sink = new Sink();
      sink.failApplyAtSlot = 300;
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);

      RuntimeException thrown =
          assertThrows(
              RuntimeException.class,
              () -> coordinator.reorg(hashV(1, 0), point(1, 0), branch(), false));

      assertSame(sink.applyFailure, thrown, "reorg is unchanged: the same instance is thrown");
      assertEquals(2, tipNo(db));
    }
  }

  @Test
  void aNodeWideClassifiedFailureIsThrownNotReported(@TempDir Path dir) {
    var previous = NodeFatal.classifyNodeWide(t -> t instanceof StorageLikeFailure);
    try (ChainDb db = chainTo(dir, 2, 100)) {
      Sink sink = new Sink();
      sink.failApplyAtSlot = 300;
      sink.applyFailure = new StorageLikeFailure();
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);

      RuntimeException thrown =
          assertThrows(
              RuntimeException.class,
              () -> coordinator.reorgReporting(hashV(1, 0), point(1, 0), branch(), false));

      assertSame(sink.applyFailure, thrown);
    } finally {
      NodeFatal.classifyNodeWide(previous);
    }
  }

  @Test
  void aBranchLongerThanKStillThrowsTheRefusedChainRollback(@TempDir Path dir) {
    // k = 2 and a 4-block branch: rolling the store back to the ancestor would exceed k.
    try (ChainDb db = chainTo(dir, 1, 2)) {
      Sink sink = new Sink();
      sink.failApplyAtSlot = 200;
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);
      List<ReorgCoordinator.ForkBlock> longBranch =
          List.of(
              fork(2, 1, hashV(1, 0)),
              fork(3, 1, hashV(2, 1)),
              fork(4, 1, hashV(3, 1)),
              fork(5, 1, hashV(4, 1)));

      RuntimeException thrown =
          assertThrows(
              RuntimeException.class,
              () -> coordinator.reorgReporting(hashV(1, 0), point(1, 0), longBranch, false));

      assertInstanceOf(ReorgCoordinator.ChainRollbackRefusedException.class, thrown);
    }
  }

  @Test
  void anErrorReachesNodeFatalAndIsRethrown(@TempDir Path dir) {
    List<Integer> halts = new CopyOnWriteArrayList<>();
    NodeFatal.Halter previous = NodeFatal.arm(halts::add);
    try (ChainDb db = chainTo(dir, 2, 100)) {
      Sink sink = new Sink();
      sink.failApplyAtSlot = 300;
      sink.applyError = new StackOverflowError("synthetic");
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);

      assertThrows(
          StackOverflowError.class,
          () -> coordinator.reorgReporting(hashV(1, 0), point(1, 0), branch(), false));

      assertEquals(List.of(NodeFatal.EXIT_CODE), halts);
    } finally {
      NodeFatal.arm(previous);
    }
  }

  @Test
  void aSinkRollbackFailureBeforeTheBranchApplyIsThrownNotReported(@TempDir Path dir) {
    try (ChainDb db = chainTo(dir, 2, 100)) {
      Sink sink = new Sink();
      sink.rollbackFailure = new IllegalStateException("synthetic rollback failure");
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);

      RuntimeException thrown =
          assertThrows(
              RuntimeException.class,
              () -> coordinator.reorgReporting(hashV(1, 0), point(1, 0), branch(), false));

      assertSame(sink.rollbackFailure, thrown);
    }
  }

  @Test
  void aBatchOpenFailureIsThrownNotReported(@TempDir Path dir) {
    try (ChainDb db = chainTo(dir, 2, 100)) {
      Sink sink = new Sink();
      sink.beginFailure = new IllegalStateException("synthetic open failure");
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);

      RuntimeException thrown =
          assertThrows(
              RuntimeException.class,
              () -> coordinator.reorgReporting(hashV(1, 0), point(1, 0), branch(), false));

      assertSame(sink.beginFailure, thrown);
    }
  }

  @Test
  void aBatchCloseFailureAfterASuccessfulApplyIsThrownNotReported(@TempDir Path dir) {
    try (ChainDb db = chainTo(dir, 2, 100)) {
      Sink sink = new Sink();
      sink.endFailure = new IllegalStateException("synthetic close failure");
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);

      RuntimeException thrown =
          assertThrows(
              RuntimeException.class,
              () -> coordinator.reorgReporting(hashV(1, 0), point(1, 0), branch(), false));

      assertSame(sink.endFailure, thrown);
    }
  }

  @Test
  void aBatchCloseFailureReplacesTheReportOfARejectedBlock(@TempDir Path dir) {
    // The batch close runs in a finally after the rejection: its failure is what leaves the call,
    // and the store and the sinks are already at the block before the rejected one.
    try (ChainDb db = chainTo(dir, 2, 100)) {
      Sink sink = new Sink();
      sink.failApplyAtSlot = 300;
      sink.endFailure = new IllegalStateException("synthetic close failure");
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);

      RuntimeException thrown =
          assertThrows(
              RuntimeException.class,
              () -> coordinator.reorgReporting(hashV(1, 0), point(1, 0), branch(), false));

      assertSame(sink.endFailure, thrown, "the close failure, not a SwitchResult, leaves the call");
      assertEquals(2, tipNo(db), "the store is at the block before the rejected one");
      assertEquals(point(2, 1), sink.appliedPoint, "the sinks are at the block before it too");
    }
  }

  // ---------------------------------------------------------------- helpers

  private static ReorgCoordinator.RejectedBlock assertNotNull2(
      ReorgCoordinator.RejectedBlock rejected) {
    assertNotNull(rejected, "a rejected block must be reported");
    return rejected;
  }

  /** Stands in for a failure the registered classifier calls node-wide. */
  private static final class StorageLikeFailure extends RuntimeException {
    StorageLikeFailure() {
      super("synthetic storage failure");
    }
  }
}
