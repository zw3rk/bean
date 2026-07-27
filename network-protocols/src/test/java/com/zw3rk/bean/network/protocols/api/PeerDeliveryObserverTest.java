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
package com.zw3rk.bean.network.protocols.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class PeerDeliveryObserverTest {

  @Test
  void peerAndDeliveryValuesOwnTheirInputs() {
    byte[] address = {1, 2, 3, 4};
    PeerDeliveryObserver.Peer peer = new PeerDeliveryObserver.Peer(address, 3001);
    address[0] = 9;
    peer.address()[1] = 9;

    assertArrayEquals(new byte[] {1, 2, 3, 4}, peer.address());
    assertThrows(
        IllegalArgumentException.class,
        () -> new PeerDeliveryObserver.Peer(new byte[] {1, 2}, 3001));
    assertThrows(
        IllegalArgumentException.class,
        () -> new PeerDeliveryObserver.Peer(new byte[] {1, 2, 3, 4}, 65_536));
    assertThrows(
        IllegalArgumentException.class,
        () -> new PeerDeliveryObserver.Peer(new byte[] {1, 2, 3, 4}, 0));
  }

  @Test
  void immutableDeliveryObservationsFeedQualityWithoutExposingMutableMetrics() {
    PeerDeliveryObserver observer = new PeerDeliveryObserver();
    PeerDeliveryObserver.Peer peer = new PeerDeliveryObserver.Peer(new byte[] {127, 0, 0, 1}, 3001);

    observer.observe(new PeerDeliveryObserver.Delivery(peer, 2, Instant.EPOCH));
    assertTrue(observer.quality(peer) > 0.0);
    assertEquals(Set.of(peer), observer.snapshot(Set.of(peer)).keySet());
    assertThrows(
        UnsupportedOperationException.class, () -> observer.snapshot(Set.of(peer)).put(peer, 0.0));
  }
}
