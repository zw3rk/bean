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
package com.zw3rk.bean.ledger.conway;

/**
 * GOD-2 extraction of {@link Mempool}'s accept-path change signal: a monotone version bumped on
 * every accepted transaction plus the event-driven wait that replaces a mempool poll. It
 * deliberately never touches the Mempool monitor (#197 — own ReentrantLock/Condition; see the
 * field comment). {@link Mempool#changeVersion()} and {@link Mempool#awaitChange} delegate here,
 * so every call site is unchanged.
 */
final class MempoolChangeSignal {

  // Monotone version bumped (via bump(), from inside the synchronized Mempool monitor)
  // whenever a tx is accepted; lets awaitChange() wake TxSubmission2 / N2C waiters the instant the
  // mempool grows, with no poll latency (mirrors storage ChainDb.tipVersion/awaitTipChange for
  // chain growth). Volatile so version() is a lock-free capture read.
  //
  // #197 (wedge-birth RCA): the change signal deliberately does NOT use the Mempool monitor's
  // Object.wait/notifyAll. Every peer's tx-diffuse virtual thread blocks here in a 200 ms
  // re-check loop while holding a blocking RequestTxIds reply open (the steady state on a quiet
  // network), and a virtual thread's Object.wait unmounts only if the JEP 491 preempt-freeze
  // succeeds — when it fails, the fallback parks the CARRIER inside the VM with no ForkJoinPool
  // compensation. On the preprod producer (~21 waiters vs 8 carriers) that captured ALL carriers:
  // thread dumps show 8 workers "Carrying virtual thread" pinned in Mempool.awaitChange while 30
  // mux-ingress readers sat ready-but-unmounted, freezing every peer's ChainSync at once. A
  // ReentrantLock Condition parks via LockSupport — the designed virtual-thread yield point,
  // proven non-pinning at scale in the same dumps. Lock order: Mempool monitor -> changeLock
  // (bump()); awaitChange takes changeLock ONLY, so there is no inversion.
  // RCA: lode/reports/2026-07-18-197-wedge-birth-rca.md
  private volatile long changeVersion;

  private final java.util.concurrent.locks.ReentrantLock changeLock =
      new java.util.concurrent.locks.ReentrantLock();
  private final java.util.concurrent.locks.Condition changed = changeLock.newCondition();

  /**
   * A monotone version bumped each time a transaction is accepted. Capture it <em>before</em> a
   * {@link Mempool#snapshot}/{@link Mempool#txIds} read, then pass it to {@link #awaitChange} so a
   * tx accepted in the meantime wakes the waiter immediately rather than being missed. A lock-free
   * volatile read: a bump between this capture and the subsequent state read makes {@link
   * #awaitChange} return at once, which is exactly the no-missed-wakeup contract.
   */
  long version() {
    return changeVersion;
  }

  /**
   * Bump {@link #changeVersion} and release every {@link #awaitChange} waiter. Called from the
   * accept paths while the caller holds the Mempool monitor (lock order: monitor → {@code
   * changeLock}, never reversed — {@link #awaitChange} takes {@code changeLock} only).
   */
  void bump() {
    changeLock.lock();
    try {
      changeVersion++; // volatile write under changeLock: waiters re-check under the same lock
      changed.signalAll();
    } finally {
      changeLock.unlock();
    }
  }

  /**
   * Block until {@link #version()} differs from {@code lastSeenVersion} (a transaction was
   * accepted) or {@code timeout} elapses — the event-driven replacement for a mempool poll. The
   * {@link #bump} in the accept paths releases waiters the instant the mempool grows, so a
   * locally-submitted tx is announced for N2N diffusion with no poll latency. On interrupt the
   * flag is restored and the method returns (the caller's teardown path observes it).
   *
   * <p>#197: this wait runs on every peer's tx-diffuse <em>virtual</em> thread, essentially
   * permanently (TxSubmission2Client.announce holds a blocking RequestTxIds reply open, re-checking
   * every 200 ms). It must therefore park via {@code Condition.awaitNanos} (LockSupport — the
   * designed virtual-thread yield point) and must never wait on a monitor: a virtual thread's
   * {@code Object.wait} pins its carrier whenever the JEP 491 preempt-freeze fails, without
   * ForkJoinPool compensation, and ~21 such waiters captured all 8 carriers on the preprod
   * producer, freezing ChainSync on all 20 peers at once. Deliberately NOT {@code synchronized} —
   * it must not touch the Mempool monitor at all.
   */
  void awaitChange(long lastSeenVersion, java.time.Duration timeout) {
    long deadlineNanos = System.nanoTime() + timeout.toNanos();
    changeLock.lock();
    try {
      while (changeVersion == lastSeenVersion) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0) {
          return;
        }
        changed.awaitNanos(remainingNanos); // spurious wakeups re-checked by the loop
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      changeLock.unlock();
    }
  }
}
