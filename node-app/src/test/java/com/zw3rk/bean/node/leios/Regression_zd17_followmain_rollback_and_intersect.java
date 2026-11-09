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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD17: {@code LeiosFollowMain} logged a ChainSync {@code RollBackward} and ignored it, so after a
 * relay fork switch every later ranking block failed to link and the follower stalled, across
 * restarts too. ZD181: the fallback {@code findIntersect} result was discarded, so a relay that
 * could not serve the tip it had just reported left chain-sync anchored at ORIGIN.
 */
final class Regression_zd17_followmain_rollback_and_intersect {

  private static byte[] hash(int n, int variant) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) variant;
    return h;
  }

  /** Main-branch block {@code n} (variant 0), linking to main block {@code n - 1}. */
  private static ChainDb.Block block(int n) {
    byte[] prev = n == 0 ? new byte[0] : hash(n - 1, 0);
    return new ChainDb.Block(
        n, 100L * n, hash(n, 0), prev, new byte[] {(byte) n}, new byte[] {(byte) (n + 50)});
  }

  /** Blocks 0..3 on the main branch. */
  private static ChainDb mainChain(Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 10);
    for (int n = 0; n <= 3; n++) {
      assertTrue(db.addBlock(block(n)));
    }
    return db;
  }

  /** (+) the rollback truncates the chain, so a block on the relay's new fork links again. */
  @Test
  void aRollBackwardMakesTheForkLink(@TempDir Path dir) {
    ChainDb db = mainChain(dir);
    ChainDb.Block fork =
        new ChainDb.Block(2, 200L, hash(2, 9), hash(1, 0), new byte[] {2, 9}, new byte[] {7});
    assertFalse(db.addBlock(fork), "without the rollback the fork does not link");

    LeiosFollowMain.applyRollback(db, Point.at(100L, hash(1, 0)));

    assertArrayEquals(hash(1, 0), db.tip().orElseThrow().hash());
    assertTrue(db.addBlock(fork), "after the rollback the relay's new fork links");
  }

  /** (+) a rollback to our own tip changes nothing. */
  @Test
  void aRollbackToTheTipIsANoOp(@TempDir Path dir) {
    ChainDb db = mainChain(dir);
    LeiosFollowMain.applyRollback(db, Point.at(300L, hash(3, 0)));
    assertArrayEquals(hash(3, 0), db.tip().orElseThrow().hash());
  }

  /** (-) a target we do not hold is not ignored: the session ends so it can re-intersect. */
  @Test
  void anUnknownRollbackTargetEndsTheSession(@TempDir Path dir) {
    ChainDb db = mainChain(dir);
    assertThrows(
        ProtocolException.class,
        () -> LeiosFollowMain.applyRollback(db, Point.at(150L, hash(1, 5))));
    assertArrayEquals(hash(3, 0), db.tip().orElseThrow().hash(), "the stored chain is untouched");
  }

  private static final Tip RELAY_TIP = new Tip(Point.at(900L, hash(9, 0)), 9);

  /** (+) our stored tip is kept when the relay still knows it. */
  @Test
  void aKnownResumePointIsKept() {
    Point resume = Point.at(300L, hash(3, 0));
    Point start =
        LeiosFollowMain.establishStart(
            pts -> new ChainSyncMessage.IntersectFound(pts.get(0), RELAY_TIP), resume, RELAY_TIP);
    assertEquals(resume, start);
  }

  /** (+) a cold start (or pruned tip) anchors at the relay's tip once the relay confirms it. */
  @Test
  void aColdStartAnchorsAtTheRelayTip() {
    Point start =
        LeiosFollowMain.establishStart(
            pts ->
                pts.get(0).equals(RELAY_TIP.point())
                    ? new ChainSyncMessage.IntersectFound(pts.get(0), RELAY_TIP)
                    : new ChainSyncMessage.IntersectNotFound(RELAY_TIP),
            Point.at(300L, hash(3, 0)),
            RELAY_TIP);
    assertEquals(RELAY_TIP.point(), start);
  }

  /** (-) a relay that cannot serve its own reported tip is an error, not a replay from genesis. */
  @Test
  void anUnservableRelayTipIsRefused() {
    assertThrows(
        ProtocolException.class,
        () ->
            LeiosFollowMain.establishStart(
                pts -> new ChainSyncMessage.IntersectNotFound(RELAY_TIP), null, RELAY_TIP));
  }
}
