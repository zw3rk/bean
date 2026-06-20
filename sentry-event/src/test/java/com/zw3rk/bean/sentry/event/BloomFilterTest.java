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
package com.zw3rk.bean.sentry.event;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

final class BloomFilterTest {

  /**
   * 32-byte id #n. Real ids are uniform cryptographic hashes (tx-id = Blake2b of the tx), and the
   * bloom's FPR analysis assumes uniform inputs — so model that with a seeded PRNG, not a
   * structured pattern (a linear pattern would defeat the double-hashing and inflate the FPR
   * artificially).
   */
  private static byte[] id(int n) {
    byte[] b = new byte[32];
    new java.util.Random(0x9E3779B97F4A7C15L ^ n).nextBytes(b);
    return b;
  }

  @Test
  void noFalseNegatives_andDetectsAbsent() {
    BloomFilter.Builder b = BloomFilter.builder(1 << 16, 7, 42L);
    for (int n = 0; n < 500; n++) {
      b.add(id(n));
    }
    BloomFilter bloom = b.build();
    assertEquals(42L, bloom.generation());

    // Every added id must test positive (a bloom has NO false negatives).
    for (int n = 0; n < 500; n++) {
      assertTrue(bloom.mightContain(id(n)), "added id " + n + " must be present");
    }
    // Absent ids are overwhelmingly negative at this fill (sanity, not a hard FPR bound).
    int falsePositives = 0;
    for (int n = 500; n < 1500; n++) {
      if (bloom.mightContain(id(n))) {
        falsePositives++;
      }
    }
    assertTrue(falsePositives < 50, "FPR sanity (got " + falsePositives + "/1000)");
  }

  @Test
  void roundTripsThroughWireBytes() {
    BloomFilter.Builder b = BloomFilter.builder(4096, 5, 7L);
    List<byte[]> added = new ArrayList<>();
    for (int n = 0; n < 100; n++) {
      added.add(id(n));
      b.add(id(n));
    }
    BloomFilter bloom = b.build();

    byte[] wire = bloom.toBytes();
    BloomFilter decoded = BloomFilter.fromBytes(wire);

    assertEquals(bloom.bitCount(), decoded.bitCount());
    assertEquals(bloom.hashCount(), decoded.hashCount());
    assertEquals(bloom.generation(), decoded.generation());
    assertArrayEquals(wire, decoded.toBytes(), "re-encode must be byte-identical");
    for (byte[] x : added) {
      assertTrue(decoded.mightContain(x));
    }
  }

  @Test
  void emptyBloomContainsNothing() {
    BloomFilter empty = BloomFilter.builder(1024, 4, 0L).build();
    assertFalse(empty.mightContain(id(1)));
  }
}
