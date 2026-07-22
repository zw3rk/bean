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

import java.io.IOException;
import org.junit.jupiter.api.Test;

/**
 * Task #26 (Change 3, {@code lode/plan/relay-leios-notify-fetch-serving.md}): the sentry's inbound
 * capture listener ({@link SentryInbound}) must, like the light relay (Change 1), wire an
 * <b>empty</b> {@link com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore} onto its
 * {@link com.zw3rk.bean.network.protocols.relay.RelayServer} — the owner directive is
 * capture-ALL-traffic-and-stay-alive, so a v16 leios peer that opens LeiosNotify(18)/LeiosFetch(19)
 * against a dial-able sentry must not stall its capture session. Red before Change 3; green after.
 */
final class SentryInboundLeiosWiringTest {

  @Test
  void theInboundCaptureListenerWiresAnEmptyLeiosLayer() throws IOException {
    try (SentryInbound inbound =
        new SentryInbound(
            Network.PREVIEW,
            0, // ephemeral port
            new CollectingSentryEventSink(),
            new byte[] {7},
            "k",
            CaptureConfig.lightBody(),
            CaptureState.create(1000, 1000),
            /* knownSet= */ null,
            /* bodyCoordinator= */ null)) {
      assertTrue(
          inbound.leiosRelayConfigured(),
          "the sentry's inbound listener must wire an (empty) Leios store so a v16 peer's"
              + " 18/19 is serviced, not stalled (task #26 Change 3)");
    }
  }
}
