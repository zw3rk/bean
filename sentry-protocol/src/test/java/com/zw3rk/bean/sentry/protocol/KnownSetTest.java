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

import com.zw3rk.bean.sentry.event.BloomFilter;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

final class KnownSetTest {

  private static byte[] id(int b) {
    byte[] x = new byte[32];
    Arrays.fill(x, (byte) b);
    return x;
  }

  @Test
  void unknownNetworkOrEmptyMeansNotKnown() {
    KnownSet ks = new KnownSet();
    assertFalse(ks.mightContain("preview", id(1)), "no bloom yet ⇒ not known (we'll claim it)");
  }

  @Test
  void perNetworkBloomGatesContainment() {
    KnownSet ks = new KnownSet();
    ks.update("preview", BloomFilter.builder(4096, 5, 1L).add(id(0xAA)).build());

    assertTrue(ks.mightContain("preview", id(0xAA)), "added id is present");
    assertFalse(ks.mightContain("preview", id(0xBB)), "absent id");
    assertFalse(ks.mightContain("mainnet", id(0xAA)), "blooms are per-network — no cross-talk");
  }

  @Test
  void refreshSwapsTheBloom() {
    KnownSet ks = new KnownSet();
    ks.update("preview", BloomFilter.builder(4096, 5, 1L).add(id(1)).build());
    assertTrue(ks.mightContain("preview", id(1)));
    // A newer generation that no longer carries id(1) (rolling window aged it out).
    ks.update("preview", BloomFilter.builder(4096, 5, 2L).add(id(2)).build());
    assertFalse(ks.mightContain("preview", id(1)), "swapped to the newer bloom");
    assertTrue(ks.mightContain("preview", id(2)));
  }
}
