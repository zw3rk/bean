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
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * Regression (task&nbsp;#76): the monotone per-pool <em>lifetime rewards</em> accumulator the
 * projection keeps alongside the lifetime-block accumulator (#22) must roll back in lock-step with
 * the ledger, exactly like {@code Regression_task2122_AccountingAggregateRollback} pins the blocks
 * accumulator. At each epoch boundary in reward-evolution mode it adds the reward update's per-pool
 * breakdown ({@link com.zw3rk.bean.ledger.conway.RewardsCalculator.Result#poolRewards()}); a
 * reorg that reverts the boundary must subtract the same contribution back out, and a re-crossing
 * must recompute it — never leave the lifetime total permanently inflated. A σ-rotation-mode
 * projection (no reward update) leaves it {@code 0}.
 */
final class Regression_76_LifetimePoolRewardsRollback {

  private static final HexFormat HEX = HexFormat.of();
  private static final long EPOCH = 100;
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final LongUnaryOperator EPOCH_OF = slot -> slot / EPOCH;

  private static final byte[] POOL_A = filled(28, 0xAA);
  private static final String POOL_A_HEX = HEX.formatHex(POOL_A);
  private static final Credential DELEGATOR = key(0x11);
  private static final Credential REWARD_ACCT = key(0x99);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static IngestBlock block(long slot, int hashByte, long blockNo) {
    return new IngestBlock(new IndexPoint(slot, filled(32, hashByte)), blockNo, List.of(), 9, 0);
  }

  /**
   * A reward-evolution seed (mirrors {@code
   * LedgerAccountingProjectionHistoryTest.rewardEvolutionModeRetainsThePerCredentialRewardDeltas}):
   * the boundary credits a member reward to the delegator and a leader reward to the pool's
   * account.
   */
  private static LedgerState rewardEvolutionLedger() {
    LedgerState ls = new LedgerState();
    StakeSnapshot go =
        new StakeSnapshot(
            Map.of(DELEGATOR, 1_000_000_000_000L), Map.of(DELEGATOR, POOL_A)); // A's go stake
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, go, 300L);
    ls.seedPots(new Pots(0L, 10_000_000_000_000L, 1_000_000L));
    ls.seedRewardParams(
        new RewardParams(Ratio.of(3, 1000), Ratio.of(20, 100), Ratio.of(3, 10), 500));
    ls.seedPoolParams(
        Map.of(
            POOL_A_HEX,
            new PoolParameters(0L, 340_000_000L, Ratio.of(0, 1), REWARD_ACCT, List.of())));
    ls.seedBlocksPrevEpoch(Map.of(POOL_A_HEX, 10L)); // nesBprev drives the reward pot
    // Both reward recipients must be REGISTERED stake accounts for their boundary rewards to be
    // credited — LED-6/B7 routes a reward for a deregistered account to the treasury, and a
    // delegator / pool reward-account is always registered in real ledger state. Mirrors the B7 fix
    // in LedgerStateTest.applyRewardUpdateMovesPotsAndCreditsRewards.
    ls.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(), List.of(DELEGATOR, REWARD_ACCT), List.of(), List.of(), List.of()));
    return ls;
  }

  private static LedgerAccountingProjection rewardProjection() {
    // slotCoeffInverse = 20, epochLength = 432000 ⇒ reward-evolution mode.
    return new LedgerAccountingProjection(
        rewardEvolutionLedger(), EPOCH_OF, MAX_SUPPLY, 8, 20L, 432_000L);
  }

  @Test
  void lifetimeRewardsAccrueAtTheBoundaryAndReverseOnRollbackAcrossIt() {
    LedgerAccountingProjection p = rewardProjection();

    long delegBefore = p.rewardBalanceOf(DELEGATOR);
    long leaderBefore = p.rewardBalanceOf(REWARD_ACCT);
    assertEquals(0L, p.lifetimePoolRewardsOf(POOL_A_HEX), "nothing accrued before a boundary");

    IngestBlock b1 = block(30_000, 0xA1, 1); // epoch 300
    p.apply(b1);
    assertEquals(0L, p.lifetimePoolRewardsOf(POOL_A_HEX), "still 0 within epoch 300");

    p.apply(block(30_100, 0xB1, 2)); // cross 300→301 applying the reward update
    long credited =
        (p.rewardBalanceOf(DELEGATOR) - delegBefore)
            + (p.rewardBalanceOf(REWARD_ACCT) - leaderBefore);
    assertTrue(credited > 0, "a non-trivial reward update was applied");
    // Ground truth: pool A is the only pool, so its lifetime rewards == the leader + member
    // lovelace
    // credited this boundary (the member to the delegator, the leader to REWARD_ACCT).
    assertEquals(credited, p.lifetimePoolRewardsOf(POOL_A_HEX), "boundary rewards attributed to A");

    // Roll back into epoch 300 (undoing the tick): the boundary's lifetime-rewards add is reverted.
    p.rollbackTo(b1.point());
    assertEquals(300L, p.currentEpoch(), "rollback dropped back into the just-completed epoch");
    assertEquals(0L, p.lifetimePoolRewardsOf(POOL_A_HEX), "the boundary's reward add was reverted");

    // Re-cross the boundary: the lifetime rewards recompute deterministically to the same amount.
    p.apply(block(30_101, 0xB2, 3)); // re-cross 300→301
    assertEquals(
        credited, p.lifetimePoolRewardsOf(POOL_A_HEX), "recomputed, not left inflated/zero");
  }

  @Test
  void aWithinEpochRollbackLeavesLifetimeRewardsUntouched() {
    LedgerAccountingProjection p = rewardProjection();
    IngestBlock b1 = block(30_000, 0xA1, 1); // epoch 300
    p.apply(b1);
    p.apply(block(30_010, 0xA2, 2)); // still epoch 300, no boundary crossed
    assertEquals(0L, p.lifetimePoolRewardsOf(POOL_A_HEX));

    p.rollbackTo(b1.point()); // rewind within the epoch — no boundary reversal
    assertEquals(
        0L, p.lifetimePoolRewardsOf(POOL_A_HEX), "no boundary crossed ⇒ nothing to reverse");
  }

  @Test
  void sigmaRotationModeNeverAttributesRewards() {
    // A σ-rotation projection (no slotCoeffInverse ⇒ no reward update): lifetime rewards stay 0
    // even
    // across a boundary — the documented caveat.
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 300L);
    ls.seedPots(new Pots(1_000L, 2_000L, 0L));
    LedgerAccountingProjection p = new LedgerAccountingProjection(ls, EPOCH_OF, MAX_SUPPLY, 8);
    p.apply(block(30_000, 0xA1, 1)); // epoch 300
    p.apply(block(30_100, 0xB1, 2)); // cross 300→301 — but no reward update in σ-rotation mode
    assertEquals(301L, p.currentEpoch());
    assertEquals(0L, p.lifetimePoolRewardsOf(POOL_A_HEX), "σ-rotation mode attributes no rewards");
  }
}
