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
package com.zw3rk.bean.index.cnt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * {@link Cip26MetadataCache}: bounded LRU eviction, per-entry TTL, and negative caching, all driven
 * by an injected clock so nothing is wall-clock dependent (synthetic ground truth, no sleeps).
 */
final class Cip26MetadataCacheTest {

  private static OffChainTokenMetadata meta(String ticker) {
    return new OffChainTokenMetadata(null, ticker, null, null, null, null);
  }

  @Test
  void cachesAndReturnsAPositiveEntry() {
    long[] now = {0};
    Cip26MetadataCache cache = new Cip26MetadataCache(10, Duration.ofNanos(100), () -> now[0]);
    cache.put("aa", Optional.of(meta("BEAN")));

    Optional<Optional<OffChainTokenMetadata>> hit = cache.get("aa");
    assertTrue(hit.isPresent(), "fresh cache hit");
    assertEquals("BEAN", hit.get().orElseThrow().ticker());
  }

  @Test
  void distinguishesNegativeCacheFromMiss() {
    long[] now = {0};
    Cip26MetadataCache cache = new Cip26MetadataCache(10, Duration.ofNanos(100), () -> now[0]);
    cache.put("aa", Optional.empty()); // negatively cached: the registry has no entry

    Optional<Optional<OffChainTokenMetadata>> neg = cache.get("aa");
    assertTrue(neg.isPresent(), "a negative cache hit is still a hit (outer present)");
    assertTrue(neg.get().isEmpty(), "the cached value is absent (inner empty)");

    assertTrue(cache.get("bb").isEmpty(), "an uncached subject is a miss (outer empty)");
  }

  @Test
  void expiresAfterTtl() {
    long[] now = {0};
    Cip26MetadataCache cache = new Cip26MetadataCache(10, Duration.ofNanos(100), () -> now[0]);
    cache.put("aa", Optional.of(meta("BEAN")));

    now[0] = 99;
    assertTrue(cache.get("aa").isPresent(), "still fresh just before the TTL");
    now[0] = 100;
    assertTrue(cache.get("aa").isEmpty(), "expired exactly at the TTL boundary → miss");
    assertEquals(0, cache.size(), "the expired entry is evicted on access");
  }

  @Test
  void evictsLeastRecentlyUsedWhenBounded() {
    long[] now = {0};
    Cip26MetadataCache cache = new Cip26MetadataCache(2, Duration.ofNanos(1_000_000), () -> now[0]);
    cache.put("a", Optional.of(meta("A")));
    cache.put("b", Optional.of(meta("B")));
    // Touch "a" so "b" becomes the least-recently-used, then insert "c" → "b" evicts.
    assertTrue(cache.get("a").isPresent());
    cache.put("c", Optional.of(meta("C")));

    assertEquals(2, cache.size(), "bounded to maxEntries");
    assertTrue(cache.get("a").isPresent(), "recently-used survives");
    assertTrue(cache.get("c").isPresent(), "newest survives");
    assertFalse(cache.get("b").isPresent(), "least-recently-used evicted");
  }

  @Test
  void cachedSubjectsReflectsContents() {
    long[] now = {0};
    Cip26MetadataCache cache = new Cip26MetadataCache(10, Duration.ofNanos(1_000), () -> now[0]);
    cache.put("aa", Optional.of(meta("A")));
    cache.put("bb", Optional.empty());
    assertTrue(cache.cachedSubjects().containsAll(java.util.List.of("aa", "bb")));
  }
}
