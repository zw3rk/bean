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
package com.zw3rk.bean.consensus;

import com.zw3rk.bean.network.mux.NodeFatal;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The production {@link ForgeTelemetrySink} (P0.3 / task #141): a <b>bounded, single-consumer,
 * FIFO</b> drain that lifts the post-append forge log + the per-forge CSV writes off the
 * block-producer thread so the append→announce path carries only the ChainDB append + {@code
 * notifyAll}.
 *
 * <p><b>Single consumer, so order is preserved.</b> One virtual thread polls a FIFO {@link
 * ArrayBlockingQueue} and runs each task to completion before the next. The block-producer thread
 * forges pools sequentially and {@link #submit}s their telemetry in order, so the drain writes the
 * CSV rows in exactly that order — block <i>N</i>'s row before block <i>N+1</i>'s.
 *
 * <p><b>Bounded + non-blocking, so it never wedges the forge.</b> {@link #submit} does a
 * non-blocking {@code offer}; if the queue is full (telemetry falling behind — never expected at ~1
 * forge/slot) the task is dropped and {@link #dropped()} is bumped rather than blocking the one
 * thread that must announce first. A telemetry task that throws is swallowed (it must never kill
 * the drain, and never a forge).
 *
 * <p>{@link #close()} stops accepting work, drains whatever is still queued, and joins the consumer
 * — a deterministic flush used at producer shutdown and to make the ordering guarantee testable.
 */
public final class AsyncForgeTelemetry implements ForgeTelemetrySink, AutoCloseable {

  private static final System.Logger LOG = System.getLogger(AsyncForgeTelemetry.class.getName());

  /**
   * Ample for ~1 forge/slot; a full queue means telemetry stalled, and dropping is the safe act.
   */
  public static final int DEFAULT_CAPACITY = 1024;

  private final BlockingQueue<Runnable> queue;
  private final Thread drain;
  private final AtomicLong dropped = new AtomicLong();
  private volatile boolean accepting = true;

  /** A drain with the {@link #DEFAULT_CAPACITY} bound. */
  public AsyncForgeTelemetry() {
    this(DEFAULT_CAPACITY);
  }

  public AsyncForgeTelemetry(int capacity) {
    if (capacity <= 0) {
      throw new IllegalArgumentException("capacity must be positive: " + capacity);
    }
    this.queue = new ArrayBlockingQueue<>(capacity);
    // WS78: node-wide. A task's RuntimeException is logged (runSafely); anything else halts the
    // node (NodeFatal) instead of silently ending all forge telemetry.
    this.drain =
        Thread.ofVirtual()
            .name("forge-telemetry-drain")
            .uncaughtExceptionHandler(NodeFatal.HANDLER)
            .start(this::drainLoop);
  }

  @Override
  public void submit(Runnable task) {
    if (task == null) {
      return;
    }
    // Non-blocking: never park the block-producer thread on a full queue. A drop is a lost
    // telemetry row, never a lost or delayed forge.
    if (!accepting || !queue.offer(task)) {
      dropped.incrementAndGet();
    }
  }

  /** The single-consumer loop: run each queued task to completion, in FIFO order. */
  private void drainLoop() {
    // Keep draining while still accepting, or until the queue empties after close() (the flush).
    while (accepting || !queue.isEmpty()) {
      try {
        Runnable task = queue.poll(50, TimeUnit.MILLISECONDS);
        if (task != null) {
          runSafely(task);
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    // Best-effort final sweep of anything enqueued in the close() window.
    for (Runnable task = queue.poll(); task != null; task = queue.poll()) {
      runSafely(task);
    }
  }

  private static void runSafely(Runnable task) {
    try {
      task.run();
    } catch (RuntimeException e) {
      // Telemetry must never break the drain (and thus never a forge). Swallow + note.
      LOG.log(System.Logger.Level.WARNING, "forge-telemetry: task failed: " + e);
    }
  }

  /** How many tasks were dropped because the bounded queue was full (or after close). */
  public long dropped() {
    return dropped.get();
  }

  /**
   * Stop accepting new work, let the consumer drain what remains, and join it — a deterministic
   * flush. Idempotent; bounded join so a stuck task cannot hang shutdown.
   */
  @Override
  public void close() {
    accepting = false;
    try {
      drain.join(Duration.ofSeconds(5));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    // A submit that read accepting == true just before the flip can still offer afterwards,
    // after the drain already observed an empty queue and exited. Reap those residuals here so
    // each is counted in dropped() rather than silently lost without ever running.
    for (Runnable task = queue.poll(); task != null; task = queue.poll()) {
      dropped.incrementAndGet();
    }
  }
}
