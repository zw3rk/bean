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

import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * #137: the tip-event bus — the seam that makes the producer <b>event-driven</b>. The follow {@link
 * #publish}es a {@link TipEvent} on each adoption; the producer's late-spin blocks in {@link
 * #awaitNext} and is woken the instant a fresher tip lands, instead of polling (which costs latency
 * — a later forge is a propagation handicap). See event-driven-forge-veto.md.
 *
 * <p><b>Concurrency.</b> A {@link ReentrantLock}+{@link Condition} (never pins a virtual thread, vs
 * {@code synchronized}/{@code Object.wait}). Publishers are the follow's virtual threads — they
 * only {@code signalAll}, never block; the single waiter is the forge platform thread. A monotonic
 * {@code generation} counter is the "newer" marker (<em>not</em> the slot: a reorg can adopt an
 * equal-/ lower-slot but higher-block tip and must still wake waiters). Capturing the generation
 * <em>before</em> inspecting the tip and passing it to {@link #awaitNext} closes the publish⇄await
 * race (no lost wakeup): a publish in that gap advances the generation, so the await returns at
 * once.
 */
final class TipEvents {

  /** One lock-consistent view of the generation and its corresponding latest event. */
  record Snapshot(long generation, TipEvent event) {}

  private final ReentrantLock lock = new ReentrantLock();
  private final Condition advanced = lock.newCondition();
  private volatile TipEvent latest; // nullable until the first publish
  private long generation; // guarded by lock; ++ on every publish

  /** Publish a newly-adopted tip and wake every waiter. Called by the follow on adoption. */
  void publish(TipEvent event) {
    lock.lock();
    try {
      latest = event;
      generation++;
      advanced.signalAll();
    } finally {
      lock.unlock();
    }
  }

  /** The most recently published tip, or {@code null} if none yet. */
  TipEvent latest() {
    return latest;
  }

  /** The current publish generation — capture this <em>before</em> inspecting {@link #latest}. */
  long generation() {
    lock.lock();
    try {
      return generation;
    } finally {
      lock.unlock();
    }
  }

  /** Return the current generation and latest event from one critical section. */
  Snapshot snapshot() {
    lock.lock();
    try {
      return new Snapshot(generation, latest);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Block until a tip is published <em>after</em> {@code afterGeneration}, or until {@code
   * timeoutMillis} elapses, whichever first. Returns the generation and latest event from the same
   * critical section. A timeout therefore returns the unchanged generation/event pair rather than
   * making an unchanged event look new. Interrupt is swallowed (restoring the flag) and returns the
   * current snapshot — the late-spin treats it as "no fresher tip", i.e. a timeout.
   */
  Snapshot awaitNext(long afterGeneration, long timeoutMillis) {
    lock.lock();
    try {
      long deadlineNanos = System.nanoTime() + timeoutMillis * 1_000_000L;
      while (generation <= afterGeneration) {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) {
          break; // window expired ⇒ no fresher tip arrived
        }
        try {
          advanced.awaitNanos(remaining);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          break;
        }
      }
      return new Snapshot(generation, latest);
    } finally {
      lock.unlock();
    }
  }
}
