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
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The producer's relay reconnect backoff: short after a drop, bounded, jittered. */
final class RelayUpstreamClientBackoffTest {

  @Test
  void aDropAfterALiveSessionRedialsAfterTheShortBase() {
    assertEquals(500, RelayUpstreamClient.backoffMillis(500, 0, 0.0));
    assertEquals(500, RelayUpstreamClient.backoffMillis(500, 1, 0.0));
  }

  @Test
  void jitterAddsAtMostHalfTheBase() {
    long max = RelayUpstreamClient.backoffMillis(500, 1, 0.999999);
    assertTrue(max >= 500 && max <= 750, "jittered within [500,750]: " + max);
  }

  @Test
  void repeatedFailedDialsBackOffUpToTheCap() {
    assertEquals(1000, RelayUpstreamClient.backoffMillis(500, 2, 0.0));
    assertEquals(2000, RelayUpstreamClient.backoffMillis(500, 3, 0.0));
    assertEquals(5000, RelayUpstreamClient.backoffMillis(500, 50, 0.0));
  }

  @Test
  void aBaseAboveTheCapIsKept() {
    assertEquals(8000, RelayUpstreamClient.backoffMillis(8000, 4, 0.0));
  }

  @Test
  void theFallbackReasonDoesNotOverwriteARecordedDropReason() {
    var status = new RelayEgressStatus("h", 1, 0L);
    status.markUp(1L);
    status.markDown("keep-alive prober closed the link: dead", 2L);
    RelayUpstreamClient.markSessionEnded(status, true);
    assertTrue(status.heartbeatLine(3L, 60_000).contains("keep-alive prober closed the link"));

    var other = new RelayEgressStatus("h", 1, 0L);
    other.markUp(1L);
    RelayUpstreamClient.markSessionEnded(other, false);
    assertTrue(other.heartbeatLine(3L, 60_000).contains("egress session ended"));
  }
}
