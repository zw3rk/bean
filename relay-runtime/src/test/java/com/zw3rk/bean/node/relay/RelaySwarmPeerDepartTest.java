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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * RELAY-14: {@link RelaySwarm#reconcileOnce} must fire the departed-peer hook the moment a sibling
 * leaves the discovery set — the seam the production owner points at {@link
 * SwarmConnectionPool#forget} so a departed sibling's pooled body-fetch mux is evicted at once
 * (alongside the existing {@code gossip.forget}). A follower for a still-current peer must NOT fire
 * it.
 *
 * <p>Driven through the package-private {@code reconcileOnce} seam with an injected peer source
 * (the same deterministic pattern as {@link Regression_101_swarm_reconcile_survives_throw}) and a
 * capturing hook, so no background {@code swarm-manager} thread is involved. The still-current
 * follower is kept ALIVE (parked on a latch) so the reconcile leaves it untouched — no real dial is
 * started.
 */
final class RelaySwarmPeerDepartTest {

  private static final long MAGIC = 2L; // Preview

  @Test
  @Timeout(20)
  void reconcileFiresTheDepartHookForADepartedSiblingOnly() throws InterruptedException {
    SwarmPeers peers = new SwarmPeers("app.internal", Set.of(), name -> List.of());
    WindowedChainReader window = new WindowedChainReader(1000, 1000);
    AtomicBoolean running = new AtomicBoolean(true);
    List<String> departed = new ArrayList<>();
    RelaySwarm swarm =
        new RelaySwarm(peers, /* peerPort= */ 1, MAGIC, window, running::get, departed::add);

    CountDownLatch park = new CountDownLatch(1);
    Thread alive =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    park.await();
                  } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                  }
                });
    try {
      Map<String, Thread> followers = new HashMap<>();
      // "gone" — a DEAD follower (unstarted => !isAlive()) whose peer has DEPARTED the current set.
      followers.put("gone", Thread.ofVirtual().unstarted(() -> {}));
      // "stillhere" — an ALIVE follower whose peer is STILL discovered; reconcile must leave it be.
      followers.put("stillhere", alive);

      List<String> current = List.of("stillhere");
      swarm.reconcileOnce(() -> current, followers);

      assertEquals(
          List.of("gone"),
          departed,
          "onPeerDepart fires exactly once, for the sibling that left the discovery set");
      assertFalse(followers.containsKey("gone"), "the departed sibling's dead follower was reaped");
      assertTrue(
          followers.containsKey("stillhere"),
          "a still-discovered peer's live follower is untouched, not forgotten");
    } finally {
      park.countDown(); // release the parked follower
      running.set(false);
      alive.join();
    }
  }
}
