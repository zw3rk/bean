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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

final class PeerPoolTest {

  private static PeerAddress p(int n) {
    return new PeerAddress("10.0.0." + n, 3001);
  }

  @Test
  void claimsSeedsThenDiscoveredInOrderOnce() {
    PeerPool pool = new PeerPool(1000);
    pool.seed(List.of(p(1), p(2)));
    pool.discovered(List.of(p(3)));
    assertEquals(p(1), pool.claim().orElseThrow());
    assertEquals(p(2), pool.claim().orElseThrow());
    assertEquals(p(3), pool.claim().orElseThrow());
    assertTrue(pool.claim().isEmpty(), "every candidate is handed out at most once");
  }

  @Test
  void dedupsAddressesAcrossSeedAndDiscovery() {
    PeerPool pool = new PeerPool(1000);
    pool.seed(List.of(p(1)));
    pool.discovered(List.of(p(1), p(1), p(2))); // duplicates of p(1) ignored
    assertEquals(p(1), pool.claim().orElseThrow());
    assertEquals(p(2), pool.claim().orElseThrow());
    assertTrue(pool.claim().isEmpty());
    assertEquals(2, pool.knownCount());
  }

  @Test
  void boundsTheCandidateBacklog() {
    PeerPool pool = new PeerPool(2);
    pool.discovered(List.of(p(1), p(2), p(3), p(4))); // a hostile peer cannot grow it without bound
    assertEquals(2, pool.pending());
    pool.claim();
    pool.claim();
    assertFalse(pool.claim().isPresent());
  }
}
