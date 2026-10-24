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

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Finding 1, test 3 — under {@code prototype-2026w36} an EXPIRED gov action's returned deposit is
 * in the boundary's own mark.
 *
 * <p>{@code returnProposalDeposits allRemovedGovActions} runs at {@code
 * Dijkstra/Rules/Epoch.hs:195}, i.e. before SNAP at {@code :234}; Conway runs the same call at
 * {@code Conway/Rules/Epoch.hs:333}, after SNAP at {@code :289}. The deposit credits the return
 * account's reward balance, and the reward balance is one of the two halves of the active stake
 * SNAP freezes ({@code resolveInstantStake}, {@code State/Stake.hs:220-247}) — so the return
 * changes both the recipient pool's σ numerator and every pool's σ denominator, one epoch earlier
 * under w36.
 *
 * <p>The measured magnitude is not academic: the two gov actions enacted on magic-164 carried
 * 2×10¹¹ lovelace of deposits, about 0.24 % of total active stake.
 *
 * <p><b>Which boundary</b> is NOT what changes. The expiry test is {@code gasExpiresAfter <
 * reCurrentEpoch} against the epoch that just COMPLETED (BEAN-AR2-20260818-10), so a deposit with
 * {@code expiresAfter == X} comes back at the boundary entering {@code X + 2} under BOTH
 * generations; only its position relative to the freeze moves. {@code
 * Regression_158_gov_deposit_refund_sigma} pins the Conway side and stays green untouched.
 */
final class Regression_w36_gov_deposit_return_same_mark {

  private static final long EPOCH_0 = 100L;
  private static final long DEPOSIT = 1_000L;
  private static final long UTXO = 100L;
  private static final long REWARD = 5L;

  /** The boundary the seeded deposit comes back at: {@code expiresAfter (= EPOCH_0) + 2}. */
  private static final long RETURN_EPOCH = EPOCH_0 + 2;

  private static final byte[] POOL_A = filled(28, 0xAA);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  /** The testnet stake-key reward account (CIP-19 type 14) of {@code key(stakeByte)}. */
  private static byte[] rewardAccount(int stakeByte) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    Arrays.fill(a, 1, 29, (byte) stakeByte);
    return a;
  }

  private static Transaction produce(int txByte, int stakeByte, long coin) {
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(new Transaction.Output(baseAddress(stakeByte), Transaction.Value.ada(coin))),
        0L);
  }

  private static PoolParameters pp(int rewardAcctByte) {
    return new PoolParameters(
        1_000L, 340L, Ratio.of(1, 50), key(rewardAcctByte), List.of(key(0x77)));
  }

  private static final Governance.GovActionId ID = new Governance.GovActionId(filled(32, 0x01), 0);

  /**
   * D1 = credential 0x11, registered and delegating to POOL_A with {@link #UTXO} of UTxO and {@link
   * #REWARD} of reward balance, plus one tabled gov action of {@link #DEPOSIT} returning to D1 and
   * expiring after {@link #EPOCH_0}.
   */
  private static LedgerState scenario(LeiosPrototype prototype) {
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(prototype);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(key(0x11)),
            List.of(),
            List.of(new PoolRegistration(POOL_A, filled(32, 0xBA), pp(0x91))),
            List.of()));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(key(0x11), POOL_A)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));
    s.applyTransaction(produce(0xA1, 0x11, UTXO));
    s.seedRewards(Map.of(key(0x11), REWARD));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, EPOCH_0);
    s.seedProposalDeposits(
        Map.of(
            ID,
            new Governance.ProposalProcedure(
                DEPOSIT, rewardAccount(0x11), new Governance.GovAction.InfoAction())),
        Map.of(ID, EPOCH_0));
    return s;
  }

  private static long sigmaNumerator(PoolDistribution pd, byte[] poolId) {
    return pd.pools().stream()
        .filter(p -> Arrays.equals(p.poolId(), poolId))
        .mapToLong(PoolDistribution.PoolStake::stakeNumerator)
        .findFirst()
        .orElse(0L);
  }

  /** (+) w36: the return precedes SNAP, so the boundary's own mark carries it. */
  @Test
  void aW36ExpiredDepositReturnIsInTheBoundarysOwnMark() {
    LedgerState s = scenario(LeiosPrototype.W42);

    s.tickEpoch(); // enter 101 — the completed epoch (100) is not > expiresAfter (100)
    assertEquals(
        UTXO + REWARD,
        s.poolDistributionForEpoch(EPOCH_0 + 2).orElseThrow().totalActiveStake(),
        "not returned one boundary early: the removal test is against the COMPLETED epoch");

    s.tickEpoch(); // enter 102 — completed 101 > 100: returnProposalDeposits, THEN SNAP

    assertEquals(RETURN_EPOCH, s.currentEpoch());
    PoolDistribution governing = s.poolDistributionForEpoch(RETURN_EPOCH + 1).orElseThrow();
    assertEquals(
        UTXO + REWARD + DEPOSIT,
        governing.totalActiveStake(),
        "Dijkstra EPOCH (Rules/Epoch.hs:195 returnProposalDeposits, :234 SNAP): the returned"
            + " deposit is in the σ denominator of the mark frozen at this same boundary");
    assertEquals(
        UTXO + REWARD + DEPOSIT,
        sigmaNumerator(governing, POOL_A),
        "and in the numerator of the pool the return credential delegates to");
  }

  /** (−) w35 companion: Conway freezes first, so the return only reaches the NEXT mark. */
  @Test
  void aW35ExpiredDepositReturnWaitsForTheNextMark() {
    LedgerState s = scenario(LeiosPrototype.NONE);

    s.tickEpoch(); // enter 101
    s.tickEpoch(); // enter 102 — SNAP, THEN returnProposalDeposits

    assertEquals(
        UTXO + REWARD,
        s.poolDistributionForEpoch(RETURN_EPOCH + 1).orElseThrow().totalActiveStake(),
        "Conway's SNAP precedes the return: the boundary's own mark predates the credit");
    assertEquals(
        UTXO + REWARD + DEPOSIT,
        s.liveDelegatedStake(java.util.HexFormat.of().formatHex(POOL_A)),
        "the credit did happen at this boundary — it just missed the freeze");

    s.tickEpoch(); // enter 103
    assertEquals(
        UTXO + REWARD + DEPOSIT,
        s.poolDistributionForEpoch(RETURN_EPOCH + 2).orElseThrow().totalActiveStake(),
        "under w35 the credit arrives exactly one mark later than under w36");
  }
}
