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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * The projection retains one {@link EpochHistory} snapshot per crossed epoch boundary — the
 * completed epoch's active stake, per-pool block counts, pots and (in reward-evolution mode) the
 * reward deltas. It proves the driving (the σ / reward math itself is pinned by ledger-conway's
 * {@code SyntheticSigmaExactnessTest} / {@code LedgerStateTest}), and that a rollback + re-crossing
 * <em>overwrites</em> the settled epoch (last-write-wins; no journal needed for retained epochs).
 */
final class LedgerAccountingProjectionHistoryTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final long EPOCH = 100; // synthetic epoch length (slots) for boundary detection
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final LongUnaryOperator EPOCH_OF = slot -> slot / EPOCH;

  private static final byte[] POOL_A = filled(28, 0xAA);
  private static final byte[] POOL_B = filled(28, 0xBB);
  private static final String POOL_A_HEX = HEX.formatHex(POOL_A);
  private static final String POOL_B_HEX = HEX.formatHex(POOL_B);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static ConwayBlockBody.BlockTransaction btx(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, new byte[0], new WitnessSet(List.of()), new byte[0], null, true);
  }

  private static IngestBlock block(long slot, int hashByte, long blockNo) {
    return new IngestBlock(new IndexPoint(slot, filled(32, hashByte)), blockNo, List.of(), 9, 0);
  }

  private static IngestBlock blockWithIssuer(long slot, int hashByte, long blockNo, byte[] issuer) {
    return new IngestBlock(
        new IndexPoint(slot, filled(32, hashByte)), blockNo, List.of(), 9, 0, issuer);
  }

  /** A ledger at epoch 300 whose {@code set} has one delegator (1000) delegated to pool A. */
  private static LedgerState sigmaRotationLedger() {
    LedgerState ls = new LedgerState();
    // Register pool A/B so their VRF keys are known (distributionOf drops VRF-less pools).
    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new PoolRegistration(POOL_A, filled(32, 0xCA), pp(0x91)),
                new PoolRegistration(POOL_B, filled(32, 0xCB), pp(0x92))),
            List.of()));
    StakeSnapshot set =
        new StakeSnapshot(Map.of(key(0x11), 1_000L), Map.of(key(0x11), POOL_A)); // A's set stake
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    // seedSnapshots(mark, set, go, epoch): the SET governs leadership for the current epoch (300),
    // so poolDistributionForEpoch(300) — the value retained for the completed epoch — reads it.
    ls.seedSnapshots(empty, set, empty, 300L);
    ls.seedPots(new Pots(1_000L, 2_000L, 50L)); // treasury, reserves, fees=50
    return ls;
  }

  private static PoolParameters pp(int rewardAcctByte) {
    return new PoolParameters(1_000L, 340L, Ratio.of(1, 50), key(rewardAcctByte), List.of());
  }

  @Test
  void retainsTheCompletedEpochsActiveStakeBlocksAndPots() {
    LedgerAccountingHistory history = new LedgerAccountingHistory(8);
    LedgerAccountingProjection p =
        new LedgerAccountingProjection(sigmaRotationLedger(), EPOCH_OF, MAX_SUPPLY, 8)
            .retainHistoryIn(history);

    // Epoch 300: pool A makes 2 blocks, pool B makes 1.
    p.apply(blockWithIssuer(30_000, 0xA1, 1, POOL_A));
    p.apply(blockWithIssuer(30_001, 0xA2, 2, POOL_A));
    p.apply(blockWithIssuer(30_002, 0xA3, 3, POOL_B));
    assertTrue(history.isEmpty(), "nothing retained until a boundary is crossed");

    // A block in epoch 301 crosses the boundary → epoch 300 is retained.
    p.apply(block(30_100, 0xB1, 4));
    assertEquals(301L, p.currentEpoch());

    EpochHistory e300 = history.epoch(300).orElseThrow();
    assertEquals(1_000L, e300.totalActiveStake(), "the set distribution's active stake");
    assertEquals(1, e300.poolCount());
    assertEquals(1_000L, e300.activeStakePerPool().get(POOL_A_HEX));
    assertEquals(2L, e300.blocksPerPool().get(POOL_A_HEX));
    assertEquals(1L, e300.blocksPerPool().get(POOL_B_HEX));
    assertEquals(3L, e300.blockCount());
    assertEquals(1_000L, e300.pots().treasury());
    assertEquals(2_000L, e300.pots().reserves());
    assertEquals(50L, e300.fees());
    assertEquals(0L, e300.rewardsPaid(), "σ-rotation mode pays no rewards");
    assertEquals(300L, history.latestEpoch().orElseThrow());
    assertFalse(history.contains(301), "the in-progress epoch is not retained");
  }

  @Test
  void aRollbackThenReCrossingOverwritesTheSettledEpoch() {
    LedgerAccountingHistory history = new LedgerAccountingHistory(8);
    LedgerAccountingProjection p =
        new LedgerAccountingProjection(sigmaRotationLedger(), EPOCH_OF, MAX_SUPPLY, 8)
            .retainHistoryIn(history);

    IngestBlock b1 = blockWithIssuer(30_000, 0xA1, 1, POOL_A); // epoch 300, 1 pool-A block
    p.apply(b1);
    p.apply(block(30_100, 0xB1, 2)); // cross → retain epoch 300 with pool A = 1 block
    assertEquals(1L, history.epoch(300).orElseThrow().blocksPerPool().get(POOL_A_HEX));

    // Roll back into epoch 300 (undoing the tick), fold a SECOND pool-A block, then re-cross.
    p.rollbackTo(b1.point());
    assertEquals(300L, p.currentEpoch(), "rollback dropped back into the just-completed epoch");
    p.apply(blockWithIssuer(30_001, 0xA2, 2, POOL_A)); // now 2 pool-A blocks this epoch
    p.apply(block(30_101, 0xB2, 3)); // re-cross the boundary

    // The retained epoch 300 was overwritten (last-write-wins) — no stale value, no extra entry.
    assertEquals(2L, history.epoch(300).orElseThrow().blocksPerPool().get(POOL_A_HEX));
    assertEquals(1, history.size());
  }

  @Test
  void withoutAHistoryStoreNothingIsRetainedAndTheFoldStillRuns() {
    LedgerAccountingProjection p =
        new LedgerAccountingProjection(sigmaRotationLedger(), EPOCH_OF, MAX_SUPPLY, 8);
    p.apply(blockWithIssuer(30_000, 0xA1, 1, POOL_A));
    p.apply(block(30_100, 0xB1, 2)); // crosses a boundary with no store installed
    assertEquals(301L, p.currentEpoch());
    assertTrue(p.history().isEmpty(), "no history store installed");
  }

  @Test
  void rewardEvolutionModeRetainsThePerCredentialRewardDeltas() {
    // A reward-evolution seed (mirrors LedgerStateTest.computeAndApplyRewardUpdateAtBoundary): the
    // boundary credits a member reward to the delegator and a leader reward to the pool's account.
    byte[] poolA = filled(28, 0xAA);
    Credential delegator = key(0x11);
    Credential rewardAcct = key(0x99);
    LedgerState ls = new LedgerState();
    StakeSnapshot go =
        new StakeSnapshot(Map.of(delegator, 1_000_000_000_000L), Map.of(delegator, poolA));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, go, 300L);
    ls.seedPots(new Pots(0L, 10_000_000_000_000L, 1_000_000L));
    ls.seedRewardParams(
        new RewardParams(Ratio.of(3, 1000), Ratio.of(20, 100), Ratio.of(3, 10), 500));
    ls.seedPoolParams(
        Map.of(
            HEX.formatHex(poolA),
            new PoolParameters(0L, 340_000_000L, Ratio.of(0, 1), rewardAcct, List.of())));
    ls.seedBlocksPrevEpoch(Map.of(HEX.formatHex(poolA), 10L)); // nesBprev drives the reward pot
    // Register both reward recipients so their boundary rewards credit the credential rather than
    // routing to the treasury (LED-6/B7) — a delegator / pool reward-account is always a registered
    // stake account. Mirrors LedgerStateTest.applyRewardUpdateMovesPotsAndCreditsRewards' B7 fix.
    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(), List.of(delegator, rewardAcct), List.of(), List.of(), List.of()));

    LedgerAccountingHistory history = new LedgerAccountingHistory(8);
    LedgerAccountingProjection p =
        new LedgerAccountingProjection(ls, EPOCH_OF, MAX_SUPPLY, 8, 20L, 432_000L)
            .retainHistoryIn(history);

    long delegBefore = p.rewardBalanceOf(delegator);
    long leaderBefore = p.rewardBalanceOf(rewardAcct);
    p.apply(block(30_000, 0xA1, 1)); // epoch 300
    p.apply(block(30_100, 0xB1, 2)); // cross 300→301 applying the reward update

    long delegReward = p.rewardBalanceOf(delegator) - delegBefore;
    long leaderReward = p.rewardBalanceOf(rewardAcct) - leaderBefore;
    EpochHistory e300 = history.epoch(300).orElseThrow();
    assertTrue(e300.rewardsPaid() > 0, "a non-trivial reward update was applied + retained");
    // The retained total equals the sum credited, and the per-credential deltas match the balances.
    assertEquals(delegReward + leaderReward, e300.rewardsPaid());
    assertEquals(delegReward, history.rewardAt(300, delegator));
    assertEquals(leaderReward, history.rewardAt(300, rewardAcct));
  }
}
