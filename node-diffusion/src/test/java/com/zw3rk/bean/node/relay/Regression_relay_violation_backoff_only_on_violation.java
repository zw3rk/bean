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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * Review of 8c9f1c9ed: the violation backoff applies only to a close that IS a violation close,
 * and a violation after a long clean session starts the count afresh. Before, a violation every few
 * hours climbed the count to the 300 s cap for good, and any later ordinary close (a relay
 * redeploy, a prober reap) waited the violation backoff — up to 7.5 min — unlogged.
 */
final class Regression_relay_violation_backoff_only_on_violation {

  private static final long SIX_HOURS = 6 * 3_600_000L;

  @Test
  void aViolationAfterALongCleanSessionIsTheFirstInARow() {
    assertEquals(1, RelayUpstreamClient.nextViolationCloses(5, true, SIX_HOURS));
    assertEquals(6, RelayUpstreamClient.nextViolationCloses(5, true, 5_000), "short: one more");
    assertEquals(0, RelayUpstreamClient.nextViolationCloses(5, false, SIX_HOURS), "clean: reset");
    assertEquals(5, RelayUpstreamClient.nextViolationCloses(5, false, 5_000), "short: kept");
  }

  @Test
  void anOrdinaryCloseWaitsTheOrdinaryBackoffWhateverTheCount() {
    assertEquals(
        RelayUpstreamClient.backoffMillis(200, 1, 0.5),
        RelayUpstreamClient.redialWaitMillis(false, 5, 200, 1, 0.5),
        "not a violation: the old backoff, though five violations came before");
    assertEquals(200, RelayUpstreamClient.redialWaitMillis(false, 9, 200, 0, 0));
  }

  @Test
  void aViolationCloseWaitsTheViolationBackoff() {
    assertEquals(800, RelayUpstreamClient.redialWaitMillis(true, 2, 200, 0, 0));
    assertEquals(300_000, RelayUpstreamClient.redialWaitMillis(true, 40, 200, 0, 0), "capped");
  }
}
