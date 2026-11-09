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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * ZD162: the per-block-hash rejection counter is keyed on remote-supplied hashes and used to grow
 * for the process lifetime. It is now a bounded LRU: a hot (repeatedly rejected) hash keeps its
 * count, the cold ones are evicted, and the per-cause totals stay exact.
 */
final class Regression_zd162_rejection_hash_counter_is_bounded {

  private static byte[] hashOf(int i) {
    byte[] h = new byte[32];
    h[28] = (byte) (i >>> 24);
    h[29] = (byte) (i >>> 16);
    h[30] = (byte) (i >>> 8);
    h[31] = (byte) i;
    return h;
  }

  private static RejectedBlockForensics.Rejection rejection(byte[] hash) {
    return new RejectedBlockForensics.Rejection(
        "PHASE1_BASELINE", Optional.empty(), hash, 7L, "CONWAY", "input not found in UTxO");
  }

  @Test
  void theCounterIsBoundedHotHashesSurviveAndCauseTotalsStayExact() {
    PrintStream savedErr = System.err;
    PrintStream savedOut = System.out;
    try {
      System.setErr(new PrintStream(new ByteArrayOutputStream(), true));
      System.setOut(new PrintStream(new ByteArrayOutputStream(), true));
      RejectedBlockForensics f = new RejectedBlockForensics();
      byte[] hot = hashOf(0);
      int distinct = RejectedBlockForensics.MAX_TRACKED_BLOCK_HASHES * 2;
      for (int i = 0; i < distinct; i++) {
        f.onRejected(rejection(hashOf(i)));
        if (i % 100 == 0) {
          f.onRejected(rejection(hot)); // the wedge: the same hash is re-sighted constantly
        }
      }
      assertEquals(0, f.rejectionCount(hashOf(1)), "a cold hash from long ago was evicted");
      assertEquals(
          distinct / 100 + 1 + 1,
          f.rejectionCount(hot),
          "a repeatedly re-sighted hash keeps its count (+1 for its own first i=0 sighting)");
      assertEquals(
          (long) distinct + distinct / 100 + 1,
          (long) f.rejectionCountsByCause().get("PHASE1_BASELINE"),
          "per-cause totals count every sighting, evicted or not");
    } finally {
      System.setErr(savedErr);
      System.setOut(savedOut);
    }
  }

  @Test
  void belowTheBoundCountsAreUnchanged() {
    RejectedBlockForensics f = new RejectedBlockForensics();
    byte[] h = hashOf(5);
    f.onRejected(rejection(h));
    f.onRejected(rejection(h));
    assertEquals(2, f.rejectionCount(h));
  }
}
