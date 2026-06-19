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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

final class CapturePolicyTest {

  private static byte[] id(int v) {
    byte[] out = new byte[32];
    Arrays.fill(out, (byte) v);
    return out;
  }

  @Test
  void idsOnlyNeverFetches() {
    SeenCache seen = new SeenCache(100);
    assertFalse(CapturePolicy.idsOnly().fetchBody(id(1), seen));
  }

  @Test
  void newLocalFetchesEachTxidOnce() {
    SeenCache seen = new SeenCache(100);
    CapturePolicy p = CapturePolicy.bodiesNewLocal();
    assertTrue(p.fetchBody(id(1), seen), "first sighting fetches the body");
    assertFalse(p.fetchBody(id(1), seen), "second sighting does not refetch");
    assertTrue(p.fetchBody(id(2), seen), "a different txid fetches");
  }

  @Test
  void aggressiveAlwaysFetches() {
    SeenCache seen = new SeenCache(100);
    CapturePolicy p = CapturePolicy.bodiesAggressive();
    assertTrue(p.fetchBody(id(1), seen));
    assertTrue(p.fetchBody(id(1), seen), "aggressive refetches the same txid (timing-grade)");
  }

  @Test
  void seenCacheIsBounded() {
    SeenCache seen = new SeenCache(2);
    assertTrue(seen.markIfNew(id(1)));
    assertTrue(seen.markIfNew(id(2)));
    assertTrue(seen.markIfNew(id(3))); // evicts the eldest (id 1)
    assertTrue(seen.size() <= 2, "cache stays bounded under a flood");
    assertTrue(seen.markIfNew(id(1)), "the evicted id is treated as new again");
  }
}
