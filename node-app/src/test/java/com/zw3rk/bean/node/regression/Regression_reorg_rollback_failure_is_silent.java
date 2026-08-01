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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.ReorgCoordinator;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>P3 — reorg atomicity, made observable</b> ({@code lode/plan/leios-fork-recovery.md}; evidence
 * {@code lode/research/leios/eb-park-cascade.md} §"Latent, not causal here").
 *
 * <p>Two gaps in {@code ReorgCoordinator.reorg}'s failure path, both of which end in the exact
 * silent corruption the surrounding code exists to prevent — the chain store leading the derived
 * sinks, so a later adoption computes its ancestor from the advanced store and <b>gap-skips</b> the
 * unapplied blocks through the per-sink idempotency guards (σ-drift #35):
 *
 * <ol>
 *   <li>the return of {@code chainDb.rollbackTo} was <b>ignored</b>. It is {@code false} when the
 *       target is outside the volatile fragment or the roll would exceed {@code k} ({@code
 *       ChainDb.rollbackToLocked}) — and the recovery then <em>printed</em> a rollback that never
 *       happened, leaving the store on the failed branch while the sinks sat at the ancestor;
 *   <li>{@code healUnappliedLocalBlocks} and the {@code sink.rollbackTo} sat <b>outside</b> the
 *       guarded apply loop, so a throw from either left the store already switched to the new
 *       branch with neither rollback run.
 * </ol>
 *
 * <p>Both must fail <b>loud</b>: the store restored to the common ancestor and a typed, named
 * failure — never a rollback that silently did not happen.
 */
final class Regression_reorg_rollback_failure_is_silent {

  /** A sink that throws on a chosen block, and records rollbacks. */
  private static final class ThrowingSink implements BlockSink {
    private final long throwOnSlot;
    private final boolean throwOnHeal;
    final List<Long> applied = new ArrayList<>();
    final List<Long> rolledBackTo = new ArrayList<>();
    LedgerPoint appliedPoint;

    ThrowingSink(long throwOnSlot, boolean throwOnHeal, LedgerPoint appliedPoint) {
      this.throwOnSlot = throwOnSlot;
      this.throwOnHeal = throwOnHeal;
      this.appliedPoint = appliedPoint;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      if (point.slot() == throwOnSlot) {
        throw new IllegalStateException("synthetic sink failure at slot " + point.slot());
      }
      applied.add(point.slot());
      appliedPoint = point;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      if (throwOnHeal) {
        throw new IllegalStateException("synthetic sink rollback failure");
      }
      rolledBackTo.add(point.slot());
      applied.removeIf(slot -> slot > point.slot());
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

  @Test
  void aRefusedChainRollbackAfterAFailedApplyMustNotBeReportedAsDone(@TempDir Path dir) {
    // k = 2. The branch is FOUR blocks, so once switchToFork has appended them the chain tip is
    // four above the ancestor — and rolling back to that ancestor now EXCEEDS k, so
    // ChainDb.rollbackTo refuses it and returns false. The sink throws on the very first branch
    // block, which is exactly when the recovery targets the ancestor.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2)) {
      ThrowingSink sink = new ThrowingSink(200L, false, point(1, 0));
      db.addBlock(storedBlock(0, 0, new byte[0]));
      db.addBlock(storedBlock(1, 0, hashV(0, 0)));
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);

      List<ReorgCoordinator.ForkBlock> branch =
          List.of(
              fork(2, 1, hashV(1, 0)),
              fork(3, 1, hashV(2, 1)),
              fork(4, 1, hashV(3, 1)),
              fork(5, 1, hashV(4, 1)));

      RuntimeException thrown =
          assertThrows(
              RuntimeException.class,
              () -> coordinator.reorg(hashV(1, 0), point(1, 0), branch),
              "the failed apply still propagates");

      // The chain rollback was REFUSED, so the store is still on the branch while the sinks are at
      // the ancestor — the silent gap-skip. It must be reported as its own, named failure.
      assertEquals(5, db.tip().orElseThrow().blockNo(), "the store really is still on the branch");
      assertTrue(
          thrown instanceof ReorgCoordinator.ChainRollbackRefusedException,
          "a refused chain rollback must surface as its own failure, not as the sink's apply error"
              + " — got "
              + thrown.getClass().getName());
      assertNotNull(thrown.getCause(), "the original apply failure stays attached as the cause");
    }
  }

  @Test
  void aThrowFromTheHealOrRollbackLeavesTheStoreAtTheCommonAncestor(@TempDir Path dir) {
    // The heal walk / sink rollback sat OUTSIDE the guarded loop: a throw there left switchToFork's
    // advance in place with NEITHER rollback run. The store must come back to the ancestor.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      ThrowingSink sink = new ThrowingSink(-1L, true, point(1, 0));
      db.addBlock(storedBlock(0, 0, new byte[0]));
      db.addBlock(storedBlock(1, 0, hashV(0, 0)));
      db.addBlock(storedBlock(2, 0, hashV(1, 0)));
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);

      List<ReorgCoordinator.ForkBlock> branch =
          List.of(fork(2, 1, hashV(1, 0)), fork(3, 1, hashV(2, 1)));

      assertThrows(
          RuntimeException.class,
          () -> coordinator.reorg(hashV(1, 0), point(1, 0), branch),
          "the heal/rollback failure propagates");

      assertEquals(
          1,
          db.tip().orElseThrow().blockNo(),
          "the store must be restored to the common ancestor — never left advanced with no sink"
              + " rollback (the silent gap-skip, σ-drift #35)");
    }
  }
}
