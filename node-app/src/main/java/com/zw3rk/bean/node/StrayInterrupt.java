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

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * What a long-running node loop does with an interrupt that arrives while the node is still
 * running.
 *
 * <p><b>Why.</b> bean never interrupts {@code chain-select}, {@code block-producer}, {@code
 * multipeer-gate-monitor} or the follow on {@code main} to stop them: the node stops through its
 * {@code running} flag (the {@code node-shutdown} hook clears it) or, for the gate monitor, through
 * {@code close()}. An interrupt that arrives while that signal still says "run" therefore did not
 * come from a shutdown. One known source: on JDK 22–25, closing a shared {@code Arena} while a
 * platform thread is inside one of its segments leaves that thread interrupted, with no {@code
 * Thread.interrupt()} call anywhere (lode/postmortem/2026-11-21-lsm-shared-arena-close-interrupts-
 * reader.md). Before this class, each of those loops ended on such an interrupt with no log line:
 * the node kept running without fork selection, without forging, or without the MONITOR gate.
 *
 * <p><b>Policy.</b> An interrupt is not a failure of the loop's work, so the loop carries on: the
 * interrupt status is cleared (left set, the thread's next interruptible channel operation would
 * throw {@code ClosedByInterruptException} and close that channel), the interrupt is counted per
 * loop, and a WARNING names the loop and the count. The line is throttled to powers of two (1, 2,
 * 4, …), as {@code MultiPeerFollower#runSelectionTick} throttles its failure line, so a source that
 * interrupts in a loop cannot flood the log while a growing count stays visible. When the stop
 * signal says "stop", the interrupt status is restored and the caller exits as before.
 *
 * <p>Process-wide counters, keyed by loop name: there is one node per JVM in production.
 */
public final class StrayInterrupt {

  private static final System.Logger LOG = System.getLogger(StrayInterrupt.class.getName());

  private static final Map<String, AtomicLong> COUNTS = new ConcurrentHashMap<>();

  private StrayInterrupt() {}

  /**
   * Decide what the calling loop does with an interrupt it has just observed (a caught {@link
   * InterruptedException}, or a set interrupt status).
   *
   * @param loop the loop's name, as it appears in thread dumps (for example {@code "chain-select"})
   * @param stillRunning the loop's own stop signal, read now: {@code true} while the node runs
   * @return {@code true}: a stray interrupt, now cleared, counted and logged; the loop carries on.
   *     {@code false}: the node is stopping; the interrupt status is set again and the loop exits.
   */
  public static boolean absorb(String loop, boolean stillRunning) {
    if (!stillRunning) {
      Thread.currentThread().interrupt();
      return false;
    }
    Thread.interrupted(); // clear it: the loop's next channel operation must not see it
    long n = COUNTS.computeIfAbsent(loop, k -> new AtomicLong()).incrementAndGet();
    if ((n & (n - 1)) == 0) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠ [stray-interrupt] %s was interrupted while the node is running (%d so far on this"
                  + " loop): nothing in bean interrupts it before a shutdown, so the interrupt is"
                  + " cleared and %s carries on (thread %s)",
              loop, n, loop, Thread.currentThread().getName()));
    }
    return true;
  }

  /**
   * {@link #absorb} for a loop that has not caught an {@link InterruptedException}: when the
   * calling thread's interrupt status is set, absorb it. Call it where the loop is about to do work
   * an interrupt status must not reach (a tick, a produce pass).
   *
   * @return {@code false} only when the status was set and the node is stopping (the status stays
   *     set); {@code true} otherwise
   */
  public static boolean absorbPending(String loop, boolean stillRunning) {
    if (!Thread.currentThread().isInterrupted()) {
      return true;
    }
    return absorb(loop, stillRunning);
  }

  /** How many stray interrupts {@code loop} has absorbed in this process. */
  public static long count(String loop) {
    AtomicLong n = COUNTS.get(loop);
    return n == null ? 0L : n.get();
  }
}
