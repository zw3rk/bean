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

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * How far the certified-EB fold has got: the slot of the last block the UTxO {@link
 * EbFoldingBlockSink} finished (with its closure, or conceded body-only), lowered by a rollback.
 *
 * <p>bean stores a block in the ChainDb, and so shows it to LocalChainSync, <em>before</em> the
 * fold has obtained a CertRB's closure ({@code NodeFollower.persistFollowedBlock}, the reorg path,
 * and the forge's #169 announce buffer, which serves a forged block before it is stored). Upstream
 * adopts a CertRB only once it holds the closure, so its N2C server never meets this gap. The N2C
 * source ({@link N2cCertRbClosures}) therefore waits until the fold has finished the CertRB's slot
 * before it calls a closure missing.
 *
 * <p>{@link #tracking()} is false until a fold sink is wired ({@link #folded} or {@link
 * #rolledBack} called once); without one the source waits for the closure alone, bounded.
 */
final class CertRbFoldProgress implements EbFoldingBlockSink.FoldObserver {

  private final ReentrantLock lock = new ReentrantLock();
  private final Condition moved = lock.newCondition();
  private long foldedSlot = Long.MIN_VALUE; // guarded by lock
  private byte[] foldedHash; // the block foldedSlot came from; guarded by lock
  // Every block at or below this slot was finished before this process folded anything (the point
  // the fold resumed at). Slot-only on purpose: the resume point need not be a stored block (an
  // overlay ahead of the chain store, a snapshot anchor). Lowered by a rollback or a realign.
  private long resumedSlot = Long.MIN_VALUE; // guarded by lock
  private volatile boolean tracking;

  @Override
  public void folded(LedgerPoint point) {
    update(point, true);
  }

  @Override
  public void rolledBack(LedgerPoint point) {
    update(point, false);
  }

  /** The fold resumes at {@code slot}: the blocks at or below it are history to it. */
  void resumedAt(long slot) {
    lock.lock();
    try {
      tracking = true;
      resumedSlot = Math.max(resumedSlot, slot);
      moved.signalAll();
    } finally {
      lock.unlock();
    }
  }

  private void update(LedgerPoint point, boolean forward) {
    lock.lock();
    try {
      tracking = true;
      if (!forward || point.slot() >= foldedSlot) {
        foldedSlot = point.slot();
        foldedHash = point.hash() == null ? null : point.hash().clone();
      }
      if (!forward) {
        resumedSlot = Math.min(resumedSlot, point.slot()); // what is above it will be refolded
      }
      moved.signalAll();
    } finally {
      lock.unlock();
    }
  }

  /** Whether a fold reports here. */
  boolean tracking() {
    return tracking;
  }

  /** Whether the fold has finished a block at or above {@code slot} (on any chain). */
  boolean foldedThrough(long slot) {
    return foldedThrough(slot, hash -> true);
  }

  /**
   * Whether the fold has finished a block at or above {@code slot} on the chain {@code onChain}
   * accepts. A reorg stores the new branch before it rolls the fold back ({@code ReorgCoordinator}:
   * {@code switchToFork}, then {@code sink.rollbackTo}); in that gap the fold's last block is on
   * the displaced branch, so it does not count as having finished the new one.
   */
  boolean foldedThrough(long slot, java.util.function.Predicate<byte[]> onChain) {
    byte[] hash;
    lock.lock();
    try {
      if (slot <= resumedSlot) {
        return true; // history: finished before this process folded anything
      }
      if (foldedSlot < slot) {
        return false;
      }
      hash = foldedHash;
    } finally {
      lock.unlock();
    }
    return hash == null || onChain.test(hash);
  }

  /**
   * Wait up to {@code nanos} for the fold to move (any update). The caller re-checks after it, so a
   * move between its check and this wait costs at most {@code nanos}. Interrupts are kept and end
   * the wait.
   */
  void awaitMove(long nanos) {
    lock.lock();
    try {
      if (nanos <= 0) {
        return;
      }
      moved.await(nanos, TimeUnit.NANOSECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } finally {
      lock.unlock();
    }
  }
}
