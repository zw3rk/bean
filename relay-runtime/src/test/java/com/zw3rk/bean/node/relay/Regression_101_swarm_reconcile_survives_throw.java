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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (#101 A2): {@link RelaySwarm}'s reconcile tick must never take the swarm
 * follower-reconciler down. A {@link RuntimeException} thrown while reconciling (e.g. from a
 * discovery refresh or {@code startFollower}) must be swallowed so the NEXT tick still restarts dead
 * followers and follows newly-discovered siblings.
 *
 * <p>Without the catch-all the reconciler thread dies on the first such throw: existing follows keep
 * self-reconnecting, but dead ones are never restarted and new peers are never followed — carry
 * silently decays until a process restart. In the unified preview+preprod+leios JVM one net's
 * discovery hiccup must not blind another net's swarm.
 *
 * <p>Driven through the package-private {@link RelaySwarm#reconcileOnce} seam (the same
 * step-deterministically pattern as {@code SwarmBackhaulWatchdog.tickOnce()}), with a peer source
 * that throws on its first call and recovers after — so the assertion never races the background
 * {@code swarm-manager} thread. RED pre-fix: the throw propagates out of {@code reconcileOnce}.
 */
final class Regression_101_swarm_reconcile_survives_throw {

  private static final long MAGIC = 2L; // Preview
  private static final String HOST = "127.0.0.1";

  @Test
  @Timeout(20)
  void aThrowingReconcileTickIsSwallowedAndTheFollowerIsStartedNextTick() throws IOException {
    // A definitely-closed port so a started follower's dial is refused fast (it then backs off and
    // stays alive — running=true and the real peer set still contains HOST — so it is not reaped).
    int closedPort;
    try (ServerSocket s = new ServerSocket(0)) {
      closedPort = s.getLocalPort();
    }

    // The REAL discovery the follower's own loop consults: it must contain HOST so the just-started
    // follower keeps looping (alive) rather than exiting immediately and being reaped this tick.
    SwarmPeers realPeers = new SwarmPeers("app.internal", Set.of(), name -> List.of(HOST));
    realPeers.refresh();

    WindowedChainReader window = new WindowedChainReader(1000, 1000);
    AtomicBoolean running = new AtomicBoolean(true);
    RelaySwarm swarm = new RelaySwarm(realPeers, closedPort, MAGIC, window, running::get);

    // The reconcile-tick peer SOURCE: throws once, then recovers to {HOST}.
    AtomicInteger sourceCalls = new AtomicInteger();
    Supplier<List<String>> throwingOnce =
        () -> {
          if (sourceCalls.getAndIncrement() == 0) {
            throw new RuntimeException("injected discovery refresh failure");
          }
          return List.of(HOST);
        };

    Map<String, Thread> followers = new HashMap<>();
    try {
      // Tick 1: the source throws — reconcileOnce must swallow it (no propagation, no follower yet).
      assertDoesNotThrow(
          () -> swarm.reconcileOnce(throwingOnce, followers),
          "a throwing reconcile tick must not take the reconciler down");
      assertTrue(followers.isEmpty(), "a throwing discovery tick starts no follower");

      // Tick 2: the source recovers — the reconciler must resume and (re)start the follower.
      swarm.reconcileOnce(throwingOnce, followers);
      assertTrue(
          followers.containsKey(HOST),
          "the reconciler recovered on the next tick and started the follower");
      assertTrue(followers.get(HOST).isAlive(), "the (re)started follower is running");
    } finally {
      running.set(false); // let the follower exit its reconnect loop
    }
  }
}
