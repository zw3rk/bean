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
package com.zw3rk.bean.network.mux;

import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The priority-aware egress gate that serializes bearer writes across the mux's mini-protocol
 * threads, giving consensus-critical ({@link EgressPriority#HIGH}) writers strict preference over
 * best-effort ({@link EgressPriority#LOW}) ones. It replaces the plain {@code synchronized}
 * egress-lock monitor, which granted the bearer in whatever arbitrary order the JVM chose — letting
 * a TxSubmission2 flood monopolize the shared bearer and starve a follow's BlockFetch/ChainSync
 * (the observed tip-freeze).
 *
 * <h2>Contract</h2>
 *
 * A writer wraps each SDU frame write in {@link #begin(EgressPriority)} … {@link #end()}, keeping
 * each SDU atomic while allowing {@code HIGH} SDUs to interleave between {@code LOW} SDU frames.
 * Exactly one writer holds the bearer at a time (the pre-existing serialization invariant — SDUs
 * from different messages never interleave on the wire), and when the bearer frees up the
 * <em>next</em> holder is chosen by class:
 *
 * <ul>
 *   <li>a waiting HIGH writer is admitted before any waiting LOW writer;
 *   <li>a LOW writer waits while the bearer is busy <b>or</b> any HIGH writer is waiting — so a
 *       steady arrival of HIGH messages keeps jumping ahead of the LOW backlog. HIGH egress latency
 *       is therefore bounded by at most one in-flight message's write time, independent of how many
 *       LOW messages are queued (the anti-starvation property).
 * </ul>
 *
 * <p><b>Scope of the change (deliberately conservative — this is consensus-critical transport).</b>
 * Priority is applied at message-acquisition granularity for a <em>HIGH</em> writer: an
 * already-in-flight HIGH message runs to completion before the next holder is chosen, so its SDUs
 * stay contiguous and nothing about the wire format, framing, or interleaving changes for it — only
 * the order in which two <em>waiting</em> writers are admitted. This fully addresses the originally
 * reported failure (a high <em>volume</em> of small TxSubmission2 messages: each is a separate
 * {@code begin}/{@code end}, so a ready HIGH writer is admitted between any two of them).
 *
 * <p><b>Track A.2 closed the oversized-single-LOW-message residual</b>
 * (lode/research/performance/follow-stall-under-diffusion-load.md §5): a <em>LOW</em> writer
 * ({@code Mux#writeChunksYielding}) re-acquires this gate for every SDU chunk of its message
 * instead of holding it for the whole thing, so a HIGH writer that becomes ready mid-message is
 * admitted after at most one chunk's write — not the whole oversized message's. This is spec-legal
 * on the mux wire (each SDU is self-tagged with protocol id + direction; a receiver's per-channel
 * buffer only needs its OWN SDUs in order, which yielding preserves) and does not change SDU
 * framing, only which writer's SDU is chosen next between chunks.
 *
 * <p>Not reentrant: a writer must not {@code begin} twice without an intervening {@code end}. The
 * mux's {@code writeSdu} honours this (one begin/end per HIGH message, or per LOW chunk).
 */
final class EgressScheduler {

  /**
   * HC59: {@link EgressScheduling#PRIORITY} is the high/low gate this class documents; {@link
   * EgressScheduling#ROUND_ROBIN} ignores the class and admits writers strictly in arrival order
   * (one FIFO), the upstream muxer. Set before the mux carries traffic.
   */
  private volatile EgressScheduling mode = EgressScheduling.PRIORITY;

  // ROUND_ROBIN: a ticket per begin(); the bearer goes to the oldest ticket (FIFO). A writer that
  // re-enters begin() for its next SDU draws a new ticket, i.e. goes to the back of the queue.
  private long nextTicket;
  private long servingTicket;
  private final java.util.concurrent.locks.Condition fifoTurn;

  EgressScheduler() {
    this(EgressScheduling.PRIORITY);
  }

  EgressScheduler(EgressScheduling mode) {
    this.mode = mode;
    this.fifoTurn = lock.newCondition();
    for (int i = 0; i < tierConditions.length; i++) {
      tierConditions[i] = lock.newCondition();
    }
  }

  /** The admission policy in force. */
  EgressScheduling mode() {
    return mode;
  }

  /** Select the admission policy; only before the bearer carries traffic. */
  void mode(EgressScheduling mode) {
    this.mode = java.util.Objects.requireNonNull(mode, "mode");
  }

  private final ReentrantLock lock = new ReentrantLock();
  // Signalled when the bearer frees up (end / shutdown); every waiter re-checks its own class
  // gate, so a HIGH arrival still jumps the whole lower-priority backlog.
  // Per-tier conditions (MEDIUM-4): each tier waits on its own Condition, so end() signals
  // only the highest non-empty tier instead of waking every parked writer per SDU.
  private final Condition[] tierConditions = new Condition[EgressPriority.values().length];

  // True while a writer holds the bearer. The core mutual-exclusion flag.
  private boolean busy;
  // HIGH writers currently blocked in begin(). A non-zero count holds every LOW writer back, which
  // is what gives HIGH strict preference (and, under sustained HIGH arrivals, the accepted LOW
  // starvation). Incremented before the wait, decremented once the writer is admitted.
  private int waitingHigh;
  // LOW writers currently blocked in begin(). Not needed for the algorithm — purely a test seam so
  // a
  // deterministic test can spin until a known number of LOW writers are parked before releasing the
  // bearer, then assert the admission order.
  private int waitingLow;
  // Writers currently blocked in begin(), by EgressPriority ordinal (HIGH=0, PERAS_CERT=1,
  // ELEVATED=2, NORMAL=3, LOW=4): a writer yields to any waiter of a strictly higher class
  // (lower ordinal).
  private final int[] waitingByOrdinal = new int[EgressPriority.values().length];
  // Set once the owning mux tears down. Parked writers are woken and fail fast (the bearer is dead)
  // rather than blocking forever — a HIGH flood could otherwise pin a LOW writer's virtual thread
  // past connection close.
  private boolean closed;

  /**
   * Acquire the bearer to write one whole message of the given priority, blocking until it is this
   * writer's turn. HIGH is admitted ahead of any waiting LOW. Must be paired with {@link #end()} in
   * a {@code try/finally}.
   *
   * @throws MuxException if the scheduler has been {@link #shutdown()} (the bearer is gone)
   */
  void begin(EgressPriority priority) {
    if (mode == EgressScheduling.ROUND_ROBIN) {
      beginFifo();
      return;
    }
    lock.lock();
    try {
      int ordinal = priority.ordinal();
      waitingByOrdinal[ordinal]++;
      if (priority == EgressPriority.HIGH) {
        waitingHigh++;
      } else if (priority == EgressPriority.LOW) {
        waitingLow++;
      }
      try {
        // A writer waits only for the bearer to free up and no strictly-higher-class writer
        // waiting, so a writer never queues behind a lower tier (HIGH > ELEVATED > NORMAL > LOW). The
        // while-loop re-checks after every wakeup, so a wakeup race can never let a lower-class
        // writer slip past a still-waiting higher-class one.
        while ((busy || hasHigherWaiting(ordinal)) && !closed) {
          tierConditions[ordinal].awaitUninterruptibly();
        }
        if (closed) {
          // Never grant a slot on a torn-down bearer: fail fast without marking busy, so we
          // cannot start two concurrent writes into a half-closed bearer at teardown. Wake the
          // waiters so a thread parked after shutdown's broadcast still fails fast instead of
          // hanging on a bearer that will never free up.
          signalAllTiers();
          throw new MuxException("mux egress scheduler closed");
        }
        busy = true;
      } finally {
        waitingByOrdinal[ordinal]--;
        if (priority == EgressPriority.HIGH) {
          waitingHigh--;
        } else if (priority == EgressPriority.LOW) {
          waitingLow--;
        }
      }
    } finally {
      lock.unlock();
    }
  }

  /** Whether any writer of a strictly higher class (lower ordinal) is currently waiting. */
  private boolean hasHigherWaiting(int ordinal) {
    for (int i = 0; i < ordinal; i++) {
      if (waitingByOrdinal[i] > 0) {
        return true;
      }
    }
    return false;
  }

  /**
   * Release the bearer after a message and wake the waiters so the next holder — a HIGH writer if
   * any is waiting — is admitted. Safe to call after {@link #shutdown()}.
   */
  /** HC59 round-robin admission: wait for this writer's ticket, then take the bearer. */
  private void beginFifo() {
    lock.lock();
    try {
      long ticket = nextTicket++;
      waitingLow++; // the test seam counts every parked writer as one class in this mode
      try {
        while ((busy || ticket != servingTicket) && !closed) {
          fifoTurn.awaitUninterruptibly();
        }
        if (closed) {
          fifoTurn.signalAll();
          throw new MuxException("mux egress scheduler closed");
        }
        busy = true;
        servingTicket++;
      } finally {
        waitingLow--;
      }
    } finally {
      lock.unlock();
    }
  }

  /** Signal every tier condition (shutdown / closed-writer broadcast only; never per-SDU). */
  private void signalAllTiers() {
    for (Condition tier : tierConditions) {
      tier.signalAll();
    }
  }

  void end() {
    lock.lock();
    try {
      busy = false;
      if (mode == EgressScheduling.ROUND_ROBIN) {
        fifoTurn.signalAll(); // the next ticket's holder proceeds; the others re-wait
        return;
      }
      // MEDIUM-4: signal only the highest non-empty tier — the sole writer class that can
      // proceed now — instead of signalAll() waking every parked writer on every SDU.
      for (int ordinal = 0; ordinal < waitingByOrdinal.length; ordinal++) {
        if (waitingByOrdinal[ordinal] > 0) {
          tierConditions[ordinal].signal();
          break;
        }
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * Mark the scheduler closed and wake every parked writer so it fails fast instead of waiting for
   * a bearer that will never free up (or, for a LOW writer, a HIGH backlog that will never drain).
   * Idempotent.
   */
  void shutdown() {
    lock.lock();
    try {
      closed = true;
      signalAllTiers();
      fifoTurn.signalAll();
    } finally {
      lock.unlock();
    }
  }

  // --- Test seams (package-private): observe the internal wait state so a deterministic test can
  // arrange a known backlog before asserting admission order, without reflection or sleeps.

  /** Whether a writer currently holds the bearer. */
  boolean busyForTest() {
    lock.lock();
    try {
      return busy;
    } finally {
      lock.unlock();
    }
  }

  /** Number of HIGH writers currently blocked in {@link #begin}. */
  int waitingHighForTest() {
    lock.lock();
    try {
      return waitingHigh;
    } finally {
      lock.unlock();
    }
  }

  /** Number of LOW writers currently blocked in {@link #begin}. */
  int waitingLowForTest() {
    lock.lock();
    try {
      return waitingLow;
    } finally {
      lock.unlock();
    }
  }

  /** Number of PERAS_CERT writers currently blocked in {@link #begin} (Wave P4 test seam). */
  int waitingPerasCertForTest() {
    lock.lock();
    try {
      return waitingByOrdinal[EgressPriority.PERAS_CERT.ordinal()];
    } finally {
      lock.unlock();
    }
  }

  /** Number of ELEVATED (Peras) writers currently blocked in {@link #begin}. */
  int waitingElevatedForTest() {
    lock.lock();
    try {
      return waitingByOrdinal[EgressPriority.ELEVATED.ordinal()];
    } finally {
      lock.unlock();
    }
  }

  /** Number of NORMAL (BlockFetch) writers currently blocked in {@link #begin}. */
  int waitingNormalForTest() {
    lock.lock();
    try {
      return waitingByOrdinal[EgressPriority.NORMAL.ordinal()];
    } finally {
      lock.unlock();
    }
  }
}
