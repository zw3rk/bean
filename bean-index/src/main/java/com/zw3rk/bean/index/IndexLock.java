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
package com.zw3rk.bean.index;

import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

/**
 * The concurrency gate for a single live index instance (ADR: bean-index 100k-scaling, step 1).
 *
 * <p>Replaces the previous global {@code synchronized(index)} monitor that serialized <em>all</em>
 * reads across every query surface onto one core. Here readers share a read lock and run
 * concurrently; the single follow-thread writer (block apply / rollback) and {@code close()} take
 * the exclusive write lock. This is correct for every backend because the only data-race hazard is
 * a reader observing a half-written {@code HashMap} (snapshot / LSM-overlay) — which the write lock
 * excludes — while RocksDB's native reads are already thread-safe.
 *
 * <p><b>Invariants.</b> Reads must never upgrade to a write under the same {@code IndexLock}
 * ({@link ReentrantReadWriteLock} read→write upgrade deadlocks); the writer's internal reads (undo
 * capture) run while already holding the write lock and call the raw index methods directly, never
 * {@link #read}. {@code close()} takes the write lock so it cannot free state (e.g. native RocksDB
 * column-family handles) while a read is in flight — preserving the use-after-close fix.
 */
public final class IndexLock {

  private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

  /** Run {@code read} under the shared read lock; many readers proceed concurrently. */
  public <T> T read(Supplier<T> read) {
    lock.readLock().lock();
    try {
      return read.get();
    } finally {
      lock.readLock().unlock();
    }
  }

  /** Run {@code mutate} under the exclusive write lock (excludes all readers and other writers). */
  public void write(Runnable mutate) {
    lock.writeLock().lock();
    try {
      mutate.run();
    } finally {
      lock.writeLock().unlock();
    }
  }

  /**
   * The exclusive write lock, for teardown paths ({@code close()}) that may throw checked
   * exceptions and so cannot use {@link #write(Runnable)}. Callers must {@code lock()} then
   * {@code unlock()} in a try/finally.
   */
  public Lock writeLock() {
    return lock.writeLock();
  }
}
