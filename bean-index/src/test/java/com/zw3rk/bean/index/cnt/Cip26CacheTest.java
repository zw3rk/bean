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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.AssetId;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Fail-closed, non-blocking CIP-26 cache semantics (ADR-0011/0028; rules 4/8). */
final class Cip26CacheTest {

  private static final AssetId BEAN =
      new AssetId(new byte[28], "BEAN".getBytes(StandardCharsets.UTF_8));

  private static Cip26Entry entry() {
    return new Cip26Entry(
        Cip26Registry.subjectOf(BEAN), "Bean", "BEAN", 6, "https://bean", "desc", null);
  }

  @Test
  void refreshCachesAPositiveEntry() {
    Cip26Cache cache = new Cip26Cache((Cip26Cache.Source) a -> Optional.of(entry()));
    assertTrue(cache.refresh(BEAN).isPresent());
    assertTrue(cache.isCached(BEAN));
    assertEquals("BEAN", cache.lookup(BEAN).orElseThrow().ticker());
  }

  @Test
  void notFoundIsNegativelyCached() {
    int[] calls = {0};
    Cip26Cache cache =
        new Cip26Cache(
            (Cip26Cache.Source)
                a -> {
                  calls[0]++;
                  return Optional.empty();
                });
    assertTrue(cache.refresh(BEAN).isEmpty(), "404 ⇒ absent");
    assertTrue(cache.isCached(BEAN), "negatively cached so it won't re-fetch");
    assertTrue(cache.lookup(BEAN).isEmpty());
    assertEquals(1, calls[0], "one fetch, then cached");
  }

  @Test
  void failsClosedOnTransportError() {
    Cip26Cache cache =
        new Cip26Cache(
            (Cip26Cache.Source)
                a -> {
                  throw new IOException("HTTP 500");
                });
    assertDoesNotThrow(() -> cache.refresh(BEAN), "transport error must never propagate");
    assertTrue(cache.lookup(BEAN).isEmpty(), "failed fetch ⇒ absent");
    assertTrue(cache.isCached(BEAN), "negatively cached on failure");
  }

  @Test
  void putSeedsWithoutFetching() {
    Cip26Cache cache =
        new Cip26Cache(
            (Cip26Cache.Source)
                a -> {
                  throw new AssertionError("must not fetch when seeded");
                });
    cache.put(BEAN, entry());
    assertEquals("Bean", cache.lookup(BEAN).orElseThrow().name());
    assertTrue(cache.isCached(BEAN));
  }

  @Test
  void lookupNeverFetches() {
    Cip26Cache cache = new Cip26Cache((Cip26Cache.Source) a -> Optional.of(entry()));
    assertTrue(cache.lookup(BEAN).isEmpty(), "lookup is a pure cache read");
    assertFalse(cache.isCached(BEAN));
  }
}
