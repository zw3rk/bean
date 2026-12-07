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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import org.junit.jupiter.api.Test;

/**
 * CN2 — a Conway-tagged block after a Dijkstra block on the same chain is {@code
 * HardForkLedgerErrorWrongEra} upstream ({@code ouroboros-consensus
 * Ouroboros/Consensus/HardFork/Combinator/Ledger.hs:254}); bean folded it. The refusal is gated by
 * {@link WrongEraGuard} (default off: admit and count).
 */
final class Regression_cn2_wrong_era_block_refused_behind_gate {

  private static LedgerPoint point(long slot) {
    byte[] hash = new byte[32];
    hash[0] = (byte) slot;
    return new LedgerPoint(slot, hash);
  }

  private static GovernanceTracker tracker(boolean enforce) {
    GovernanceTracker t = new GovernanceTracker(GovState.EMPTY, VoteDelegationState.EMPTY, 16);
    t.setWrongEraGuard(new WrongEraGuard(enforce));
    return t;
  }

  @Test
  void conwayThenDijkstraCrossingStillFolds() {
    // (+) the legitimate crossing, gate on: Conway, Conway, Dijkstra, Dijkstra.
    GovernanceTracker t = tracker(true);
    assertDoesNotThrow(
        () -> {
          t.applyBlock(point(10), block(BlockView.CONWAY_BLOCK));
          t.applyBlock(point(20), block(BlockView.CONWAY_BLOCK));
          t.applyBlock(point(30), block(BlockView.DIJKSTRA_BLOCK));
          t.applyBlock(point(40), block(BlockView.DIJKSTRA_BLOCK));
        });
    assertEquals(0, t.wrongEraGuard().disagreements());
    assertEquals(BlockView.DIJKSTRA_BLOCK, t.wrongEraGuard().floor());
  }

  @Test
  void gateOnRefusesAStaleConwayBlockAndLeavesTheCheckpoint() {
    // (−) gate on: refused, state unchanged, counted.
    GovernanceTracker t = tracker(true);
    t.applyBlock(point(10), block(BlockView.CONWAY_BLOCK));
    t.applyBlock(point(20), block(BlockView.DIJKSTRA_BLOCK));
    assertThrows(
        WrongEraGuard.WrongEraException.class,
        () -> t.applyBlock(point(30), block(BlockView.CONWAY_BLOCK)));
    assertEquals(point(20).slot(), t.currentPoint().slot());
    assertEquals(1, t.wrongEraGuard().disagreements());
    // the chain continues with a Dijkstra block at the same slot
    assertDoesNotThrow(() -> t.applyBlock(point(30), block(BlockView.DIJKSTRA_BLOCK)));
  }

  @Test
  void gateOffAdmitsAndCounts() {
    // regression (CN2): default off keeps today's behaviour and counts the disagreement.
    GovernanceTracker t = tracker(false);
    t.applyBlock(point(20), block(BlockView.DIJKSTRA_BLOCK));
    assertDoesNotThrow(() -> t.applyBlock(point(30), block(BlockView.CONWAY_BLOCK)));
    assertEquals(30, t.currentPoint().slot());
    assertEquals(1, t.wrongEraGuard().disagreements());
    assertEquals(BlockView.DIJKSTRA_BLOCK, t.wrongEraGuard().floor(), "the floor never drops");
  }

  @Test
  void aRollbackBeforeTheDijkstraBlockLowersTheFloor() {
    // (+) a reorg onto a Conway branch is legitimate: rollback restores the floor.
    GovernanceTracker t = tracker(true);
    t.applyBlock(point(10), block(BlockView.CONWAY_BLOCK));
    t.applyBlock(point(20), block(BlockView.DIJKSTRA_BLOCK));
    t.rollbackTo(point(10));
    assertEquals(BlockView.CONWAY_BLOCK, t.wrongEraGuard().floor());
    assertDoesNotThrow(() -> t.applyBlock(point(25), block(BlockView.CONWAY_BLOCK)));
  }

  /** {@code [arm, [header, bodies, witness sets, aux, invalid]]} (+ two nil Leios segments). */
  private static byte[] block(int arm) {
    boolean dijkstra = arm == BlockView.DIJKSTRA_BLOCK;
    CborWriter b =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(arm)
            .writeArrayHeader(dijkstra ? 7 : 5)
            .writeEncoded(header())
            .writeArrayHeader(0)
            .writeArrayHeader(0)
            .writeMapHeader(0)
            .writeArrayHeader(0);
    if (dijkstra) {
      b.writeNull().writeNull();
    }
    return b.toByteArray();
  }

  private static byte[] header() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }
}
