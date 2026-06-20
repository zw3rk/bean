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

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Review finding R3: a follower must give up on a permanently-dead peer — emitting {@code
 * peer_abandoned} and returning so the agent's governor can rotate the slot to a discovered peer —
 * rather than retry forever (which would silently starve the live-follow count).
 */
final class SentryFollowerReconnectTest {

  @Test
  @Timeout(15)
  void abandonsADeadPeerInsteadOfRetryingForever() {
    CollectingSentryEventSink sink = new CollectingSentryEventSink();
    SentryConnector dead =
        peer -> {
          throw new RuntimeException("unreachable");
        };
    // Short backoff so the retries are quick; ids-only + no peer-sharing keep it minimal.
    CaptureConfig fast =
        new CaptureConfig(
            CapturePolicy.idsOnly(), BlockPolicy.headersOnly(), false, 5, false, 0, 60_000);
    SentryFollower follower =
        new SentryFollower(
            Network.PREVIEW,
            sink,
            new byte[] {1, 2, 3},
            "k",
            dead,
            CaptureState.create(16, 16),
            fast);

    // running stays TRUE throughout: follow() must STILL return (abandoning the dead peer), not
    // loop
    // forever — the @Timeout fails the test if the old retry-forever behaviour were still present.
    follower.follow(new PeerAddress("203.0.113.1", 3001), () -> true);

    assertTrue(
        sink.payloads.stream().anyMatch(p -> p.eventKind().equals("peer_abandoned")),
        "a dead peer must be abandoned so the governor can free the slot");
  }
}
