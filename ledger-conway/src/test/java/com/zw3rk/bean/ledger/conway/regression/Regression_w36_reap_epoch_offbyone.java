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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRetirement;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Finding 1, test 6 — <b>the sharpest edge of the change</b>: the two epoch arguments that move
 * with the reorder.
 *
 * <p>{@code StakeSnapshots.rotate} is what increments {@code currentEpoch}. Conway's order runs
 * POOLREAP and the deposit expiry AFTER the rotate, so "the epoch being entered" reads straight off
 * {@code currentEpoch()} and "the epoch that just completed" is {@code currentEpoch() - 1}.
 * Dijkstra's order runs both BEFORE the rotate, where the same two quantities are {@code
 * currentEpoch() + 1} and {@code currentEpoch()}. Move the calls and keep the arguments and every
 * pool is reaped, and every deposit returned, at the wrong boundary — network-wide, silently, and
 * in the leader-election denominator. That is a WORSE σ error than the one the reorder fixes.
 *
 * <p>The invariant this file pins is therefore not "w36 differs from w35" but the opposite for this
 * one property: <b>both generations act at the same boundary</b>. Only the position relative to the
 * freeze differs, and tests 1-4 pin that.
 *
 * <p>Upstream anchors: {@code Shelley/Rules/PoolReap.hs:132-224} is handed {@code eNo}, the epoch
 * being entered, at {@code Dijkstra/Rules/Epoch.hs:169} exactly as at {@code
 * Conway/Rules/Epoch.hs:292}; the expiry test is {@code gasExpiresAfter < reCurrentEpoch} ({@code
 * Conway/Rules/Ratify.hs:357}) against the COMPLETED epoch (BEAN-AR2-20260818-10), the arithmetic
 * {@code Regression_led6_unregistered_reward_to_treasury} already pins for Conway.
 */
final class Regression_w36_reap_epoch_offbyone {

  private static final long SEED_EPOCH = 300L;
  private static final byte[] EARLY = filled(28, 0x71); // retires entering SEED_EPOCH + 1
  private static final byte[] LATE = filled(28, 0x72); // retires entering SEED_EPOCH + 2
  private static final String EARLY_HEX = HexFormat.of().formatHex(EARLY);
  private static final String LATE_HEX = HexFormat.of().formatHex(LATE);

