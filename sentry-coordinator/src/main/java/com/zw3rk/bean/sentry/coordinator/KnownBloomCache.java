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
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Holds the current per-network {@link BloomFilter}, rebuilt from the {@link BodyStore}'s keys (the
 * §1 pre-filter). {@link #rebuild} bumps the generation so sentries can tell a fresher bloom from
 * their {@code have}. Thread-safe: the bloom map is immutable and swapped atomically.
 */
public final class KnownBloomCache {

  private final BodyStore store;
  private final int m;
  private final int k;
  private final AtomicLong generation = new AtomicLong();
  private volatile Map<String, BloomFilter> blooms = Map.of();

  public KnownBloomCache(BodyStore store, int m, int k) {
    this.store = store;
    this.m = m;
    this.k = k;
  }

  /** Walk the store and rebuild every network's bloom (called on a timer). */
  public void rebuild() {
    long gen = generation.incrementAndGet();
    Map<String, BloomFilter.Builder> builders = new HashMap<>();
    try (Stream<String> keys = store.keys()) {
      keys.forEach(
          key -> {
            String[] parts = key.split("/"); // raw / <network> / <kind> / <idhex>
            if (parts.length != 4) {
              return;
            }
            builders
                .computeIfAbsent(parts[1], n -> BloomFilter.builder(m, k, gen))
                .add(HexFormat.of().parseHex(parts[3]));
          });
    }
    Map<String, BloomFilter> built = new HashMap<>();
    builders.forEach((network, b) -> built.put(network, b.build()));
    this.blooms = built;
  }

  /** The current bloom for {@code network}, if any has been built. */
  public Optional<BloomFilter> get(String network) {
    return Optional.ofNullable(blooms.get(network));
  }
}
