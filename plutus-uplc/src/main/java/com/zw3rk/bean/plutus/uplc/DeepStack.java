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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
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
 *
 * <p>The uncontended handoff goes through a single-slot synchronous baton ({@code BatonWorker}) on
 * a dedicated daemon {@code DeepStackThread}: no {@code FutureTask}, no queue node, no lock — a
 * volatile state word plus {@code LockSupport} park/unpark. Concurrent callers that lose the {@code
 * compareAndSet} race fall back to the pool immediately and never block each other.
 */
public final class DeepStack {

  private DeepStack() {}

  /**
   * 128 MiB — reserved (not committed) virtual stack, sized well above the decoder/Data depth caps.
   */
  static final long STACK_SIZE_BYTES = 128L << 20;

  /**
   * Nesting depth at which a recursive Data/CBOR walker hops from the caller's thread to a {@link
   * #run} worker. The CEK loop and the flat decoder are iterative, so normal scripts never pay a
   * thread handoff; only a walker whose attacker-shaped nesting actually crosses this depth (far
   * below any platform stack's frame budget, far above real Data) pays one — and then the whole
   * remaining subtree computes on the 128 MiB stack under the unchanged explicit depth cap.
   */
  static final int DEEP_HOP_DEPTH = 128;

  /** Whether the current thread is already a DeepStack worker (nested hops then run in place). */
  static boolean onDeepStackThread() {
    return Thread.currentThread() instanceof DeepStackThread;
  }

  private static final AtomicLong ID = new AtomicLong();

  /**
   * A 128 MiB-stack daemon worker, recognizable so nested {@link #run} calls execute inline on it
   * instead of hopping threads (and allocating) again.
   */
  private static final class DeepStackThread extends Thread {
    DeepStackThread(Runnable target) {
      this(target, "bean-uplc-deep-stack-" + ID.incrementAndGet());
    }

    DeepStackThread(Runnable target, String name) {
      super(null, target, name, STACK_SIZE_BYTES);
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
            runnable -> new DeepStackThread(runnable));
    pool.allowCoreThreadTimeOut(true);
    POOL = pool;
  }

  /**
   * Run {@code task} on a 128 MiB-stack thread, propagating its result or throwable: {@code
   * RuntimeException} and {@code Error} propagate as the same instance, any other throwable arrives
   * wrapped in an {@code IllegalStateException}. A caller that is already on a DeepStack thread
   * runs in place; an uncontended caller hands off through the lock-free baton; a contended caller
   * falls back to the pool. An interrupted caller fails closed with {@code IllegalStateException}
   * ({@code name + " interrupted"}) and a restored interrupt flag.
   */
  public static <T> T run(String name, Supplier<T> task) {
    // Fast path: already on a DeepStack thread — run in place, no second thread handoff.
    if (Thread.currentThread() instanceof DeepStackThread) {
      return task.get();
    }
    if (BATON.busy.compareAndSet(false, true)) {
      return BATON.execute(name, task);
    }
    return runOnPool(name, task);
  }

