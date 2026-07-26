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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for FOLLOW-9 (2026-07-13 deep review §A) — the static {@code --peers} follow overload
 * must run the SAME recovery machinery as the dynamic {@code --ledger-peers} overload.
 *
 * <p><b>The bug.</b> {@link MultiPeerFollower#follow(List, BooleanSupplier)} was a bare "start a
 * {@code runPeer} thread per peer and join" loop — NO stall watchdogs, NO health-tick eviction, NO
 * reconcile loop. All the #69/#88/#136/#177 recovery lived only in the dynamic {@link
 * MultiPeerFollower#follow(java.util.function.Supplier, BooleanSupplier, long)} overload, so a
 * {@code --peers}-only node kept the historical keepalive-masked-stall wedge exposure the watchdogs
 * exist to break.
 *
 * <p><b>The fix.</b> A static list is a constant supplier — the static overload now delegates to the
 * dynamic reconcile loop. This pins that the delegation is live: driving the static overload
 * advances {@link MultiPeerFollower#reconcileTicks()} — the reconcile loop's liveness heartbeat,
 * which the loop bumps once per tick right where it constructs + ticks the stall watchdogs and the
 * health monitor. Pre-fix (the join-only path) the heartbeat never moves off {@code 0} (RED); the
 * watchdog / health-tick behaviour itself is unit-pinned by {@link FollowStallWatchdogTest} and
 * {@link MultiPeerFollowerTest#healthTickRetiresAPeerThatFellBehindTheField}, so a running loop ⇒
 * the recovery machinery is active.
 */
final class Regression_follow9_static_peers_run_recovery_loop {

  /**
   * A peer factory that always refuses to connect — the reconcile loop's liveness does not depend on
   * a peer being reachable (the loop ticks watchdogs + health independently of peer connectivity),
   * and an unreachable peer keeps {@code runPeer} in its own harmless reconnect-backoff loop without
   * needing any header/validator scaffolding.
   */
  private static MultiPeerFollower follower(ChainDb db) {
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, new NoopSink()),
        new MultiPeerSelection(ChainOrder.conway()),
        () -> null, // validator factory — never invoked (the peer never connects/consumes)
        8,
        address -> {
          throw new RuntimeException("unreachable in the FOLLOW-9 wiring test");
        },
        Point.ORIGIN,
        50L); // small reconnect backoff so the unreachable peer thread stays near-idle
  }

  private static final class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  private static void await(BooleanSupplier cond, long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + " ms");
      }
      Thread.sleep(10);
    }
  }

  @Test
  @Timeout(20)
  void staticPeerListRunsTheReconcileRecoveryLoop(@TempDir Path dir) throws Exception {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain")), 2160)) {
      MultiPeerFollower f = follower(db);
      assertEquals(0L, f.reconcileTicks(), "no reconcile tick before the follow starts");

      AtomicBoolean running = new AtomicBoolean(true);
      Thread follow =
          Thread.ofVirtual()
              .name("test-static-follow-9")
              .start(() -> f.follow(List.of("peerA:3001"), running::get));
      try {
        // The static overload must enter the dynamic reconcile loop — the loop that constructs and
        // ticks the stall watchdogs + health monitor — so its liveness heartbeat advances. Pre-fix
        // (the watchdog-less join) the heartbeat stays 0 forever and this await times out (RED).
        await(() -> f.reconcileTicks() >= 1, 10_000);
        assertTrue(
            f.reconcileTicks() >= 1,
            "the static --peers overload runs the reconcile recovery loop (stall watchdogs +"
                + " health tick), not the old watchdog-less join");
      } finally {
        running.set(false);
        follow.interrupt();
        follow.join(3_000);
      }
    }
  }
}
