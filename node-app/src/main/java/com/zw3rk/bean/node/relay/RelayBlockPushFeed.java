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

import com.zw3rk.bean.consensus.ForgeLoop;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The producer-side bridge from the forge to the block-push initiators (SW-2 / #172): a
 * single-slot, latest-wins, event-driven feed that {@link ForgeLoop} publishes each freshly-forged
 * block into (via {@link ForgeLoop.BlockPushSink}, at the same #169 site the {@code
 * PendingHeaderBuffer} is published) and that every relay's {@link RelayBlockPushClient} drains.
 *
 * <p><b>Latest-wins, single slot.</b> Only the most recent forge is held; if forges outpace a push
 * (they never do on a real chain — forges are seconds/minutes apart, a push is milliseconds), an
 * older entry is superseded and that block reaches the relay via its normal pull follow instead
 * (push is best-effort-fast, pull is the correctness backstop). The monotone {@code version} lets a
 * client push each forge exactly once and skip a backlog on (re)connect.
 *
 * <p><b>Fan-out to N relays.</b> One feed backs every relay client (each network's producer dials a
 * handful of relays); each client keeps its own version cursor, so they push independently off the
 * one shared latest forge. The publish is off the forge critical path — {@code offer} takes the
 * monitor only to swap the slot + {@code notifyAll}, never blocking the block-producer thread.
 *
 * <p><b>Thread-safety:</b> a small mutable slot guarded by {@code this}; the block-producer thread
 * {@code offer}s, many relay-client virtual threads {@code awaitNext}. Confined here, documented
 * per CLAUDE.md (mutable state kept minimal behind a clear synchronization contract). #197
 * (wedge-birth RCA, lode/reports/2026-07-18-197-wedge-birth-rca.md): those relay-client waiters
 * are <em>virtual</em> threads, and a virtual thread's {@code Object.wait} pins its carrier
 * whenever the JEP 491 preempt-freeze fails (no ForkJoinPool compensation) — so the wait parks on
 * a dedicated {@code ReentrantLock} {@link Condition} (LockSupport, the designed virtual-thread
 * yield point), never on the instance monitor; mirrors {@code Mempool.awaitChange} ({@code
 * 6ca149ab4}). Lock order: instance monitor → {@code changeLock} ({@link #offer}); {@link
 * #awaitNext}'s wait takes {@code changeLock} only, and its final slot read takes the monitor
 * <em>after</em> releasing {@code changeLock} — no inversion.
 */
public final class RelayBlockPushFeed
    implements ForgeLoop.BlockPushSink, RelayBlockPushClient.BlockSource {

  // Volatile so the awaitNext wait loop re-checks them off the instance monitor (#197); written
  // only under changeLock (version via offer's bump, closed via close).
  private volatile long version;
  private volatile boolean closed;

  // The single latest-wins slot; guarded by `this`.
  private byte[] header;
  private byte[] block;

  private final ReentrantLock changeLock = new ReentrantLock();
  private final Condition changed = changeLock.newCondition();

  // ---- ForgeLoop.BlockPushSink (the block-producer thread publishes) ----------------------------

  /**
   * Publish a freshly forged block (the exact ns8Header + cardanoBlock bytes the ChainDB stored),
   * called from {@link ForgeLoop} right after the block is confirmed on-chain. Supersedes any
   * un-pushed earlier forge (single slot) and wakes every parked {@link #awaitNext}.
   */
  @Override
  public synchronized void offer(byte[] ns8Header, byte[] cardanoBlock) {
    this.header = ns8Header.clone();
    this.block = cardanoBlock.clone();
    changeLock.lock();
    try {
      version++; // volatile write under changeLock: waiters re-check under the same lock
      changed.signalAll();
    } finally {
      changeLock.unlock();
    }
  }

  // ---- RelayBlockPushClient.BlockSource (relay-client threads drain) ----------------------------

  @Override
  public long currentVersion() {
    return version; // lock-free volatile capture read (#197)
  }

  @Override
  public Optional<Next> awaitNext(long lastVersion, Duration timeout) {
    long deadline = System.nanoTime() + timeout.toNanos();
    // #197: park on the dedicated condition, never the instance monitor — the caller is a relay
    // push-client virtual thread. Timeout/interrupt semantics unchanged (empty on both).
    changeLock.lock();
    try {
      while (version <= lastVersion && !closed) {
        long left = deadline - System.nanoTime();
        if (left <= 0) {
          return Optional.empty();
        }
        changed.awaitNanos(left); // spurious wakeups re-checked by the loop
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return Optional.empty();
    } finally {
      changeLock.unlock();
    }
    // Read the latest-wins slot under the monitor (a concurrent offer can only make it newer —
    // exactly the latest-wins contract). Both reads are of the SAME offer because offer() swaps
    // header+block and bumps version while holding the monitor.
    synchronized (this) {
      if (version <= lastVersion || header == null) {
        return Optional.empty(); // closed with nothing newer
      }
      return Optional.of(new Next(version, header, block));
    }
  }

  /**
   * Wake any client parked in {@link #awaitNext} so it does not sleep out its timeout on shutdown.
   */
  public void close() {
    changeLock.lock();
    try {
      closed = true; // volatile write under changeLock: waiters re-check under the same lock
      changed.signalAll();
    } finally {
      changeLock.unlock();
    }
  }
}
