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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Senior-review P0 #4 (#6379): a block crossing an EMPTY epoch ({@code E-1 -> E -> E+1}) ticks
 * twice; {@code LedgerState.lastReapedPoolIds()} holds only the LAST tick's reap, so the boundary
 * wiring reading it after the advance would lose a pool retired in {@code E}. The tracker
 * accumulates the reap across every tick of one {@code advanceEpochTo}.
 */
final class Regression_w51a_multi_epoch_jump_keeps_reaped_pools {

  private static final long EPOCH_LENGTH = 21_600L;
  private static final byte[] DYING = filled(28, 0xE1);
  private static final String DYING_HEX = HexFormat.of().formatHex(DYING);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  /** A W51A ledger at epoch 300 with DYING registered and retiring entering 301. */
  private static LedgerState state() {
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(LeiosPrototype.W51A);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(key(0xA1)),
            List.of(),
            List.of(
                new PoolRegistration(
                    DYING,
                    filled(32, 0xEB),
                    new PoolParameters(
                        1_000L, 340L, Ratio.of(1, 50), key(0x96), List.of(key(0x77))))),
            List.of()));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 300L);
    s.seedPendingRetirements(Map.of(DYING_HEX, 301L));
    return s;
  }

  @Test
  void aMultiEpochJumpAccumulatesTheReapAcrossEveryTick() {
    LedgerState state = state();
    LedgerStateTracker tracker =
        new LedgerStateTracker(state, EpochSchedule.fromGenesis(EPOCH_LENGTH));

    // One block frame crossing E=301 (reaps DYING) and the empty E+1=302 (reaps nothing).
    tracker.advanceEpochTo(302L * EPOCH_LENGTH);

    assertEquals(302L, state.currentEpoch());
    assertFalse(state.isPoolRegistered(DYING_HEX), "POOLREAP reaped the pool entering 301");
    assertTrue(
        state.lastReapedPoolIds().isEmpty(),
        "the ledger itself holds only the last tick's (empty) reap — the overwrite this pins");
    assertEquals(
        java.util.Set.of(DYING_HEX),
        tracker.reapedPoolIdsAtLastBoundary(),
        "the tracker accumulated {P} across both ticks, so P's votes are still pruned");
  }

  @Test
  void aSingleEpochCrossingReportsThatEpochsReap() {
    LedgerState state = state();
    LedgerStateTracker tracker =
        new LedgerStateTracker(state, EpochSchedule.fromGenesis(EPOCH_LENGTH));

    tracker.advanceEpochTo(301L * EPOCH_LENGTH);

    assertEquals(java.util.Set.of(DYING_HEX), tracker.reapedPoolIdsAtLastBoundary());
    assertEquals(java.util.Set.of(DYING_HEX), state.lastReapedPoolIds());
  }

  /**
   * Senior-review P1 #3 (#6379): {@code tickedView} dry-runs the boundary transition (into an
   * epoch that reaps nothing) and undoes it; the dry run must not clobber the real advance's
   * reaped set.
   */
  @Test
  void aDryRunTickedViewDoesNotClobberTheReapedSet() {
    LedgerState state = state();
    LedgerStateTracker tracker =
        new LedgerStateTracker(state, EpochSchedule.fromGenesis(EPOCH_LENGTH));

    tracker.advanceEpochTo(301L * EPOCH_LENGTH);
    assertEquals(java.util.Set.of(DYING_HEX), tracker.reapedPoolIdsAtLastBoundary());

    assertTrue(
        tracker
            .tickedView(
                new TickedLedgerView.Request(
                    302L * EPOCH_LENGTH, true, List.of(), List.of(), List.of(), List.of()))
            .isPresent(),
        "the dry run crosses into epoch 302");
    assertEquals(301L, state.currentEpoch(), "the dry run was undone");
    assertEquals(
        java.util.Set.of(DYING_HEX),
        tracker.reapedPoolIdsAtLastBoundary(),
        "the dry run's empty reap must not clobber the real advance's set");
  }
}
