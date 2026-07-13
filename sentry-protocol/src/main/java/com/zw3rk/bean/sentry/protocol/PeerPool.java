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
package com.zw3rk.bean.sentry.protocol;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

/**
 * The shared, bounded set of candidate sentry-peers discovered via the network — seeded from config
 * and grown by PeerSharing (design §6.1, §6.2). Acts as a {@link PeerSink}: followers offer
 * discovered addresses; the agent's governor {@link #claim}s the next never-tried candidate to open
 * a new capture connection. Each address is handed out for connection at most once (dedup across a
 * bounded recent window), and the candidate backlog is capped so a hostile peer cannot grow it
 * without bound. Thread-safe.
 */
public final class PeerPool implements PeerSink {

  private final int maxCandidates;
  private final int knownCap; // bound on the dedup window (SENTRY-4)
  private final Deque<PeerAddress> queue = new ArrayDeque<>(); // FIFO of untried candidates
  // Recently-seen addresses (dedup), in insertion order so the eldest can be evicted. Bounded to
  // knownCap (SENTRY-4): the old unbounded HashSet retained every distinct address ever offered, a
  // slow leak under PeerSharing churn on a long-running sentry.
  private final Set<PeerAddress> known = new LinkedHashSet<>();

  public PeerPool(int maxCandidates) {
    this.maxCandidates = maxCandidates;
    // Remember far more addresses than the untried backlog, so dedup stays effective across a long
    // run without unbounded growth; an evicted address may be re-offered + re-tried later (harmless).
    this.knownCap = Math.max(maxCandidates, 1) * 4;
  }

  /** Seed the pool with the configured bootstrap peers (tried first). */
  public synchronized void seed(Collection<PeerAddress> peers) {
    for (PeerAddress p : peers) {
      offer(p);
    }
  }

  @Override
  public synchronized void discovered(java.util.List<PeerAddress> peers) {
    for (PeerAddress p : peers) {
      offer(p);
    }
  }

  /** The next never-claimed candidate to connect to, if any remain. */
  public synchronized Optional<PeerAddress> claim() {
    return Optional.ofNullable(queue.poll());
  }

  /** How many untried candidates are queued. */
  public synchronized int pending() {
    return queue.size();
  }

  /** How many distinct addresses the pool has ever seen. */
  public synchronized int knownCount() {
    return known.size();
  }

  private void offer(PeerAddress p) {
    if (known.contains(p) || queue.size() >= maxCandidates) {
      return; // already seen, or the untried backlog is full (bound the candidate set)
    }
    if (known.size() >= knownCap) {
      evictOldestUnqueued(); // bound the dedup window (SENTRY-4)
    }
    known.add(p);
    queue.add(p);
  }

  /**
   * Forget the eldest known address that is <em>not</em> still awaiting a connection, so we never
   * drop an untried candidate from the dedup set (which would let it re-enter the queue twice). Such
   * an entry always exists: {@code knownCap > maxCandidates >= queue.size()}, so the known set has
   * more members than the queue.
   */
  private void evictOldestUnqueued() {
    for (Iterator<PeerAddress> it = known.iterator(); it.hasNext(); ) {
      PeerAddress oldest = it.next();
      if (!queue.contains(oldest)) {
        it.remove();
        return;
      }
    }
  }
}
