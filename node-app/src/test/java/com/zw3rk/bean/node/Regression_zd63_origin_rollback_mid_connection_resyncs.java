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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD63: a mid-connection {@code RollBackward} to ORIGIN is declined by the chain store ({@link
 * NodeFollower#rollBackTo} returns false for it), and the fail-closed "resyncing" throw was
 * suppressed for ORIGIN, so the follow did nothing at all: no ledger rewind, no header rewind, no
 * reconnect, and the origin-era blocks that followed could not extend the tip until the stall
 * watchdog fired. {@link NodeFollower#rollbackRefused} now ends the connection for every declined
 * rollback, ORIGIN included, except on an empty store where the rollback is already satisfied.
 */
final class Regression_zd63_origin_rollback_mid_connection_resyncs {

  private static final Point SOME = Point.at(100L, new byte[32]);

  @Test
  void aDeclinedRollbackToOriginOnANonEmptyStoreResyncs() {
    assertTrue(NodeFollower.rollbackRefused(false, Point.ORIGIN, false));
  }

  @Test
  void aDeclinedRollbackToARealPointStillResyncs() {
    assertTrue(NodeFollower.rollbackRefused(false, SOME, false));
    assertTrue(NodeFollower.rollbackRefused(false, SOME, true));
  }

  @Test
  void aRollbackThatHappenedNeverResyncs() {
    assertFalse(NodeFollower.rollbackRefused(true, SOME, false));
  }

  @Test
  void originOnAnEmptyStoreIsAlreadySatisfied() {
    assertFalse(NodeFollower.rollbackRefused(false, Point.ORIGIN, true));
  }

  @Test
  void theStoreDeclinesOriginSoTheDecisionIsLiveForIt(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      db.addBlock(
          new ChainDb.Block(
              1, 100L, new byte[] {1}, new byte[0], new byte[] {1}, new byte[] {2}));
      boolean rolled = NodeFollower.rollBackTo(db, Point.ORIGIN);

      assertFalse(rolled, "the store declines a rollback below its whole chain");
      assertEquals(
          true,
          NodeFollower.rollbackRefused(rolled, Point.ORIGIN, db.tip().isEmpty()),
          "and with a block stored that must end the connection");
    }
  }
}
