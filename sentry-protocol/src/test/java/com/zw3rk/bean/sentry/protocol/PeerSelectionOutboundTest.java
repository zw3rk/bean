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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The per-network framework outbound starts + stops cleanly and, with only an unreachable seed, the
 * {@link com.zw3rk.bean.network.protocols.peerselection.PeerSelectionLoop} bounds its connect
 * retries then forgets it — establishing nothing without spinning or throwing. (The capture over a
 * live peer is covered by the CapturePeerConnection + SentryBlockCaptureTest tests.)
 */
final class PeerSelectionOutboundTest {

  @Test
  @Timeout(30)
  void startsAndStopsCleanlyWithAnUnreachableSeed() throws Exception {
    CollectingSentryEventSink sink = new CollectingSentryEventSink();
    PeerSelectionOutbound outbound =
        new PeerSelectionOutbound(
            Network.PREVIEW,
            List.of(new PeerAddress("127.0.0.1", 1)), // nothing listens on port 1 → connect fails
            /* targetPeers= */ 5,
            500,
            2_000,
            /* peerSharing= */ true,
            new byte[] {1},
            "k",
            sink,
            CaptureState.create(1000, 1000),
            CaptureConfig.lightBody(),
            /* knownSet= */ null,
            /* bodyCoordinator= */ null,
            List.of());
    outbound.start();
    Thread.sleep(500); // let the loop attempt + bound the retries
    assertEquals(0, outbound.activePeers(), "an unreachable seed yields no hot peers");
    outbound.close(); // stops cleanly
  }
}
