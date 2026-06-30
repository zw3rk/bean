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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.relay.RelayFollower;
import com.zw3rk.bean.node.relay.WindowedChainReader;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (#58): a relay follow loop pointed at a peer with <b>no chain yet</b> (e.g. a
 * freshly-deployed swarm before any producer connects) must <b>back off between reconnects</b>, not
 * busy-loop. The bug: the reconnect {@code sleep(backoff)} sat only in the {@code catch}, so when
 * the follow RETURNED cleanly (an empty/Done peer: {@code findIntersect} → IntersectNotFound →
 * re-anchor → peer tip = origin → return) the loop reconnected with zero delay — observed live as
 * connect/ disconnect churn (CPU + log spam) between two fly machines whose swarm had no chain. The
 * fix moves the backoff to run after every iteration (clean return OR exception).
 *
 * <p>This drives {@link RelayFollower#follow} (the same loop shape as {@code RelaySwarm}'s per-peer
 * follower) against an EMPTY {@link RelayServer} and asserts the connection count over a fixed
 * window is rate-limited — a few (window/backoff), not the hundreds a busy-loop would produce.
 */
final class Regression_58_relay_follow_backoff_on_empty_peer {

  private static final long MAGIC = 2L; // Preview

  @Test
  @Timeout(30)
  void followAgainstAnEmptyPeerBacksOffInsteadOfBusyReconnecting() throws Exception {
    WindowedChainReader emptyServerWindow =
        new WindowedChainReader(100, 100); // no blocks ever added
    AtomicInteger connects = new AtomicInteger();
    AtomicBoolean running = new AtomicBoolean(true);
    try (RelayServer server =
        new RelayServer(
            0,
            MAGIC,
            emptyServerWindow,
            null,
            (base, peer) -> base,
            peer -> connects.incrementAndGet(),
            peer -> {})) {
      server.start();

      long backoffMillis = 400;
      Thread follower =
          Thread.ofVirtual()
              .name("test-empty-follow")
              .start(
                  () ->
                      RelayFollower.follow(
                          "localhost",
                          server.port(),
                          MAGIC,
                          new WindowedChainReader(100, 100),
                          running::get,
                          backoffMillis));

      Thread.sleep(1_200); // ~3 backed-off reconnects; a busy-loop would be many dozens
      running.set(false);
      follower.interrupt();
      follower.join(3_000);

      int n = connects.get();
      // Fixed: ~1200/440 ≈ 3 connects. Busy-loop (the bug): tens-to-hundreds. A generous ceiling
      // cleanly separates the two regimes without flaking on a slow CI box.
      assertTrue(
          n <= 8,
          "expected backed-off reconnects against an empty peer, got " + n + " (busy-loop)");
    }
  }
}
