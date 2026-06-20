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
package com.zw3rk.bean.sentry.coordinator;

import com.zw3rk.bean.sentry.event.BloomFilter;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Holds a live per-network {@link BloomFilter} accumulator (the §1 pre-filter). Bodies are folded
 * in <b>incrementally</b> on each PUT ({@link #add}) — mirroring the Cloudflare {@code BloomDO}, so
 * the coordinator no longer depends on an {@code O(N)} full-store walk for freshness (review C2).
 * {@link #rebuild} remains for cold start and periodic reconciliation. Every update bumps the
 * generation so a sentry can tell a fresher bloom from its {@code have}. Thread-safe (all access is
 * synchronized; {@link #get} clones a snapshot under the lock).
 *
 * <p>The fixed bit-count {@code m} still saturates over an unbounded id set — a shared limitation
 * with the {@code BloomDO}; a rolling/generational window is the eventual fix for both backends.
 */
public final class KnownBloomCache {

  private final BodyStore store;
  private final int m;
  private final int k;
  private long generation = 0;
  private final Map<String, BloomFilter.Builder> builders = new HashMap<>();

  public KnownBloomCache(BodyStore store, int m, int k) {
    this.store = store;
    this.m = m;
    this.k = k;
  }

  /** Fold one stored body's id into the live bloom — called from the PUT path (incremental, C2). */
  public synchronized void add(String network, byte[] id) {
    builders.computeIfAbsent(network, n -> BloomFilter.builder(m, k, 0)).add(id);
    generation++;
  }

  /** Walk the store and rebuild every network's accumulator (cold start / reconciliation). */
  public synchronized void rebuild() {
    Map<String, BloomFilter.Builder> rebuilt = new HashMap<>();
    try (Stream<String> keys = store.keys()) {
      keys.forEach(
          key -> {
            String[] parts = key.split("/"); // raw / <network> / <kind> / <idhex>
            if (parts.length != 4) {
              return;
            }
            rebuilt
                .computeIfAbsent(parts[1], n -> BloomFilter.builder(m, k, 0))
                .add(HexFormat.of().parseHex(parts[3]));
          });
    }
    builders.clear();
    builders.putAll(rebuilt);
    generation++;
  }

  /** A current snapshot of {@code network}'s bloom, if any ids have been recorded. */
  public synchronized Optional<BloomFilter> get(String network) {
    BloomFilter.Builder b = builders.get(network);
    return b == null ? Optional.empty() : Optional.of(b.build(generation));
  }
}
