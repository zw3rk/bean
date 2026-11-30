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

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Serializes network, reorg and local-forge adoption through one state sink.
 *
 * <p>A self-forge is appended by {@code ForgeLoop} and then folded on the producer thread, while a
 * network follow may be folding concurrently. The underlying composite is atomic within one call,
 * but it is not a cross-caller monitor. This coordinator supplies that single writer. A reorg batch
 * holds the lock from {@link #beginReorgBatch()} through {@link #endReorgBatch()}, so local
 * adoption cannot interleave with its rollback/apply sequence.
 */
final class AdoptionSinkCoordinator implements BlockSink {
  private final BlockSink delegate;
  private final ReentrantLock lock = new ReentrantLock();

  AdoptionSinkCoordinator(BlockSink delegate) {
    this.delegate = java.util.Objects.requireNonNull(delegate, "delegate");
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    lock.lock();
    try {
      delegate.applyBlock(point, rawBlock);
    } finally {
      lock.unlock();
    }
  }

  /**
   * L-A3 — adopt a locally forged block only if it is still on the selected chain, deciding and
   * applying under the one adoption lock.
   *
   * <p>{@code ForgeLoop} links the block into the {@code ChainDb} outside this lock, and a reorg
   * switches the {@code ChainDb} outside it too. So a delayed self-adoption can find its block
   * already displaced, and applying it would fold an orphan into every derived state. Checking
   * membership <em>before</em> taking the lock is not enough: the reorg's sink phase could complete
   * between the check and the apply.
   *
   * <p>Under the lock the check is sound in both orders. Every reorg takes this lock (its {@link
   * #adoptionScope()}) BEFORE it switches the {@code ChainDb} and holds it through the whole sink
   * phase. If the switch came before the check, the block is no longer selected and is discarded.
   * If the reorg comes after, its scope waits for this method to return, and its sink phase then
   * rolls the sinks back to the fork point, which lies below the block — so the block is unwound. A
   * block appended on the NEW tip after the switch self-adopts only after the reorg's batch has
   * closed, i.e. in chain order. {@code afterApply} (the mempool drain of the block's transactions)
   * runs inside the lock for the same reason: a rollback that re-admits drained transactions must
   * never run between the apply and the drain.
   *
   * <p>Lock order (E21): the canonical order is reorg coordinator -&gt; {@code lock} -&gt; chainDb
   * monitor. Callers must NOT hold the chainDb monitor when calling this method (see {@link
   * ReorgCoordinator#reorgReportingGuarded} and {@link ProducerWiring#selfAdoptForged}); the
   * monitor is taken briefly and last, by {@code stillSelected} and by the sinks' own store reads.
   * Taking the monitor first and then this lock deadlocks against a concurrent reorg, whose sinks
   * read the store while holding {@code lock}.
   *
   * @return whether the block was applied; {@code false} means it was displaced and nothing ran
   */
  boolean adoptLocal(
      LedgerPoint point,
      byte[] rawBlock,
      java.util.function.BooleanSupplier stillSelected,
      Runnable afterApply) {
    lock.lock();
    try {
      if (!stillSelected.getAsBoolean()) {
        return false;
      }
      delegate.applyBlock(point, rawBlock);
      afterApply.run();
      return true;
    } finally {
      lock.unlock();
    }
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
    lock.lock();
    try {
      delegate.applyBlock(point, rawBlock, endorserBlockTxBodies);
    } finally {
      lock.unlock();
    }
  }

  @Override
  public void applyDecoded(PreDecodedBlock pre) {
    lock.lock();
    try {
      delegate.applyDecoded(pre);
    } finally {
      lock.unlock();
    }
  }

  @Override
  public void rollbackTo(LedgerPoint point) {
    lock.lock();
    try {
      delegate.rollbackTo(point);
    } finally {
      lock.unlock();
    }
  }

  /**
   * E21: the ordering scope. Takes the one adoption lock (reentrant with the per-call and batch
   * acquisitions inside it) and then opens the delegate's scope, so the mempool sink publishes
   * reorg-in-flight only once this thread owns the order. Closing releases the delegate scope and
   * then the lock, in a {@code finally}.
   */
  /**
   * HC21: run {@code action} between two whole adoptions (under the ordering lock alone, without
   * opening the sinks' adoption scopes), so a LocalStateQuery acquire sees every sink at the same
   * point.
   */
  <T> T underOrderingLock(java.util.function.Supplier<T> action) {
    lock.lock();
    try {
      return action.get();
    } finally {
      lock.unlock();
    }
  }

  @Override
  public AdoptionScope adoptionScope() {
    lock.lock();
    AdoptionScope inner;
    try {
      inner = delegate.adoptionScope();
    } catch (RuntimeException | Error e) {
      lock.unlock();
      throw e;
    }
    return () -> {
      try {
        inner.close();
      } finally {
        lock.unlock();
      }
    };
  }

  /**
   * The ordering lock alone, without opening the delegate's reorg scope (so the mempool sink does
   * not publish reorg-in-flight). For a caller that must keep local adoption and followed applies
   * out of a multi-step read or rebuild of the same sinks (the deep re-anchor re-derive, ZD10).
   * Reentrant; the same lock {@link #adoptLocal} takes.
   */
  AdoptionScope orderingLock() {
    lock.lock();
    return lock::unlock;
  }

  /**
   * Fold-l0 S3: the boot/catch-up replay view of a core sink. Each call runs under this same
   * ordering lock, so the replay's per-block publishes (the volatile-tip publisher is the
   * composite's last member) satisfy its debug ordering check — without routing replay through
   * the coordinator itself, which would drag the observer layers the coordinator sits outside
   * (Leios announcements, the nonce engine, egress credits) into the replay. The follow path is
   * untouched: it keeps using this coordinator directly. Reentrant: a replay that already holds
   * the lock (the deep re-anchor re-derive) nests.
   */
  BlockSink guardReplaySink(BlockSink sink) {
    java.util.Objects.requireNonNull(sink, "sink");
    return new ReplayGuard(sink);
  }

  /**
   * The per-call lock half of {@link #guardReplaySink}. Reads ({@code appliedPoint}) pass
   * straight through, exactly as today; every mutation and every scope passes under the lock.
   * Per call — including the batch brackets, unlike the coordinator, which holds across a
   * batch: no replay driver batches today, so the shapes coincide everywhere the guard runs.
   */
  private final class ReplayGuard implements BlockSink {
    private final BlockSink sink;

    private ReplayGuard(BlockSink sink) {
      this.sink = sink;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      lock.lock();
      try {
        sink.applyBlock(point, rawBlock);
      } finally {
        lock.unlock();
      }
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, java.util.List<byte[]> ebTxs) {
      lock.lock();
      try {
        sink.applyBlock(point, rawBlock, ebTxs);
      } finally {
        lock.unlock();
      }
    }

    @Override
    public void applyCertifiedBlock(
        LedgerPoint point, byte[] rawBlock, java.util.List<byte[]> closure) {
      lock.lock();
      try {
        sink.applyCertifiedBlock(point, rawBlock, closure);
      } finally {
        lock.unlock();
      }
    }

    @Override
    public void applyDecoded(com.zw3rk.bean.consensus.runtime.PreDecodedBlock pre) {
      lock.lock();
      try {
        sink.applyDecoded(pre);
      } finally {
        lock.unlock();
      }
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      lock.lock();
      try {
        sink.rollbackTo(point);
      } finally {
        lock.unlock();
      }
    }

    @Override
    public void beginReorgBatch() {
      lock.lock();
      try {
        sink.beginReorgBatch();
      } finally {
        lock.unlock();
      }
    }

    @Override
    public void endReorgBatch() {
      lock.lock();
      try {
        sink.endReorgBatch();
      } finally {
        lock.unlock();
      }
    }

    @Override
    public boolean realignTo(LedgerPoint resumePoint) {
      lock.lock();
      try {
        return sink.realignTo(resumePoint);
      } finally {
        lock.unlock();
      }
    }

    @Override
    public AdoptionScope adoptionScope() {
      lock.lock();
      AdoptionScope inner;
      try {
        inner = sink.adoptionScope();
      } catch (RuntimeException | Error e) {
        lock.unlock();
        throw e;
      }
      return () -> {
        try {
          inner.close();
        } finally {
          lock.unlock();
        }
      };
    }

    @Override
    public java.util.Optional<LedgerPoint> appliedPoint() {
      return sink.appliedPoint();
    }
  }

  /** Test seam: whether the calling thread holds the ordering lock. */
  boolean isOrderingHeldByCurrentThread() {
    return lock.isHeldByCurrentThread();
  }

  /** Test seam: the calling thread's ordering-lock hold count (0 when not held). */
  int orderingHoldCount() {
    return lock.getHoldCount();
  }

  @Override
  public void beginReorgBatch() {
    lock.lock();
    try {
      delegate.beginReorgBatch();
    } catch (RuntimeException | Error e) {
      lock.unlock();
      throw e;
    }
  }

  @Override
  public void endReorgBatch() {
    try {
      delegate.endReorgBatch();
    } finally {
      lock.unlock();
    }
  }

  @Override
  public Optional<LedgerPoint> appliedPoint() {
    lock.lock();
    try {
      return delegate.appliedPoint();
    } finally {
      lock.unlock();
    }
  }

  @Override
  public boolean realignTo(LedgerPoint resumePoint) {
    lock.lock();
    try {
      return delegate.realignTo(resumePoint);
    } finally {
      lock.unlock();
    }
  }
}
