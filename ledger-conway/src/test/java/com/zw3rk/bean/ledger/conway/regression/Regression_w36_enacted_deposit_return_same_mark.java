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
 * Finding 1, test 4 — the ENACTED half of {@code returnProposalDeposits}, driven through the
 * two-argument {@code tickEpoch}.
 *
 * <p>{@code Dijkstra/Rules/Epoch.hs:195} returns the deposits of {@code allRemovedGovActions} —
 * expired AND enacted AND removed-because-something-else-enacted — in one step, before SNAP at
 * {@code :234}. bean keeps the two halves apart because they arrive from different places (the
 * expiry pass is internal; the enacted ids come from {@code RatifyMonitor}), so under w36 the
 * caller must hand the ids to {@code tickEpoch} rather than applying them after it — otherwise the
 * one effect the network puts INSIDE the frozen mark lands outside it.
 *
 * <p>Both halves drop the tracked entry, which is what makes them mutually exclusive; the
 * double-return guard has to survive the reorder, so it is asserted here too.
 *
 * <p>The Conway-order pin is {@code Regression_sigma8_enacted_gov_deposit_returns_to_sigma} and
 * stays green untouched.
 */
final class Regression_w36_enacted_deposit_return_same_mark {

  private static final long EPOCH_0 = 100L;
  private static final long DEPOSIT = 1_000L;
  private static final long UTXO = 100L;
  private static final long REWARD = 5L;

  /** Far enough out that the expiry pass can never be the thing that returns this deposit. */
  private static final long EXPIRES_AFTER = 200L;

  private static final byte[] POOL_A = filled(28, 0xAA);
  private static final Governance.GovActionId ID = new Governance.GovActionId(filled(32, 0xC1), 0);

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
        Map.of(ID, EXPIRES_AFTER));
    return s;
  }

  private static long sigmaNumerator(PoolDistribution pd, byte[] poolId) {
    return pd.pools().stream()
        .filter(p -> Arrays.equals(p.poolId(), poolId))
        .mapToLong(PoolDistribution.PoolStake::stakeNumerator)
        .findFirst()
        .orElse(0L);
  }

  /** (+) w36: the enacted return precedes SNAP, so it is in the boundary's own mark. */
  @Test
  void aW36EnactedDepositReturnIsInTheBoundarysOwnMark() {
    LedgerState s = scenario(LeiosPrototype.W42);

    s.tickEpoch(null, List.of(ID)); // enter 101, with ID ratified entering it

    PoolDistribution governing = s.poolDistributionForEpoch(EPOCH_0 + 2).orElseThrow();
    assertEquals(
        UTXO + REWARD + DEPOSIT,
        governing.totalActiveStake(),
        "the enacted action's deposit is back in the accounts BEFORE the freeze reads them"
            + " (Dijkstra/Rules/Epoch.hs:195 before :234)");
    assertEquals(
        UTXO + REWARD + DEPOSIT, sigmaNumerator(governing, POOL_A), "and in the pool's numerator");
    assertFalse(
        s.proposalDeposits().containsKey(ID),
        "the tracked entry is consumed, so the expiry pass cannot return it a second time");
  }

  /** (−) w35 companion: the enacted return stays after the freeze, exactly as deployed. */
  @Test
  void aW35EnactedDepositReturnWaitsForTheNextMark() {
    LedgerState s = scenario(LeiosPrototype.NONE);

    s.tickEpoch(null, List.of(ID)); // enter 101

    assertEquals(
        UTXO + REWARD,
        s.poolDistributionForEpoch(EPOCH_0 + 2).orElseThrow().totalActiveStake(),
        "Conway's order: the credit lands after the freeze, so the next mark carries it");
    assertEquals(
        REWARD + DEPOSIT, s.rewardBalanceOf(key(0x11)), "the credit did happen at this boundary");
    assertFalse(s.proposalDeposits().containsKey(ID), "and consumed the tracked entry");

    s.tickEpoch(); // enter 102
    assertEquals(
        UTXO + REWARD + DEPOSIT,
        s.poolDistributionForEpoch(EPOCH_0 + 3).orElseThrow().totalActiveStake(),
        "one mark later than under w36");
  }

  /** An unknown id is inert under w36, as it is under w35 — no credit, no throw. */
  @Test
  void anUnknownEnactedIdIsANoOpUnderW36() {
    LedgerState s = scenario(LeiosPrototype.W42);

    s.tickEpoch(null, List.of(new Governance.GovActionId(filled(32, 0x0C), 0)));

    assertEquals(
        UTXO + REWARD,
        s.poolDistributionForEpoch(EPOCH_0 + 2).orElseThrow().totalActiveStake(),
        "an id bean never tracked returns nothing");
    assertTrue(s.proposalDeposits().containsKey(ID), "and leaves the real tracked deposit alone");
  }
}
