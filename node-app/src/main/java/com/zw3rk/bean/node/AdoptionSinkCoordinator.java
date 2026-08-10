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
 * holds the lock from {@link #beginReorgBatch()} through {@link #endReorgBatch()}, so local adoption
 * cannot interleave with its rollback/apply sequence.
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
