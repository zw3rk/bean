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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Structural tests for {@link MultiNetworkRelay} — the one-process, N-network relay (preview +
 * preprod in a single JVM, for the 256 MB fly box). These prove the wiring (build N {@link
 * RelayService} instances, start them all, every fan-out listener is bound, close releases them
 * all) <b>without</b> a full two-producer end-to-end follow — that is {@link RelayServiceTest}'s
 * job.
 */
final class MultiNetworkRelayTest {

  /**
   * A minimal single-network config that binds a fan-out listener on an ephemeral port and does
   * nothing else: empty upstream host ⇒ no follow thread, no swarm, no upstream listener — so
   * {@code start()} only binds the public {@link
   * com.zw3rk.bean.network.protocols.relay.RelayServer}.
   */
  private static RelayService.Config fanOutOnly(long magic) {
    return new RelayService.Config(
        magic, /* upstreamHost */ "", 0, /* listenPort */ 0, 1000, 1000, 0, 100, "mem", null);
  }

  @Test
  @Timeout(30)
  void buildsStartsAndClosesTwoNetworksInOneProcess() throws Exception {
    List<RelayService.Config> configs =
        List.of(fanOutOnly(2L) /* preview */, fanOutOnly(1L) /* preprod */);

    MultiNetworkRelay relay = new MultiNetworkRelay(configs);
    assertEquals(2, relay.networkCount());

    // Two-phase start-what-you-can (#101 A4): services are constructed + started in start(), so both
    // come up here and services() then lists exactly the two that started.
    relay.start();
    assertEquals(2, relay.services().size());

    // Both networks' fan-out listeners are bound (ephemeral ⇒ a real, distinct, non-zero port
    // each).
    int previewPort = relay.services().get(0).listenPort();
    int preprodPort = relay.services().get(1).listenPort();
    assertTrue(previewPort > 0, "preview fan-out listener is bound");
    assertTrue(preprodPort > 0, "preprod fan-out listener is bound");
    assertNotEquals(previewPort, preprodPort, "the two networks bind distinct ports");

    // close() releases both; calling it again is a harmless no-op (idempotent shutdown).
    relay.close();
    relay.close();
  }

  @Test
  void anEmptyConfigListIsRejected() {
    assertThrows(IllegalArgumentException.class, () -> new MultiNetworkRelay(List.of()));
  }
}
