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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.foreign.MemorySegment;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link BloomFilter} — the in-RAM per-run membership filter. The load-bearing
 * guarantee is <b>no false negatives</b>: every added key must test positive forever (a false
 * negative in an LSM would hide a live UTxO). False positives are allowed and only need to stay
 * near the configured budget so point lookups stay near one I/O.
 */
class BloomFilterTest {

  @Test
  void noFalseNegatives() {
    BloomFilter f = BloomFilter.create(10_000, BloomFilter.DEFAULT_BITS_PER_KEY);
    Random rnd = new Random(42);
    long[][] keys = new long[10_000][2];
    for (int i = 0; i < keys.length; i++) {
      keys[i][0] = rnd.nextLong();
      keys[i][1] = rnd.nextLong();
      f.add(keys[i][0], keys[i][1]);
    }
    for (long[] k : keys) {
      assertTrue(f.mightContain(k[0], k[1]), "added key must test positive");
    }
  }

  @Test
  void falsePositiveRateNearBudget() {
    int n = 20_000;
    BloomFilter f = BloomFilter.create(n, BloomFilter.DEFAULT_BITS_PER_KEY);
    Random rnd = new Random(7);
    for (int i = 0; i < n; i++) {
      f.add(rnd.nextLong(), rnd.nextLong());
    }
    // Probe with keys we never inserted (disjoint stream) and count false positives.
    int probes = 100_000;
    int fp = 0;
    Random other = new Random(99);
    for (int i = 0; i < probes; i++) {
      if (f.mightContain(other.nextLong(), other.nextLong())) {
        fp++;
      }
    }
    double rate = (double) fp / probes;
    // 10 bits/key, k=7 ⇒ theoretical ~0.82%. A generous 3% bound is robust to RNG jitter.
    assertTrue(rate < 0.03, "false-positive rate too high: " + rate);
  }

  @Test
  void emptyFilterContainsNothing() {
    BloomFilter f = BloomFilter.create(1_000, BloomFilter.DEFAULT_BITS_PER_KEY);
    Random rnd = new Random(1);
    for (int i = 0; i < 1_000; i++) {
      assertFalse(f.mightContain(rnd.nextLong(), rnd.nextLong()));
    }
  }

  @Test
  void serializeAndOpenRoundTrip() throws Exception {
    BloomFilter f = BloomFilter.create(5_000, BloomFilter.DEFAULT_BITS_PER_KEY);
    Random rnd = new Random(3);
    long[][] keys = new long[5_000][2];
    for (int i = 0; i < keys.length; i++) {
      keys[i][0] = rnd.nextLong();
      keys[i][1] = rnd.nextLong();
      f.add(keys[i][0], keys[i][1]);
    }
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bos)) {
      f.writeTo(out);
    }
    byte[] bytes = bos.toByteArray();
    assertEquals(f.byteSize(), bytes.length);

    BloomFilter reopened = BloomFilter.open(MemorySegment.ofArray(bytes));
    assertEquals(f.bitCount(), reopened.bitCount());
    assertEquals(f.hashCount(), reopened.hashCount());
    for (long[] k : keys) {
      assertTrue(reopened.mightContain(k[0], k[1]), "reopened filter lost an added key");
    }
  }

  @Test
  void openRejectsTruncated() {
    byte[] tooShort = new byte[BloomFilter.HEADER_BYTES - 1];
    assertThrows(StorageException.class, () -> BloomFilter.open(MemorySegment.ofArray(tooShort)));
  }
}
