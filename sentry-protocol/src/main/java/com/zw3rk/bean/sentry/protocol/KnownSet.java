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

import com.zw3rk.bean.sentry.event.BloomFilter;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The sentry's local view of "bodies the fleet already has" — one {@link BloomFilter} per network,
 * refreshed periodically from the coordinator (lode/plan/bean-sentry-coordinator.md §1/§2). A
 * <b>pre-filter</b>: a hit lets the sentry skip fetching the body; the claim RPC stays
 * authoritative.
 *
 * <p>Thread-safe by immutability — blooms are immutable and published through a concurrent map, so
 * protocol threads read while a refresher swaps a fresher generation in. A network with no bloom
 * yet answers "not known" (so the sentry claims it; nothing is lost).
 */
public final class KnownSet {

  private final ConcurrentHashMap<String, BloomFilter> blooms = new ConcurrentHashMap<>();

  /**
   * Whether {@code id} may already be in R2 for {@code network} (false = definitely not / unknown).
   */
  public boolean mightContain(String network, byte[] id) {
    BloomFilter bloom = blooms.get(network);
    return bloom != null && bloom.mightContain(id);
  }

  /** Swap in a fresher bloom for {@code network} (called by the refresh loop). */
  public void update(String network, BloomFilter bloom) {
    blooms.put(network, bloom);
  }

  /** The generation currently held for {@code network}, if any (for refresh/ETag logic). */
  public Optional<Long> generation(String network) {
    BloomFilter bloom = blooms.get(network);
    return bloom == null ? Optional.empty() : Optional.of(bloom.generation());
  }
}
