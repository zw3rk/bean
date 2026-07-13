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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.io.IOException;
import java.net.ServerSocket;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * RELAY-13 — the outbound dialer must retire a discovered peer that has become permanently
 * unreachable, freeing its cap slot so discovery can keep expanding. Pre-fix, a discovered peer at
 * a dead endpoint kept an immortal 15&nbsp;s reconnect loop AND its slot forever; after churn the
 * 20-slot dialled set was all dead peers and discovery stopped (directly against the #110 "peer the
 * real Musashi SPOs" lever). Bootstrap peers are operator-chosen and are never evicted.
 */
final class Regression_relay13_dead_dialled_peer_evicted {

  private static final long MAGIC = 2L; // Preview

  private static void await(BooleanSupplier cond, long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + " ms");
      }
      Thread.sleep(20);
    }
  }

  /** A 127.0.0.1 port with nothing listening — every dial is connection-refused. */
  private static int deadPort() throws IOException {
    try (ServerSocket s = new ServerSocket(0)) {
      return s.getLocalPort(); // closed on return of the try-with-resources → nobody listens
    }
  }

  @Test
  @Timeout(30)
  void aDiscoveredPeerFailingNDialsIsEvictedAndItsSlotFreed() throws Exception {
    RelayBootstrapDialer.Peer dead = new RelayBootstrapDialer.Peer("127.0.0.1", deadPort());
    AtomicBoolean running = new AtomicBoolean(true);
    RelayBootstrapDialer dialer =
        new RelayBootstrapDialer(
            List.of(), // no bootstrap peers — the target is a discovered peer
            MAGIC,
            new WindowedChainReader(100, 100),
            n -> List.<PeerAddress>of(),
            running::get,
            /* maxDialledPeers= */ 20,
            /* dialable= */ addr -> true,
            /* maxConsecutiveDialFailures= */ 2,
            /* reconnectBackoffMillis= */ 30L);

    dialer.startDiscoveredDialLoopForTest(dead);
    assertTrue(dialer.isDialled(dead), "the discovered peer occupies a slot while dialling");

    await(() -> !dialer.isDialled(dead), 15_000);
    assertFalse(
        dialer.isDialled(dead),
        "a discovered peer unreachable N times running is evicted (its reconnect loop ends)");
    assertEquals(0, dialer.dialledCount(), "its cap slot is freed for a fresh discovery");

    running.set(false);
  }

  @Test
  @Timeout(30)
  void aBootstrapPeerFailingDialsIsNeverEvicted() throws Exception {
    RelayBootstrapDialer.Peer dead = new RelayBootstrapDialer.Peer("127.0.0.1", deadPort());
    AtomicBoolean running = new AtomicBoolean(true);
    RelayBootstrapDialer dialer =
        new RelayBootstrapDialer(
            List.of(dead), // a bootstrap peer — operator-chosen, retried forever
            MAGIC,
            new WindowedChainReader(100, 100),
            n -> List.<PeerAddress>of(),
            running::get,
            /* maxDialledPeers= */ 20,
            /* dialable= */ addr -> true,
            /* maxConsecutiveDialFailures= */ 2,
            /* reconnectBackoffMillis= */ 30L);

    dialer.start();
    // Well beyond maxConsecutiveDialFailures × backoff: a discovered peer would be gone by now.
    Thread.sleep(500);
    assertTrue(
        dialer.isDialled(dead), "a bootstrap peer is never evicted, however long it stays down");

    running.set(false);
  }
}
