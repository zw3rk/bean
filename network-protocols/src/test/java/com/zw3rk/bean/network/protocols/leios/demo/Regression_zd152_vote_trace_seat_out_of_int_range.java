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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * ZD152: an all-digit seat token above int range threw NumberFormatException out of {@code
 * forSeats}, killing responder construction. A bad trace flag must yield OFF, never an exception.
 */
final class Regression_zd152_vote_trace_seat_out_of_int_range {

  @Test
  void anOutOfRangeSeatIsDroppedNotThrown() {
    LeiosVoteTrace trace = assertDoesNotThrow(() -> LeiosVoteTrace.forSeats("99999999999"));
    assertFalse(trace.enabled());
  }

  @Test
  void anOutOfRangeSeatBesideValidOnesKeepsTheValidOnes() {
    LeiosVoteTrace trace = LeiosVoteTrace.forSeats("4, 99999999999 ,35");
    assertTrue(trace.traces(4));
    assertTrue(trace.traces(35));
    assertFalse(trace.traces(5));
  }

  @Test
  void ordinaryListsAreUnchanged() {
    assertTrue(LeiosVoteTrace.forSeats("1,2").traces(2));
    assertFalse(LeiosVoteTrace.forSeats("").enabled());
  }
}
