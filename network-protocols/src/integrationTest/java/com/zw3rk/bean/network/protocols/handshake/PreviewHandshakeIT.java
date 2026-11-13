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
package com.zw3rk.bean.network.protocols.handshake;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.LiveNetwork;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Gate 1: connect to a live Preview relay over TCP, run the Node-to-Node
 * handshake, and assert the peer accepts a version with the Preview network
 * magic (2). Skipped (not failed) when the relay is unreachable, so offline CI
 * stays green; run it with {@code make test-integration NETWORK=preview}.
 *
 * <p>Live-network test. Opt-in: set {@code BEAN_IT_LIVE=1} (or {@code -Dcardano.bean.it.live=true},
 * or run {@code make integration-check-live}); otherwise it is skipped. With live mode on it is
 * skipped only if the endpoint is unreachable.
 */
@ExtendWith(LiveNetwork.class)
final class PreviewHandshakeIT {

  private static final String HOST =
      System.getProperty("preview.relay.host", "preview-node.play.dev.cardano.org");
  private static final int PORT = Integer.getInteger("preview.relay.port", 3001);
  private static final long PREVIEW_MAGIC = 2L;

  @Test
  @Timeout(30)
  void negotiatesWithLivePreviewRelay() {
    Mux mux;
    try {
      mux = Mux.connectTcp(HOST, PORT, 10_000);
    } catch (RuntimeException unreachable) {
      Assumptions.abort("Preview relay " + HOST + ":" + PORT + " unreachable: " + unreachable.getMessage());
      return;
    }
    try {
      HandshakeResult result =
          HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), PREVIEW_MAGIC);
      System.out.println("[PreviewHandshakeIT] " + result);
      HandshakeResult.Accepted accepted =
          assertInstanceOf(
              HandshakeResult.Accepted.class, result, "expected acceptance, got: " + result);
      assertEquals(PREVIEW_MAGIC, accepted.data().networkMagic());
      assertTrue(accepted.version() >= Handshake.MIN_VERSION, "negotiated version too low");
    } finally {
      mux.close();
    }
  }
}
