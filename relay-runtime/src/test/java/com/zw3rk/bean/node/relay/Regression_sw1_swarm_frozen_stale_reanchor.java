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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.follow.FollowBlock;
import com.zw3rk.bean.node.follow.FollowDial;
import com.zw3rk.bean.node.follow.FollowPolicy;
import com.zw3rk.bean.node.follow.FollowSession;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (SW-1 / task #171 — swarm frozen-stale re-anchor): the live 2026-07-06 failure. The
 * producer's anycast feed reached one machine ({@code fra}, at {@code 4904257}); the non-fed
 * machines redistributed it via the swarm but, when the feed froze, {@code sjc/iad/nrt} stranded
 * ~1165 blocks behind (at {@code 4903054}), all reporting {@code Δ=0}, {@code ⚠ PARKED}, and
 * <b>never recovered</b> for 40+ minutes. Three gaps combined:
 *
 * <ol>
 *   <li>swarm followers had no wall-clock backstop (only the fed ingress self-recovers, #90/#155);
 *   <li>{@code reanchorAhead} (#91) only fires on {@code IntersectNotFound} + higher tip — a
 *       laggard following a <em>frozen</em> sibling intersects it (rolls 0), so it never fires;
 *   <li>the {@code PARKED} signal is blind (pure forward-progress, no absolute-lag reference), so a
 *       frozen laggard and the leading-tip machine looked identical.
 * </ol>
 *
 * <p>SW-1a (wall-clock staleness vs the gossiped fleet-max) + SW-1b (directed re-anchor to the
 * leader) close all three. These cases drive the <b>real production pipeline</b> — {@link
 * SwarmBackhaulWatchdog} → {@link FollowSession#followOnce} → {@code N2nFollowEngine} → the
 * extend-only {@code WindowedChainReader.reanchorAhead} — against a real {@link RelayServer}
 * leader, with a scripted clock so the staleness is detected deterministically (no real-time wait).
 *
 * <p>Coverage: (a) a frozen follower behind an ahead leader is detected maybe-stale by the wall
 * clock and re-anchors + catches up; (b) the re-anchor is EXTEND-ONLY (the served tip never drops —
 * no {@code rollbackTo(ORIGIN)} wipe, the #33 invariant); (c) a machine AT the fleet-leading tip is
 * NOT judged stale (the false-positive fix — see also {@link SwarmBackhaulWatchdogTest} and {@link
 * RelayHeartbeatTest}); (d) it is idempotent under a reconnect (no thrash once caught up).
 */
final class Regression_sw1_swarm_frozen_stale_reanchor {

  private static final long MAGIC = 2L; // Preview
  private static final int HOT_WINDOW_BLOCKS = 600; // mirrors RelaySwarm.HOT_WINDOW_BLOCKS
  private static final long STALL_DEADLINE_NANOS = 100L; // scripted-clock deadline
  private static final long GOSSIP_TTL_NANOS = 10_000_000L;
  private static final long LAG_MARGIN = 3;

  /** A 32-byte non-empty prev_hash so the fixture chains are NOT genesis-rooted. */
  private static byte[] prevRoot(int b) {
    byte[] p = new byte[32];
    Arrays.fill(p, (byte) b);
    return p;
  }

  private static FollowBlock stored(Blk b) {
    return new FollowBlock(
        b.blockNo(), b.slot(), b.headerHash(), b.prevHash(), b.ns8Header(), b.body());
  }

  private static WindowedChainReader windowOf(List<Blk> chain) {
    WindowedChainReader w = new WindowedChainReader(1000, 1000);
    for (Blk b : chain) {
      assertTrue(w.addBlock(stored(b)), "seed fixture block " + b.blockNo());
    }
    return w;
  }

  private static void await(BooleanSupplier cond, long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + " ms");
      }
      Thread.sleep(20);
    }
  }

  @Test
  @Timeout(60)
  void aFrozenFollowerDetectsStalenessAndReanchorsToTheLeadingSiblingExtendOnly() throws Exception {
    // The stranded laggard's producer-filled window, frozen at [100..105] — the 4903054 state.
    List<Blk> tail = RelayChainFixtures.chainFrom(100, 6, prevRoot(0xAB), 5_000);
    WindowedChainReader follower = windowOf(tail);
    assertEquals(105, follower.tip().blockNo());
    Blk staleTailTip = tail.get(tail.size() - 1); // block 105 — must be dropped after the jump

    // The fleet leader on a chain the laggard shares no resume point with — fra at 4904257. It
    // retains [200..205] now and will forge [206, 207] once the laggard has re-anchored onto it.
    List<Blk> leaderChain = RelayChainFixtures.chainFrom(200, 8, prevRoot(0xCD), 9_000); // 200..207
    WindowedChainReader leader = windowOf(leaderChain.subList(0, 6)); // 200..205

    AtomicBoolean running = new AtomicBoolean(true);
    AtomicLong clock = new AtomicLong(0L); // scripted monotonic clock

    // SW-1b gossip: the swarm has observed the leader at 205 (what a normal sibling follow
    // reports).
    SwarmTipGossip gossip = new SwarmTipGossip(GOSSIP_TTL_NANOS);
    gossip.observe("localhost", 205, leaderChain.get(5).point(), clock.get());

    // The directed re-anchor: follow the leader (real engine) on its own thread, one at a time.
    AtomicInteger reanchorSpawns = new AtomicInteger();
    AtomicBoolean inFlight = new AtomicBoolean(false);
    List<Thread> followThreads = new CopyOnWriteArrayList<>();

    try (RelayServer leaderRelay = new RelayServer(0, MAGIC, leader)) {
      leaderRelay.start();
      int leaderPort = leaderRelay.port();

      SwarmBackhaulWatchdog.DirectedReanchor reanchor =
          target -> {
            if (!inFlight.compareAndSet(false, true)) {
              return; // no thrash: a directed re-anchor is already in flight
            }
            reanchorSpawns.incrementAndGet();
            Thread t =
                Thread.ofVirtual()
                    .start(
                        () -> {
                          try {
                            FollowSession.followOnce(
                                "localhost",
                                leaderPort,
                                new FollowDial(MAGIC, 5_000, 0x5357, false),
                                follower,
                                FollowPolicy.swarm(HOT_WINDOW_BLOCKS),
                                null,
                                running::get,
                                tip ->
                                    gossip.observe(
                                        "localhost", tip.blockNo(), tip.point(), clock.get()));
                          } catch (RuntimeException dropped) {
                            // retry on the next poll
                          } finally {
                            inFlight.set(false);
                          }
                        });
            followThreads.add(t);
          };

      SwarmBackhaulWatchdog watchdog =
          new SwarmBackhaulWatchdog(
              () -> follower.tip().blockNo(),
              gossip,
              LAG_MARGIN,
              STALL_DEADLINE_NANOS,
              1_000L,
              reanchor,
              running::get,
              clock::get);

      // (b) EXTEND-ONLY watcher: the served tip must be monotone non-decreasing throughout the
      // recovery — a rollbackTo(ORIGIN) wipe (the #33 cascade) would momentarily drop it to 0/-1.
      AtomicLong minTipSeen = new AtomicLong(Long.MAX_VALUE);
      Thread tipWatcher =
          Thread.ofVirtual()
              .start(
                  () -> {
                    while (running.get()) {
                      long b = follower.tip().blockNo();
                      minTipSeen.updateAndGet(m -> Math.min(m, b));
                      try {
                        Thread.sleep(3);
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                      }
                    }
                  });

      try {
        // First poll seeds the wall-clock freeze baseline (never an immediate reap): no re-anchor.
        watchdog.tickOnce();
        assertEquals(0, reanchorSpawns.get(), "the first sample only seeds the freeze baseline");

        // The tip stays frozen; advance the clock past the deadline → maybe-stale → directed
        // re-anchor to the leader (frozen at 105 while the fleet-max is 205 — the live shape).
        clock.set(STALL_DEADLINE_NANOS + 1L);
        watchdog.tickOnce();
        assertEquals(1, reanchorSpawns.get(), "wall-clock staleness drove ONE directed re-anchor");

        // The re-anchor connects + primes at the leader tip and parks. The window MUST NOT be wiped
        // while re-anchoring (the #33 invariant): the stale tail is intact at our tip until a block
        // past the re-anchor point actually arrives.
        await(() -> leaderRelay.activeConnections() >= 1, 10_000);
        Thread.sleep(500);
        assertEquals(
            6, follower.headerCount(), "the tail is intact while parked at the leading tip");
        assertEquals(
            105, follower.tip().blockNo(), "no forward block yet — still at the stale tip");

        // The leader forges past the point we re-anchored at.
        assertTrue(leader.addBlock(stored(leaderChain.get(6))), "leader forges 206");
        assertTrue(leader.addBlock(stored(leaderChain.get(7))), "leader forges 207");

        // (a) the laggard jumps forward to the leader and catches up — it recovers on its own.
        await(() -> follower.tip().blockNo() >= 206, 25_000);
        assertTrue(follower.tip().blockNo() >= 206, "the frozen follower converged to the leader");
        assertTrue(follower.headerCount() > 0, "the window is never emptied (no #33 cascade)");
        assertTrue(
            follower.findIntersect(List.of(staleTailTip.point())).isEmpty(),
            "the stale tail below the re-anchor gap is dropped");

        // (b) throughout the recovery the served tip never regressed (extend-only, never wiped).
        assertTrue(
            minTipSeen.get() >= 105,
            "the served tip is extend-only — never rolled to origin (min seen="
                + minTipSeen.get()
                + ")");

        // (d) idempotent under a reconnect: caught up (local >= fleet-max within margin), so a
        // further staleness poll — even with the clock far past the deadline — does NOT re-anchor.
        clock.set(1_000_000L);
        assertTrue(
            watchdog.stalledLeader(clock.get()).isEmpty(),
            "caught up to the leader ⇒ not stale (advance reset the freeze timer)");
        // And even if it were to freeze again at the caught-up tip, being within the margin of the
        // fleet-max means no directed re-anchor fires (no thrash).
        clock.addAndGet(10_000_000L);
        assertTrue(
            watchdog.stalledLeader(clock.get()).isEmpty(),
            "frozen but within the margin of the fleet-max ⇒ no thrash re-anchor");
        assertEquals(1, reanchorSpawns.get(), "exactly one directed re-anchor across the recovery");
      } finally {
        running.set(false);
        tipWatcher.interrupt();
        tipWatcher.join(3_000);
        for (Thread t : followThreads) {
          t.interrupt();
          t.join(3_000);
        }
      }
    }
  }
}
