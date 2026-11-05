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
package com.zw3rk.bean.network.protocols.leios.demo;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.function.Consumer;

/**
 * The standing link's offer handling, moved OFF its notify receive loop (pipelined LeiosNotify,
 * {@link LeiosNotifyWindow}).
 *
 * <p><b>Why.</b> {@code LeiosEbFollower.followIntoImpl} fetches an offered EB body, and on a
 * closure offer pulls the closure, inside the loop that also drains the votes; for up to {@code
 * STANDING_OFFER_PULL_BUDGET_NANOS} per fetch nothing is received. With one request outstanding the
 * producer then drops every vote of that interval; with a window it queues up to the window and
 * drops the rest. This worker runs those fetches on one thread of their own so the receive loop
 * keeps draining.
 *
 * <p><b>One thread, FIFO.</b> The connection's LeiosFetch channel is a single sequential
 * request/response channel, so the offers are handled one at a time in arrival order, exactly the
 * order the inline loop handled them. What changes is only that a vote or announcement received
 * after an offer is no longer held back until that offer's fetch ends.
 *
 * <p><b>Bounded.</b> The queue holds {@link #DEFAULT_CAPACITY} offers. An offer that finds it full
 * is not queued: it is <em>spilled</em> to {@code overflow} — the same hand-off to the closure
 * ladder the inline loop makes when a fetch does not finish inside its budget — and counted as
 * {@code offersSpilled} (back-pressure). An offer still queued when the worker stops, or submitted
 * after it stopped, is handed over the same way and counted apart, as {@code offersLeft}, so a
 * reconnect loses none of them and the back-pressure count stays a count of back-pressure.
 *
 * <p><b>Failure.</b> A task that throws a {@link RuntimeException} — a body that fails its check,
 * the fetch channel ending — is handed to {@code onFailure}, which ends the connection as the
 * inline loop's throw did, and the worker stops. An {@link Error} reaches the thread's uncaught
 * handler. The caller passes the policy the inline loop had: the standing link's work ran on the
 * node-wide {@code leios-eb-fetch} thread, so the standing worker gets {@code NodeFatal.HANDLER}.
 */
final class LeiosNotifyOfferWorker implements AutoCloseable {

  private static final System.Logger LOG = System.getLogger(LeiosNotifyOfferWorker.class.getName());

  /** Offers queued at most; about ten EBs' worth of offers at today's rate of one per 20 s. */
  static final int DEFAULT_CAPACITY = 32;

  /** Bounded so a stuck fetch can never hang a reconnect (as {@code UpstreamServe}). */
  private static final long JOIN_TIMEOUT_MILLIS = 1_000;

  /** What becomes of an offer this worker will not handle: the closure ladder takes it. */
  @FunctionalInterface
  interface Overflow {
    void spill(DemoPoint point, boolean closureOffer);
  }

  /** One offer's handling; {@code closureOffer} is a {@code BlockTxsOffer}. */
  record Task(DemoPoint point, boolean closureOffer, Runnable work) {}

  private final ArrayBlockingQueue<Task> queue;
  private final Overflow overflow;
  private final Consumer<RuntimeException> onFailure;
  private final LeiosNotifyPipelineStats.Link stats;
  private final Runnable release;
  private final Thread.UncaughtExceptionHandler uncaught;
  private final Thread thread;
  private volatile boolean closed;

  /**
   * Start the worker thread. {@code stats} may be {@code null}; {@code uncaught} is the thread's
   * handler for an {@link Error}; {@code release} ends a receive a task may be blocked in (closing
   * the connection), run by {@link #close()} before it joins.
   */
  LeiosNotifyOfferWorker(
      String name,
      int capacity,
      Overflow overflow,
      Consumer<RuntimeException> onFailure,
      LeiosNotifyPipelineStats.Link stats,
      Thread.UncaughtExceptionHandler uncaught,
      Runnable release) {
    this.queue = new ArrayBlockingQueue<>(capacity);
    this.overflow = overflow;
    this.onFailure = onFailure;
    this.stats = stats;
    this.release = release;
    this.uncaught = uncaught;
    this.thread = Thread.ofVirtual().name(name).uncaughtExceptionHandler(uncaught).start(this::run);
  }

  /** The handler an {@link Error} on the worker thread reaches (tests). */
  Thread.UncaughtExceptionHandler uncaughtHandler() {
    return uncaught;
  }

  /**
   * Queue {@code task}, or spill it when the queue is full or the worker has stopped. Returns
   * whether it was queued. Never blocks.
   */
  boolean submit(Task task) {
    if (closed) {
      spill(task, false);
      return false;
    }
    if (queue.offer(task)) {
      gauge();
      return true;
    }
    spill(task, true);
    return false;
  }

  /** Offers queued and not yet started (tests/ops). */
  int queued() {
    return queue.size();
  }

  private void run() {
    try {
      while (!closed) {
        Task task = queue.take();
        gauge();
        if (closed) {
          spill(task, false);
          break;
        }
        try {
          task.work().run();
          if (stats != null) {
            stats.offersHandled.increment();
          }
        } catch (RuntimeException failed) {
          // A failure close() caused (it released the receive) is the connection ending anyway.
          boolean ours = !closed;
          closed = true;
          if (ours) {
            onFailure.accept(failed);
          }
          break;
        }
      }
    } catch (InterruptedException stopped) {
      // close(): the queue is spilled there
    } finally {
      spillQueued();
    }
  }

  /** Hand {@code task} to the ladder; {@code full} = back-pressure, else the worker stopped. */
  private void spill(Task task, boolean full) {
    if (stats != null) {
      (full ? stats.offersSpilled : stats.offersLeft).increment();
    }
    try {
      overflow.spill(task.point(), task.closureOffer());
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 LeiosNotify: could not hand offered " + task.point() + " to the ladder: " + e);
    }
  }

  private void spillQueued() {
    List<Task> left = new ArrayList<>();
    queue.drainTo(left);
    gauge();
    for (Task task : left) {
      spill(task, false);
    }
  }

  private void gauge() {
    if (stats != null) {
      stats.offerQueue.set(queue.size());
    }
  }

  /**
   * Stop: no new task starts, {@code release} ends a fetch in progress (a timed {@code MuxChannel}
   * receive does not return on an interrupt, only on its deadline or its channel closing), the
   * thread is interrupted (to leave the queue wait) and joined with a bound, and every queued offer
   * is handed to the ladder. Never throws.
   */
  @Override
  public void close() {
    closed = true;
    try {
      release.run();
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "🌿 LeiosNotify: offer worker release failed: " + e);
    }
    thread.interrupt();
    try {
      thread.join(JOIN_TIMEOUT_MILLIS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    spillQueued();
  }
}
