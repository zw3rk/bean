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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * WS64 item 4: {@link RejectedBlockForensics#rejectionCountsByCause()} is the snapshot {@code
 * MetricsServer.RejectionGauges} reads per {@code /metrics} scrape. Unlike the item-3 rate limit
 * (which gates the LOG and the on-disk capture), every sighting of a rejection — first AND repeat —
 * counts here: an alert on "block-path rejections are happening" must keep climbing for as long as
 * a wedge is stuck, not freeze at 1.
 */
final class RejectedBlockForensicsCauseCountsTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static RejectedBlockForensics.Rejection rejection(byte[] hash, String cause) {
    return new RejectedBlockForensics.Rejection(cause, Optional.empty(), hash, 1L, "CONWAY", "d");
  }

  @Test
  void emptyBeforeAnyRejection() {
    RejectedBlockForensics f = new RejectedBlockForensics();
    assertTrue(f.rejectionCountsByCause().isEmpty());
  }

  @Test
  void countsOneRejectionPerCause() {
    RejectedBlockForensics f = new RejectedBlockForensics();
    f.onRejected(rejection(filled(32, 1), "TREASURY_VALUE"));
    f.onRejected(rejection(filled(32, 2), RejectedBlockForensics.HEADER_CAUSE));
    assertEquals(1L, f.rejectionCountsByCause().get("TREASURY_VALUE"));
    assertEquals(1L, f.rejectionCountsByCause().get(RejectedBlockForensics.HEADER_CAUSE));
  }

  @Test
  void aRepeatedRejectionOfTheSameBlockStillIncrementsItsCauseCounter() {
    RejectedBlockForensics f = new RejectedBlockForensics();
    byte[] hash = filled(32, 3);
    f.onRejected(rejection(hash, "PHASE1_BASELINE"));
    f.onRejected(rejection(hash, "PHASE1_BASELINE")); // the SAME block, a reconnect retry
    f.onRejected(rejection(hash, "PHASE1_BASELINE"));
    assertEquals(
        3L,
        f.rejectionCountsByCause().get("PHASE1_BASELINE"),
        "the cause counter is not rate-limited the way the log line is — every sighting counts");
  }

  @Test
  void differentCausesAccumulateIndependently() {
    RejectedBlockForensics f = new RejectedBlockForensics();
    f.onRejected(rejection(filled(32, 4), "TREASURY_VALUE"));
    f.onRejected(rejection(filled(32, 5), "TREASURY_VALUE"));
    f.onRejected(rejection(filled(32, 6), "PHASE2"));
    assertEquals(2L, f.rejectionCountsByCause().get("TREASURY_VALUE"));
    assertEquals(1L, f.rejectionCountsByCause().get("PHASE2"));
  }
}