  /** The pre-baton handoff, kept as the contended-caller fallback: submit plus blocking get. */
  private static <T> T runOnPool(String name, Supplier<T> task) {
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

  private static final BatonWorker BATON = new BatonWorker();

  /**
   * Zero-allocation, lock-free single-slot synchronous handoff for uncontended callers: one
   * dedicated daemon {@code DeepStackThread} rendezvous with one caller at a time through volatile
   * slots and a state word, arbitrated by {@link #busy}. The uncontended path allocates nothing (no
   * {@code FutureTask}, no queue node, no lock, no lambda capture) and round-trips on {@code
   * LockSupport} park/unpark after a brief spin.
   *
   * <p>An interrupted caller first claims cancellation, then signals the worker, and only then
   * acknowledges that signaling is complete. The worker retains the baton until both the task and
   * that acknowledgment finish. Thus a delayed cancellation interrupt cannot reach the next task.
   * Normal completion leaves cleanup to the caller; cancelled completion leaves it to the worker.
   */
  private static final class BatonWorker {
    private static final int STATE_IDLE = 0;
    private static final int STATE_SUBMITTED = 1;
    private static final int STATE_DONE = 2;
    private static final int STATE_CANCELLING = 3;
    private static final int STATE_INTERRUPTED = 4;

    /**
     * Spin iterations before parking in the kernel (~3–5 ms on modern cores): covers normal UPLC
     * script evaluations and back-to-back calls without any kernel park/unpark round-trip.
     */
    private static final int CALLER_SPIN_ITERS = 2_000_000;

    private static final int WORKER_SPIN_ITERS = 2_000_000;

    private final AtomicBoolean busy = new AtomicBoolean(false);
    private final AtomicInteger state = new AtomicInteger(STATE_IDLE);
    private volatile boolean workerParked;
    private volatile Supplier<?> taskSlot;
    private volatile Thread callerSlot;
    private volatile Object resultSlot;
    private volatile Throwable errorSlot;
    private final Thread workerThread;

    BatonWorker() {
      workerThread = new DeepStackThread(this::loop, "bean-uplc-deep-stack-baton");
      workerThread.start();
    }

    /** Execute {@code task} on the baton worker; the caller must hold {@link #busy}. */
    <T> T execute(String name, Supplier<T> task) {
      taskSlot = task;
      callerSlot = Thread.currentThread();
      state.set(STATE_SUBMITTED);
      if (workerParked) {
        LockSupport.unpark(workerThread);
      }
      boolean wasInterrupted = false;
      for (int i = 0; i < CALLER_SPIN_ITERS && state.get() == STATE_SUBMITTED; i++) {
        if ((i & 0x3FF) == 0 && Thread.currentThread().isInterrupted()) {
          break;
        }
        Thread.onSpinWait();
      }
      if (state.get() == STATE_SUBMITTED) {
        while (state.get() == STATE_SUBMITTED) {
          if (Thread.interrupted()) {
            if (state.compareAndSet(STATE_SUBMITTED, STATE_CANCELLING)) {
              // Keep busy held until this interrupt has been delivered. The worker may have
              // already finished the task, but cannot admit another caller before acknowledgment.
              workerThread.interrupt();
              state.set(STATE_INTERRUPTED);
              LockSupport.unpark(workerThread);
              Thread.currentThread().interrupt();
              throw new IllegalStateException(name + " interrupted", new InterruptedException());
            }
            wasInterrupted = true;
            break;
          }
          LockSupport.park(this);
        }
      }
      // State is DONE here: the worker published the outcome and waits on this cleanup.
      Object res = resultSlot;
      Throwable err = errorSlot;
      resultSlot = null;
      errorSlot = null;
      state.set(STATE_IDLE);
      busy.set(false);
      if (wasInterrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(name + " interrupted", new InterruptedException());
      }
      if (err instanceof RuntimeException re) {
        throw re;
      }
      if (err instanceof Error e) {
        throw e;
      }
      if (err != null) {
        throw new IllegalStateException(err);
      }
      @SuppressWarnings("unchecked")
      T out = (T) res;
      return out;
    }

    private boolean submittedOrAbandoned() {
      int s = state.get();
      return s == STATE_SUBMITTED || s == STATE_CANCELLING || s == STATE_INTERRUPTED;
    }

    /** The caller must finish signaling before this generation can release the baton. */
    private void awaitCancellationSignal() {
      while (state.get() == STATE_CANCELLING) {
        Thread.interrupted();
        LockSupport.park(this);
      }
    }

    private void loop() {
      for (; ; ) {
        for (int i = 0; i < WORKER_SPIN_ITERS && !submittedOrAbandoned(); i++) {
          Thread.onSpinWait();
        }
        if (!submittedOrAbandoned()) {
          workerParked = true;
          try {
            while (!submittedOrAbandoned()) {
              // Cancellation can leave the worker interrupted after a task returns; clear the
              // flag before parking so an idle worker does not spin hot.
              Thread.interrupted();
              LockSupport.park(this);
            }
          } finally {
            workerParked = false;
          }
        }
        if (state.get() != STATE_SUBMITTED) {
          awaitCancellationSignal();
          // The caller bailed before this worker picked the task up: nobody awaits the outcome
          // and nothing is running, so drop the task and release the baton (ZD26). Without this
          // the worker waits for SUBMITTED forever and busy is never released.
          Thread.interrupted();
          taskSlot = null;
          callerSlot = null;
          state.set(STATE_IDLE);
          busy.set(false);
          continue;
        }
        // Drain any flag a raced caller-interrupt left behind so it cannot leak into user code.
        Thread.interrupted();
        Supplier<?> fn = taskSlot;
        taskSlot = null;
        Object res = null;
        Throwable err = null;
        try {
          res = fn.get();
        } catch (Throwable t) {
          err = t;
        }
        resultSlot = res;
        errorSlot = err;
        Thread caller = callerSlot;
        callerSlot = null;
        boolean completed = state.compareAndSet(STATE_SUBMITTED, STATE_DONE);
        LockSupport.unpark(caller);
        if (!completed) {
          awaitCancellationSignal();
          // The caller bailed out via STATE_INTERRUPTED: drop the outcome and release the baton
          // here, so busy is never released while the task is still running.
          resultSlot = null;
          errorSlot = null;
          state.set(STATE_IDLE);
          busy.set(false);
        }
      }
    }
  }
}
