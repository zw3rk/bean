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
package com.zw3rk.bean.node.relay;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Test-only latest-wins source for relay block-push tests.
 *
 * <p>The forge-facing production bridge remains in the retained node application. This fixture
 * exercises the relay-side {@link RelayBlockPushClient.BlockSource} contract without importing that
 * application or the consensus forge loop into relay-runtime's test closure.
 */
public final class RelayBlockPushFeed implements RelayBlockPushClient.BlockSource {

  private volatile long version;
  private volatile boolean closed;
  private byte[] header;
  private byte[] block;
  private final ReentrantLock changeLock = new ReentrantLock();
  private final Condition changed = changeLock.newCondition();

  public synchronized void offer(byte[] ns8Header, byte[] cardanoBlock) {
    header = ns8Header.clone();
    block = cardanoBlock.clone();
    changeLock.lock();
    try {
      version++;
      changed.signalAll();
    } finally {
      changeLock.unlock();
    }
  }

  @Override
  public long currentVersion() {
    return version;
  }

  @Override
  public Optional<Next> awaitNext(long lastVersion, Duration timeout) {
    long deadline = System.nanoTime() + timeout.toNanos();
    changeLock.lock();
    try {
      while (version <= lastVersion && !closed) {
        long left = deadline - System.nanoTime();
        if (left <= 0) {
          return Optional.empty();
        }
        changed.awaitNanos(left);
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return Optional.empty();
    } finally {
      changeLock.unlock();
    }
    synchronized (this) {
      if (version <= lastVersion || header == null) {
        return Optional.empty();
      }
      return Optional.of(new Next(version, header, block));
    }
  }

  public void close() {
    changeLock.lock();
    try {
      closed = true;
      changed.signalAll();
    } finally {
      changeLock.unlock();
    }
  }
}
