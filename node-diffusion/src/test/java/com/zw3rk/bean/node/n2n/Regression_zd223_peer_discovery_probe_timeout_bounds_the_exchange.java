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
package com.zw3rk.bean.node.n2n;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/**
 * ZD223: the probe timeout of {@link PeerDiscovery#discoverFrom} bounds the whole exchange, not
 * only the TCP connect. A peer that accepts the connection and then stays silent used to cost the
 * 60 s handshake default per probe.
 */
final class Regression_zd223_peer_discovery_probe_timeout_bounds_the_exchange {

  /** (-) A silent peer fails within a few probe timeouts, nowhere near the 60 s default. */
  @Test
  void aSilentPeerIsAbandonedWithinTheProbeTimeout() throws Exception {
    try (ServerSocket silent = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      Thread accepter =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try (Socket held = silent.accept()) {
                      Thread.sleep(20_000); // hold the connection open, say nothing
                    } catch (Exception ignored) {
                      // the test ended
                    }
                  });
      try {
        assertTimeoutPreemptively(
            Duration.ofSeconds(15),
            () ->
                assertThrows(
                    RuntimeException.class,
                    () ->
                        PeerDiscovery.discoverFrom(
                            new PeerEndpoint("127.0.0.1", silent.getLocalPort()), 164L, 3, 400)));
      } finally {
        accepter.interrupt();
      }
    }
  }
}
