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
package com.zw3rk.bean.network.protocols.peerselection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.net.InetAddress;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * PS-5: a DNS lookup must not stall the selection loop. {@link SystemDnsResolver#withTimeout}
 * bounds a resolution and yields an empty result if it overruns, so a slow/unresponsive resolver
 * costs the caller at most the deadline (and just fewer candidates), never an indefinite block.
 */
final class SystemDnsResolverTest {

  @Test
  @Timeout(10)
  void slowResolutionTimesOutToEmpty() {
    long startNanos = System.nanoTime();
    List<PeerAddress> result =
        SystemDnsResolver.withTimeout(
            () -> {
              try {
                Thread.sleep(2_000); // far longer than the 150 ms deadline below
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return List.of(PeerAddress.of(InetAddress.getLoopbackAddress(), 1));
            },
            150);
    long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;
    assertTrue(result.isEmpty(), "a resolution slower than the deadline yields empty");
    assertTrue(
        elapsedMillis < 1_500, "the caller is released at the deadline, not after the sleep");
  }

  @Test
  @Timeout(10)
  void fastResolutionReturnsItsResult() {
    PeerAddress peer = PeerAddress.of(InetAddress.getLoopbackAddress(), 3001);
    assertEquals(List.of(peer), SystemDnsResolver.withTimeout(() -> List.of(peer), 5_000));
  }
}
