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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD163: the reorg's {@code finally} used to re-throw an {@code endReorgBatch} failure over the
 * in-flight exception, discarding the rejected-block result the caller classifies the peer on. The
 * close failure is now attached as suppressed; with no failure in flight it still escapes.
 */
final class Regression_zd163_reorg_close_failure_does_not_mask_the_rejection {

  /** Applies fine unless armed to reject a branch block; endReorgBatch always fails. */
  private static final class ClosingFailsSink implements BlockSink {
    final RuntimeException applyFailure = new RuntimeException("boom-apply");
    final RuntimeException closeFailure = new RuntimeException("boom-close");
    boolean rejectBranch;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      if (rejectBranch && point.slot() >= 200L) {
        throw applyFailure;
      }
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}

    @Override
    public void endReorgBatch() {
      throw closeFailure;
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

  private static ReorgCoordinator.ForkBlock fork(int n, int variant, byte[] prev) {
    ChainDb.Block stored =
        new ChainDb.Block(
            n, 100L * n, hashV(n, variant), prev, new byte[] {(byte) n}, new byte[] {(byte) n});
    return new ReorgCoordinator.ForkBlock(stored, point(n, variant), new byte[] {(byte) n});
  }

  private static ChainDb open(java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100);
    for (int n = 0; n <= 3; n++) {
      byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
      db.addBlock(
          new ChainDb.Block(
              n, 100L * n, hash(n), prev, new byte[] {(byte) n}, new byte[] {(byte) n}));
    }
    return db;
  }

  @Test
  void aCloseFailureAfterARejectedBranchBlockKeepsTheRejectionResult(
      @TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir)) {
      ClosingFailsSink sink = new ClosingFailsSink();
      sink.rejectBranch = true;
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);

      ReorgCoordinator.SwitchResult result =
          coordinator.reorgReporting(
              hash(1), point(1, 0), List.of(fork(2, 1, hash(1)), fork(3, 1, hashV(2, 1))), false);

      assertFalse(result.switched());
      assertEquals(0, result.rejected().index());
      assertSame(sink.applyFailure, result.rejected().cause());
      assertTrue(
          List.of(result.rejected().cause().getSuppressed()).contains(sink.closeFailure),
          "the close failure rides along as suppressed");
    }
  }

  @Test
  void aCloseFailureWithNothingInFlightStillEscapes(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir)) {
      ClosingFailsSink sink = new ClosingFailsSink();
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);

      RuntimeException thrown =
          assertThrows(
              RuntimeException.class,
              () -> coordinator.reorg(hash(1), point(1, 0), List.of(fork(2, 1, hash(1)))));
      assertSame(sink.closeFailure, thrown);
    }
  }
}
