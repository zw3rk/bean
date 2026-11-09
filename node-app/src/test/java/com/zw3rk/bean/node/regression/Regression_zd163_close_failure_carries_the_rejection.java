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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.ReorgCoordinator;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD163: when the batch close fails after a branch block was rejected, the close failure still
 * leaves the call (pinned by {@code Regression_cbd_reorg_reports_a_rejected_block}), but the
 * rejection's cause rides along as a suppressed exception instead of vanishing.
 */
final class Regression_zd163_close_failure_carries_the_rejection {

  private static final class Sink implements BlockSink {
    final RuntimeException applyFailure = new IllegalStateException("synthetic apply failure");
    final RuntimeException endFailure = new IllegalStateException("synthetic close failure");
    boolean failApply;
    boolean failEnd;
    LedgerPoint appliedPoint;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      if (failApply && point.slot() == 300) {
        throw applyFailure;
      }
      appliedPoint = point;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      appliedPoint = point;
    }

    @Override
    public void endReorgBatch() {
      if (failEnd) {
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

  private static ChainDb.Block stored(int n, int variant, byte[] prev) {
    return new ChainDb.Block(
        n, 100L * n, hashV(n, variant), prev, new byte[] {(byte) n}, new byte[] {(byte) (n + 50)});
  }

  private static ReorgCoordinator.ForkBlock fork(int n, int variant, byte[] prev) {
    return new ReorgCoordinator.ForkBlock(
        stored(n, variant, prev), point(n, variant), new byte[] {(byte) (n + 200)});
  }

  private static ChainDb chainTo(Path dir, int tip) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100);
    byte[] prev = new byte[0];
    for (int n = 0; n <= tip; n++) {
      db.addBlock(stored(n, 0, prev));
      prev = hashV(n, 0);
    }
    return db;
  }

  private static List<ReorgCoordinator.ForkBlock> branch() {
    return List.of(fork(2, 1, hashV(1, 0)), fork(3, 1, hashV(2, 1)), fork(4, 1, hashV(3, 1)));
  }

  @Test
  void theCloseFailureCarriesTheRejectionAsSuppressed(@TempDir Path dir) {
    try (ChainDb db = chainTo(dir, 2)) {
      Sink sink = new Sink();
      sink.failApply = true;
      sink.failEnd = true;
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);

      RuntimeException thrown =
          assertThrows(
              RuntimeException.class,
              () -> coordinator.reorgReporting(hashV(1, 0), point(1, 0), branch(), false));

      assertSame(sink.endFailure, thrown, "the close failure still leaves the call");
      assertEquals(1, thrown.getSuppressed().length);
      assertSame(sink.applyFailure, thrown.getSuppressed()[0], "the rejection's cause is kept");
    }
  }

  @Test
  void aCloseFailureWithNothingInFlightCarriesNoSuppressed(@TempDir Path dir) {
    try (ChainDb db = chainTo(dir, 2)) {
      Sink sink = new Sink();
      sink.failEnd = true;
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);

      RuntimeException thrown =
          assertThrows(
              RuntimeException.class,
              () -> coordinator.reorgReporting(hashV(1, 0), point(1, 0), branch(), false));

      assertSame(sink.endFailure, thrown);
      assertEquals(0, thrown.getSuppressed().length);
    }
  }
}
