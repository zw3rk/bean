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
package com.zw3rk.bean.plutus.uplc;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Run a task on a thread with a large, FIXED stack, propagating its result or throwable.
 *
 * <p>The UPLC flat decoder and several {@code Data} builtins are recursive-descent; their nesting
 * depth is attacker-influenced (a small adversarial script / a deep redeemer). On a default ~512
 * KiB platform stack that overflows with an uncatchable {@code StackOverflowError} — a phase-2 DoS,
 * and being {@code -Xss}-dependent, a consensus-divergence + a follower wedge (one node
 * crashes/rejects, another with a bigger stack succeeds). Running on a large fixed stack makes an
 * <em>explicit</em> depth cap (not the host {@code -Xss}) the boundary: realistic-but-deep inputs
 * are handled exactly like cardano-node (no wedge), and a truly-pathological one fails closed with
 * a clean exception. (lode/research/fuzzing/uplc-attack-surface.md U-1/U-2.)
 *
 * <p>{@code DeepStack} provides 128 MiB stack isolation: a per-call handoff only when the caller is
 * not already on a DeepStack thread (nested {@code run} calls execute inline, so a bounded pool can
 * never deadlock on itself). Budget enforcement (not thread interruption) bounds CEK loops; the
 * interruption path below exists only to fail a blocked caller closed.
 */
final class DeepStack {

  private DeepStack() {}

  /**
   * 128 MiB — reserved (not committed) virtual stack, sized well above the decoder/Data depth caps.
   */
  static final long STACK_SIZE_BYTES = 128L << 20;

  private static final AtomicLong ID = new AtomicLong();

  /**
   * A 128 MiB-stack daemon worker, recognizable so nested {@link #run} calls execute inline on it
   * instead of hopping threads (and allocating) again.
   */
  private static final class DeepStackThread extends Thread {
    DeepStackThread(Runnable target) {
      super(null, target, "bean-uplc-deep-stack-" + ID.incrementAndGet(), STACK_SIZE_BYTES);
      setDaemon(true);
    }
  }

  /**
   * Bounded pool of 128 MiB-stack daemon workers: at most the core count are ever alive, idle ones
   * retire after a minute, and the unbounded queue means submission never blocks. Nested {@link
   * #run} calls execute inline via the {@code instanceof} fast path below, so a pool worker never
   * waits on the pool — the bound cannot deadlock.
   */
  private static final ExecutorService POOL;

  static {
    int workers = Math.max(4, Runtime.getRuntime().availableProcessors());
    ThreadPoolExecutor pool =
        new ThreadPoolExecutor(
            workers,
            workers,
            60L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            DeepStackThread::new);
    pool.allowCoreThreadTimeOut(true);
    POOL = pool;
  }

  static <T> T run(String name, Supplier<T> task) {
    // Fast path: already on a DeepStack thread — run in place, no second thread handoff.
    if (Thread.currentThread() instanceof DeepStackThread) {
      return task.get();
    }
    Future<T> future = POOL.submit(task::get);
    try {
      return future.get();
    } catch (InterruptedException e) {
      future.cancel(true);
      Thread.currentThread().interrupt();
      throw new IllegalStateException(name + " interrupted", e);
    } catch (ExecutionException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException re) {
        throw re;
      }
      if (cause instanceof Error err) {
        throw err;
      }
      throw new IllegalStateException(cause);
    }
  }
}
