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
package com.zw3rk.bean.node.leios;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A single-thread, bounded-queue worker for the MONITOR-mode vote-time closure checks (ZD81).
 *
 * <p>The MONITOR check measures what ENFORCE would have refused, strictly after the vote has left,
 * so the contract on {@code LeiosProducerService} is that it must be provably unable to reduce
 * participation. Run inline on the single {@code leios-vote-pulse} thread, one slow check delayed
 * the next ranking block's vote. Here the pulse only {@link #submit enqueues}: it never blocks. A
 * full queue drops the check and counts it ({@link #dropped()}); MONITOR is a measurement, so a
 * dropped check loses a sample, never a vote. ENFORCE does not use the MONITOR instance: it must
 * decide before the vote. Its pre-window check runs on a second, separately named instance (see
 * {@code LeiosProducerService#maybePrecheckClosure}), which only moves the same check earlier; a
 * dropped pre-check falls back to the inline check at window time.
 */
public final class MonitorCheckWorker implements AutoCloseable {

  /** Checks that may wait behind the running one before further submissions are dropped. */
  public static final int DEFAULT_QUEUE = 32;

  private final ThreadPoolExecutor executor;
  private final AtomicLong submitted = new AtomicLong();
  private final AtomicLong dropped = new AtomicLong();
  private final AtomicLong completed = new AtomicLong();

  public MonitorCheckWorker(int queueCapacity) {
    this(queueCapacity, "leios-monitor-closure-check");
  }

  /** As {@link #MonitorCheckWorker(int)}, with the worker thread named {@code threadName}. */
  public MonitorCheckWorker(int queueCapacity, String threadName) {
    if (queueCapacity <= 0) {
      throw new IllegalArgumentException("queueCapacity must be positive: " + queueCapacity);
    }
    this.executor =
        new ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(queueCapacity),
            Thread.ofVirtual()
                .name(threadName)
                // WS78: a check's exception is logged and the worker goes on; an Error halts.
                .uncaughtExceptionHandler(com.zw3rk.bean.network.mux.NodeFatal.HANDLER)
                .factory(),
            new ThreadPoolExecutor.AbortPolicy());
  }

  /**
   * Queue {@code check}; never blocks and never throws.
   *
   * @return {@code true} when queued, {@code false} when dropped (queue full or worker closed)
   */
  public boolean submit(Runnable check) {
    try {
      executor.execute(
          () -> {
            try {
              check.run();
            } finally {
              completed.incrementAndGet();
            }
          });
      submitted.incrementAndGet();
      return true;
    } catch (RejectedExecutionException full) {
      dropped.incrementAndGet();
      return false;
    }
  }

  /**
   * Wait until every accepted check has finished, for at most {@code timeoutMillis}. A seam for
   * tests and shutdown; the vote pulse never calls it.
   *
   * @return {@code true} when idle on return
   */
  public boolean awaitIdle(long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    while (completed.get() < submitted.get()) {
      if (System.nanoTime() >= deadline) {
        return false;
      }
      Thread.sleep(2);
    }
    return true;
  }

  public long submitted() {
    return submitted.get();
  }

  public long dropped() {
    return dropped.get();
  }

  public long completed() {
    return completed.get();
  }

  @Override
  public void close() {
    executor.shutdownNow();
  }
}
