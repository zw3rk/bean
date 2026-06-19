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
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/**
 * The shared, bounded set of candidate sentry-peers discovered via the network — seeded from config
 * and grown by PeerSharing (design §6.1, §6.2). Acts as a {@link PeerSink}: followers offer
 * discovered addresses; the agent's governor {@link #claim}s the next never-tried candidate to open
 * a new capture connection. Each address is handed out for connection at most once (dedup across the
 * pool's lifetime), and the candidate backlog is capped so a hostile peer cannot grow it without
 * bound. Thread-safe.
 */
public final class PeerPool implements PeerSink {

  private final int maxCandidates;
  private final Deque<PeerAddress> queue = new ArrayDeque<>(); // FIFO of untried candidates
  private final Set<PeerAddress> known = new HashSet<>(); // every address ever added (dedup)

  public PeerPool(int maxCandidates) {
    this.maxCandidates = maxCandidates;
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
    known.add(p);
    queue.add(p);
  }
}
