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
import org.junit.jupiter.api.Test;

/**
 * The {@code upstreamyness} delivery signal: {@link MutablePeerMetrics#markServed} gives a peer a
 * decaying quality bonus (so recent deliverers are kept/promoted over equal-but-quiet peers), the
 * bonus lapses after the window, and a connection failure still outweighs it.
 */
final class MutablePeerMetricsTest {

  private static PeerAddress peer(int port) {
    return PeerAddress.of(InetAddress.getLoopbackAddress(), port);
  }

  @Test
  void deliveryRaisesQualityOverAQuietPeer() {
    MutablePeerMetrics m = new MutablePeerMetrics();
    PeerAddress served = peer(3001);
    PeerAddress quiet = peer(3002);
    long now = System.nanoTime();
    m.markServed(served);

    assertEquals(MutablePeerMetrics.DELIVER_WEIGHT, m.qualityAt(served, now + 1), 1e-9);
    assertEquals(0.0, m.qualityAt(quiet, now + 1), 1e-9);
    assertTrue(
        m.qualityAt(served, now + 1) > m.qualityAt(quiet, now + 1),
        "a recent deliverer outranks an equal-but-quiet peer");
  }

  @Test
  void deliveryBonusLapsesAfterTheWindow() {
    MutablePeerMetrics m = new MutablePeerMetrics();
    PeerAddress p = peer(3001);
    long approxServed = System.nanoTime();
    m.markServed(p);

    // Well past the window (1 s margin covers the few ns between approxServed and the stored
    // stamp).
    long pastWindow = approxServed + MutablePeerMetrics.DELIVER_WINDOW_NANOS + 1_000_000_000L;
    assertEquals(0.0, m.qualityAt(p, pastWindow), 1e-9, "the bonus lapses — back to neutral");
  }

  @Test
  void aFailureOutweighsRecentDelivery() {
    MutablePeerMetrics m = new MutablePeerMetrics();
    PeerAddress failing = peer(3001);
    PeerAddress pristine = peer(3002);
    long now = System.nanoTime();
    m.markServed(failing);
    m.recordFailure(failing);

    assertTrue(
        m.qualityAt(failing, now + 1) < m.qualityAt(pristine, now + 1),
        "a failing peer ranks below a pristine one even if it just delivered");
    assertEquals(
        -MutablePeerMetrics.FAIL_WEIGHT + MutablePeerMetrics.DELIVER_WEIGHT,
        m.qualityAt(failing, now + 1),
        1e-9);
  }
}
