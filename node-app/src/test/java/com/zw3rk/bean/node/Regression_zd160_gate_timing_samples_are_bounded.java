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

import org.junit.jupiter.api.Test;

/**
 * ZD160: the armed gate-timing recorder kept one sample per judged block forever. The retained
 * samples are now capped (oldest dropped) while the totals and the judged count stay exact.
 */
final class Regression_zd160_gate_timing_samples_are_bounded {

  @Test
  void retainedSamplesAreCappedButTotalsAndCountStayExact() {
    MultiPeerGateTiming t = new MultiPeerGateTiming(3);
    for (int i = 1; i <= 10; i++) {
      t.recordBlock(100L * i, i, 10L, 1L);
    }
    assertEquals(3, t.blockCount(), "retained samples are bounded");
    assertEquals(10L, t.judgedBlocks());
    assertEquals(800L, t.blockAt(0).slot(), "the oldest retained sample is the 8th block");
    assertEquals(1000L, t.blockAt(2).slot());
    assertEquals(100L, t.phase1Nanos(), "totals include the dropped samples");
    assertEquals(10L, t.phase2Nanos());
  }

  @Test
  void belowTheCapNothingIsDropped() {
    MultiPeerGateTiming t = new MultiPeerGateTiming(3);
    t.recordBlock(100L, 1, 5L, 2L);
    t.recordBlock(200L, 2, 5L, 2L);
    assertEquals(2, t.blockCount());
    assertEquals(2L, t.judgedBlocks());
    assertEquals(100L, t.blockAt(0).slot());
    assertEquals(10L, t.phase1Nanos());
  }
}