  private static final long GOV_EPOCH_0 = 100L;
  private static final long DEPOSIT = 1_000L;
  private static final Governance.GovActionId ID = new Governance.GovActionId(filled(32, 0x01), 0);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static byte[] rewardAccount(int stakeByte) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    Arrays.fill(a, 1, 29, (byte) stakeByte);
    return a;
  }

  private static PoolParameters pp(int rewardAcctByte) {
    return new PoolParameters(
        1_000L, 340L, Ratio.of(1, 50), key(rewardAcctByte), List.of(key(0x77)));
  }

  /** Two pools, retiring one boundary apart, under {@code prototype}. */
  private static LedgerState pools(LeiosPrototype prototype) {
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(prototype);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new PoolRegistration(EARLY, filled(32, 0x7A), pp(0x91)),
                new PoolRegistration(LATE, filled(32, 0x7B), pp(0x92))),
            List.of()));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, SEED_EPOCH);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new PoolRetirement(EARLY, SEED_EPOCH + 1),
                new PoolRetirement(LATE, SEED_EPOCH + 2))));
    return s;
  }

  /** One registered credential and one tracked deposit expiring after {@link #GOV_EPOCH_0}. */
  private static LedgerState deposits(LeiosPrototype prototype) {
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(prototype);
    s.applyStakeCerts(
        new TxStakeCerts(List.of(), List.of(key(0x11)), List.of(), List.of(), List.of()));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, GOV_EPOCH_0);
    s.seedProposalDeposits(
        Map.of(
            ID,
            new Governance.ProposalProcedure(
                DEPOSIT, rewardAccount(0x11), new Governance.GovAction.InfoAction())),
        Map.of(ID, GOV_EPOCH_0));
    return s;
  }

  /**
   * POOLREAP, pre-rotate: the entered epoch is {@code currentEpoch() + 1}. A pool whose retirement
   * epoch EXACTLY matches the epoch being entered is reaped at that boundary; one epoch further out
   * is not. Keeping the post-rotate argument here would reap both one boundary late.
   */
  @Test
  void aW36ReapsExactlyThePoolRetiringIntoTheEnteredEpoch() {
    LedgerState s = pools(LeiosPrototype.W42);

    s.tickEpoch(); // 300 -> 301

    assertEquals(SEED_EPOCH + 1, s.currentEpoch());
    assertFalse(
        s.isPoolRegistered(EARLY_HEX),
        "retiring == the entered epoch is an exact match: reapRetiredPools must have been handed"
            + " currentEpoch() + 1 pre-rotate, not currentEpoch()");
    assertTrue(
        s.isPoolRegistered(LATE_HEX), "a pool retiring one epoch later must NOT be reaped early");

    s.tickEpoch(); // 301 -> 302
    assertFalse(s.isPoolRegistered(LATE_HEX), "and it is reaped at its own boundary");
  }

  /** The Conway arm reaps at the SAME boundary — only the freeze moved, not the schedule. */
  @Test
  void bothGenerationsReapAtTheSameBoundary() {
    LedgerState w35 = pools(LeiosPrototype.NONE);
    LedgerState w36 = pools(LeiosPrototype.W42);

    w35.tickEpoch();
    w36.tickEpoch();

    assertEquals(
        w35.isPoolRegistered(EARLY_HEX),
        w36.isPoolRegistered(EARLY_HEX),
        "the reorder must not change WHICH boundary reaps a pool");
    assertEquals(
        w35.isPoolRegistered(LATE_HEX),
        w36.isPoolRegistered(LATE_HEX),
        "nor bring a later retirement forward");
    assertFalse(w35.isPoolRegistered(EARLY_HEX), "both reaped the due pool");
  }

  /**
   * The expiry pass, pre-rotate: the COMPLETED epoch is {@code currentEpoch()}. With {@code
   * expiresAfter == 100} the deposit is still locked at the boundary entering 101 (completed 100,
   * not {@code > 100}) and returns at the boundary entering 102. Keeping the post-rotate {@code
   * currentEpoch() - 1} here would hold it one boundary too long; passing the ENTERED epoch would
   * release it one boundary early.
   */
  @Test
  void aW36ExpiresAgainstTheCompletedEpochPreRotate() {
    LedgerState s = deposits(LeiosPrototype.W42);

    s.tickEpoch(); // enter 101 — completed 100, not > 100
    assertEquals(
        0L,
        s.rewardBalanceOf(key(0x11)),
        "not returned one boundary early — the test is gasExpiresAfter < reCurrentEpoch, and"
            + " reCurrentEpoch lags the entered epoch by one");
    assertTrue(s.proposalDeposits().containsKey(ID), "still tracked");

    s.tickEpoch(); // enter 102 — completed 101 > 100
    assertEquals(
        DEPOSIT,
        s.rewardBalanceOf(key(0x11)),
        "returned at expiresAfter + 2, exactly as under Conway — only its position relative to"
            + " the freeze moved");
    assertFalse(s.proposalDeposits().containsKey(ID), "and untracked");
  }

  /** The Conway arm returns at the SAME boundary. */
  @Test
  void bothGenerationsReturnAnExpiredDepositAtTheSameBoundary() {
    LedgerState w35 = deposits(LeiosPrototype.NONE);
    LedgerState w36 = deposits(LeiosPrototype.W42);

    w35.tickEpoch();
    w36.tickEpoch();
    assertEquals(
        w35.rewardBalanceOf(key(0x11)),
        w36.rewardBalanceOf(key(0x11)),
        "neither returns at expiresAfter + 1");

    w35.tickEpoch();
    w36.tickEpoch();
    assertEquals(
        w35.rewardBalanceOf(key(0x11)),
        w36.rewardBalanceOf(key(0x11)),
        "both return at expiresAfter + 2");
    assertEquals(DEPOSIT, w36.rewardBalanceOf(key(0x11)), "and it really was returned");
  }
}
