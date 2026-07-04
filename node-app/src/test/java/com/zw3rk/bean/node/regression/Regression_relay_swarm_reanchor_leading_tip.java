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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.follow.FollowPolicy;
import com.zw3rk.bean.node.follow.N2nFollowEngine;
import com.zw3rk.bean.node.relay.RelayChainFixtures;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import com.zw3rk.bean.node.relay.WindowedChainReader;
import com.zw3rk.bean.storage.ChainDb;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (fix S — swarm re-anchor-to-leading-tip): a swarm follower that has drifted STRICTLY
 * BELOW every sibling's retained window must be able to catch up to the fleet's leading tip instead
 * of freezing forever.
 *
 * <p><b>The wedge.</b> The swarm follow is (correctly, per the #33 anti-cascade fix) EXTEND-ONLY:
 * on a sibling's {@code IntersectNotFound} into a non-empty <em>shared</em> window it SKIPs the
 * peer rather than {@code rollbackTo(ORIGIN)}-wiping the producer-filled chain (which cascaded a
 * fleet-wide {@code relayTipSlot=-1}). But a follower that fell below the sibling's window floor
 * shares no resume point with it, so extend-only alone leaves it frozen at a stale tip while the
 * leader advances away from it.
 *
 * <p><b>Fix S.</b> When the sibling's advertised tip block-number is <em>strictly greater</em> than
 * our window's tip block-number, the follower re-anchors FORWARD at the sibling's tip and rolls
 * forward, dropping the stale tail below the jumped gap so the advertised window stays contiguous.
 * Because the window is never emptied and never rolled to ORIGIN, this cannot re-open the #33
 * cascade; because it only ever advances the tip toward a higher <em>trusted</em> sibling, it does
 * not adopt an arbitrary lower / forked chain (#52).
 *
 * <p>These cases drive the real production {@link N2nFollowEngine#run} pipeline under the swarm
 * policy ({@code sharedWindow=true}) against a {@link RelayServer} sibling — no mocks.
 */
final class Regression_relay_swarm_reanchor_leading_tip {

  private static final long MAGIC = 2L; // Preview

  /** The swarm follow's #32 hot-window depth (mirrors {@code RelaySwarm.HOT_WINDOW_BLOCKS}). */
  private static final int HOT_WINDOW_BLOCKS = 600;

  /** A 32-byte non-empty prev_hash so the fixture chains are NOT genesis-rooted. */
  private static byte[] prevRoot(int b) {
    byte[] p = new byte[32];
    Arrays.fill(p, (byte) b);
    return p;
  }

  /**
   * Build a stored block from a fixture's public accessors ({@code Blk.stored()} is not public).
   */
  private static ChainDb.Block stored(Blk b) {
    return new ChainDb.Block(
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

  /**
   * A SWARM follow pass ({@code sharedWindow=true} via {@link FollowPolicy#swarm}) against {@code
   * siblingPort} into {@code window}, on a background virtual thread, ending when {@code running}
   * goes false or the sibling closes. Swallows the disconnect so teardown is quiet.
   */
  private static Thread followSharedInBackground(
      int siblingPort, WindowedChainReader window, BooleanSupplier running) {
    return Thread.ofVirtual()
        .name("test-swarm-follow")
        .start(
            () -> {
              while (running.getAsBoolean()) {
                try (Mux mux = Mux.connectTcp("localhost", siblingPort, 5_000)) {
                  if (!(HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC)
                      instanceof HandshakeResult.Accepted)) {
                    return;
                  }
                  N2nFollowEngine.run(
                      new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC)),
                      new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH)),
                      window,
                      FollowPolicy.swarm(HOT_WINDOW_BLOCKS),
                      running);
                } catch (RuntimeException reconnect) {
                  // sibling closed / running went false — the reconnect loop re-checks `running`
                }
              }
            });
  }

  /** One foreground SWARM follow pass — used for the SKIP cases that return promptly. */
  private static void followSharedOnce(int siblingPort, WindowedChainReader window) {
    try (Mux mux = Mux.connectTcp("localhost", siblingPort, 5_000)) {
      assertTrue(
          HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC)
              instanceof HandshakeResult.Accepted);
      N2nFollowEngine.run(
          new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC)),
          new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH)),
          window,
          FollowPolicy.swarm(HOT_WINDOW_BLOCKS),
          () -> true);
    }
  }

  // ---- (a) a follower BELOW an ahead sibling CONVERGES forward, dropping the stale tail --------

  @Test
  @Timeout(60)
  void aBehindFollowerReanchorsForwardToTheLeadingTipDroppingTheStaleTail() throws Exception {
    // The follower's producer-filled shared window: [100..105], tip 105.
    List<Blk> tailChain = RelayChainFixtures.chainFrom(100, 6, prevRoot(0xAB), 5_000);
    WindowedChainReader follower = windowOf(tailChain);
    assertEquals(105, follower.tip().blockNo());
    Blk staleTailTip = tailChain.get(tailChain.size() - 1); // block 105 — below the jump gap

    // The fleet's leader on a chain the follower has drifted BELOW: it retains only [200..205] now
    // (the follower shares no resume point with it), and it will forge [206, 207] while the
    // follower
    // is parked at its tip.
    List<Blk> leaderChain = RelayChainFixtures.chainFrom(200, 8, prevRoot(0xCD), 9_000); // 200..207
    WindowedChainReader leader = windowOf(leaderChain.subList(0, 6)); // 200..205
    assertEquals(205, leader.tip().blockNo());

    AtomicBoolean running = new AtomicBoolean(true);
    Thread followThread = null;
    try (RelayServer sibling = new RelayServer(0, MAGIC, leader)) {
      sibling.start();
      followThread = followSharedInBackground(sibling.port(), follower, running::get);

      // Let the follower dial, find no intersection, re-anchor at the leader's tip (205), and park.
      await(() -> sibling.activeConnections() >= 1, 10_000);
      Thread.sleep(500);
      // The window must NOT have been wiped while re-anchoring (the #33 invariant).
      assertEquals(6, follower.headerCount(), "the tail is intact while parked at the leading tip");
      assertEquals(105, follower.tip().blockNo(), "no forward block yet — still at our stale tip");

      // The leader now forges past the point we re-anchored at.
      assertTrue(leader.addBlock(stored(leaderChain.get(6))), "leader forges 206");
      assertTrue(leader.addBlock(stored(leaderChain.get(7))), "leader forges 207");

      // Fix S/FAD-03: the follower jumps forward to the leader, dropping its stale [100..105] tail
      // so no retained cursor sits below an unreachable gap.
      await(() -> follower.tip().blockNo() >= 206, 25_000);

      assertTrue(follower.tip().blockNo() >= 206, "the follower converged forward to the leader");
      assertTrue(follower.headerCount() > 0, "the window is never emptied (no #33 cascade)");
      assertTrue(
          follower.findIntersect(List.of(staleTailTip.point())).isEmpty(),
          "the stale tail below the re-anchor gap is dropped");
    } finally {
      running.set(false);
      if (followThread != null) {
        followThread.interrupt();
        followThread.join(3_000);
      }
    }
  }

  // ---- (b) an EQUAL or LOWER sibling tip is ignored — #33 stays closed --------------------------

  @Test
  @Timeout(60)
  void anEqualOrLowerSiblingTipIsSkippedWithoutReanchorOrWipe() throws Exception {
    List<Blk> tailChain = RelayChainFixtures.chainFrom(100, 6, prevRoot(0xAB), 5_000);

    // A LOWER, non-overlapping sibling (a different chain, tip block 45 < our 105).
    WindowedChainReader lowerSibling =
        windowOf(RelayChainFixtures.chainFrom(40, 6, prevRoot(0x11), 2_000));
    assertEquals(45, lowerSibling.tip().blockNo());
    try (RelayServer sibling = new RelayServer(0, MAGIC, lowerSibling)) {
      sibling.start();
      WindowedChainReader follower = windowOf(tailChain);
      followSharedOnce(sibling.port(), follower); // IntersectNotFound(tip=45) => prompt SKIP
      assertEquals(6, follower.headerCount(), "a lower sibling never drives a re-anchor");
      assertEquals(105, follower.tip().blockNo(), "the window is untouched");
    }

    // An EQUAL, non-overlapping sibling (a different chain at the SAME block numbers, tip block
    // 105).
    WindowedChainReader equalSibling =
        windowOf(RelayChainFixtures.chainFrom(100, 6, prevRoot(0x22), 7_000));
    assertEquals(105, equalSibling.tip().blockNo());
    // It shares NO resume point with our chain (different hashes), so it answers IntersectNotFound.
    assertTrue(
        hasNoOverlap(tailChain, equalSibling), "the equal sibling is genuinely a different chain");
    try (RelayServer sibling = new RelayServer(0, MAGIC, equalSibling)) {
      sibling.start();
      WindowedChainReader follower = windowOf(tailChain);
      followSharedOnce(sibling.port(), follower); // IntersectNotFound(tip=105==105) => prompt SKIP
      assertEquals(6, follower.headerCount(), "an EQUAL sibling tip never drives a re-anchor");
      assertEquals(105, follower.tip().blockNo(), "untouched (strictly-higher only)");
    }
  }

  private static boolean hasNoOverlap(List<Blk> tailChain, WindowedChainReader sibling) {
    for (Blk b : tailChain) {
      if (sibling.findIntersect(List.of(b.point())).isPresent()) {
        return false;
      }
    }
    return true;
  }

  // ---- (c) the EMPTY-window follower path is unchanged ------------------------------------------

  @Test
  @Timeout(60)
  void anEmptyWindowFollowerPathIsUnchanged() throws Exception {
    // A static ahead sibling; the empty-window follower re-anchors at its tip and PARKS (the
    // pre-existing empty-window / sole-upstream behaviour — fix S's strictly-higher re-anchor is
    // gated on headerCount > 0, so it never applies to an empty window). With a static sibling
    // nothing rolls forward, so the window STAYS EMPTY — exactly as before fix S.
    WindowedChainReader leader =
        windowOf(RelayChainFixtures.chainFrom(200, 6, prevRoot(0xCD), 9_000));
    AtomicBoolean running = new AtomicBoolean(true);
    Thread followThread = null;
    try (RelayServer sibling = new RelayServer(0, MAGIC, leader)) {
      sibling.start();
      WindowedChainReader empty = new WindowedChainReader(1000, 1000);
      assertEquals(0, empty.headerCount());
      followThread = followSharedInBackground(sibling.port(), empty, running::get);

      await(() -> sibling.activeConnections() >= 1, 10_000);
      Thread.sleep(500);
      assertEquals(0, empty.headerCount(), "the empty-window path re-anchors and parks, unchanged");
      assertFalse(empty.holdsGenesis(), "still no chain");
    } finally {
      running.set(false);
      if (followThread != null) {
        followThread.interrupt();
        followThread.join(3_000);
      }
    }
  }
}
