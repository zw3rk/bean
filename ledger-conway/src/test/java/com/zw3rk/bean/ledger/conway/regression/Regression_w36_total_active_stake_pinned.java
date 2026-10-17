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
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRetirement;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Finding 1, test 8 — the σ-denominator pin. One boundary, all three moved effects firing at once,
 * and the resulting {@code ssTotalActiveStake} written out as an exact long computed by hand from
 * the upstream rules rather than read back off bean.
 *
 * <h2>The hand oracle</h2>
 *
 * <p>Live state entering the boundary (delegating, registered credentials only — {@code
 * resolveActiveInstantStakeCredentials}, {@code State/Stake.hs:220-247}):
 *
 * <pre>
 *   A1  -> LIVE    UTxO 700                       =  700
 *   A2  -> DYING   UTxO 300                       =  300
 *   R96 -> LIVE    UTxO 100                       =  100
 *                                            base = 1100
 * </pre>
 *
 * <p>The boundary into 301, under Dijkstra's EPOCH ({@code Rules/Epoch.hs:169-236}):
 *
 * <pre>
 *   POOLREAP  removes A2's delegation to the reaped DYING     − 300   (PoolReap.hs:221)
 *   POOLREAP  refunds DYING's 500 deposit to R96, registered  + 500   (PoolReap.hs:222)
 *   returnProposalDeposits gives A1 back its 1000 deposit     + 1000  (Epoch.hs:195)
 *                                              ssTotalActiveStake = 2300
 * </pre>
 *
 * <p>Per pool, from the frozen pool set (DYING is no longer in it, {@code
 * resetStakePoolsSnapShot}): LIVE = A1 (700 + 1000) + R96 (100 + 500) = <b>2300</b>, so LIVE's σ is
 * 2300/2300 = 1. Under Conway's order the same boundary freezes 1100 with LIVE at 800 and DYING
 * still present at 300 — a 2.1× difference in the denominator every pool's Praos threshold divides
 * by, and a pool entry the network has already removed.
 */
final class Regression_w36_total_active_stake_pinned {

  private static final long SEED_EPOCH = 300L;
  private static final long POOL_DEPOSIT = 500L;
  private static final long GOV_DEPOSIT = 1_000L;

  private static final byte[] LIVE = filled(28, 0xC1);
  private static final byte[] DYING = filled(28, 0xC2);
  private static final Governance.GovActionId ID = new Governance.GovActionId(filled(32, 0x01), 0);

  /** The hand-computed w36 mark total: 1100 − 300 + 500 + 1000. */
  private static final long W36_TOTAL_ACTIVE_STAKE = 2_300L;

  /** The hand-computed w35 mark total for the identical boundary: the untouched 1100. */
  private static final long W35_TOTAL_ACTIVE_STAKE = 1_100L;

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
            List.of(key(0xA1), key(0xA2), key(0x96)),
            List.of(),
            List.of(
                new PoolRegistration(LIVE, filled(32, 0xCA), pp(0x95)),
                new PoolRegistration(DYING, filled(32, 0xCB), pp(0x96))),
            List.of()));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(
                new PoolDelegation(key(0xA1), LIVE),
                new PoolDelegation(key(0xA2), DYING),
                new PoolDelegation(key(0x96), LIVE)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));
    s.applyTransaction(produce(0x21, 0xA1, 700L));
    s.applyTransaction(produce(0x22, 0xA2, 300L));
    s.applyTransaction(produce(0x23, 0x96, 100L));
    s.seedPots(new Pots(5_000L, 9_000L, 0L));
    s.seedPoolDeposit(POOL_DEPOSIT);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, SEED_EPOCH);
    // expiresAfter = 299 ⇒ the completed epoch at this boundary (300) is > 299 ⇒ returns here.
    s.seedProposalDeposits(
        Map.of(
            ID,
            new Governance.ProposalProcedure(
                GOV_DEPOSIT, rewardAccount(0xA1), new Governance.GovAction.InfoAction())),
        Map.of(ID, SEED_EPOCH - 1));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRetirement(DYING, SEED_EPOCH + 1))));
    return s;
  }

  private static long sigmaNumerator(PoolDistribution pd, byte[] poolId) {
    return pd.pools().stream()
        .filter(p -> Arrays.equals(p.poolId(), poolId))
        .mapToLong(PoolDistribution.PoolStake::stakeNumerator)
        .findFirst()
        .orElse(0L);
  }

  @Test
  void aW36BoundaryFreezesTheHandComputedTotalActiveStake() {
    LedgerState s = scenario(LeiosPrototype.W36);

    s.tickEpoch(); // 300 -> 301

    PoolDistribution governing = s.poolDistributionForEpoch(SEED_EPOCH + 2).orElseThrow();
    assertEquals(
        W36_TOTAL_ACTIVE_STAKE,
        governing.totalActiveStake(),
        "ssTotalActiveStake for the mark frozen entering epoch 301 — the denominator of EVERY"
            + " pool's σ throughout epoch 302");
    assertEquals(
        W36_TOTAL_ACTIVE_STAKE,
        sigmaNumerator(governing, LIVE),
        "LIVE absorbs both credits (A1's returned gov deposit and R96's refunded pool deposit)");
    assertEquals(0L, sigmaNumerator(governing, DYING), "the reaped pool has no entry");
    assertEquals(1, governing.pools().size(), "and the distribution has exactly one member");
  }

  @Test
  void theSameBoundaryUnderW35FreezesTheUntouchedTotal() {
    LedgerState s = scenario(LeiosPrototype.NONE);

    s.tickEpoch(); // 300 -> 301

    PoolDistribution governing = s.poolDistributionForEpoch(SEED_EPOCH + 2).orElseThrow();
    assertEquals(
        W35_TOTAL_ACTIVE_STAKE,
        governing.totalActiveStake(),
        "Conway freezes before any of the three effects — the deployed magic-164 behaviour, which"
            + " this change must leave exactly as it is");
    assertEquals(800L, sigmaNumerator(governing, LIVE), "A1 700 + R96 100, no credits yet");
    assertEquals(300L, sigmaNumerator(governing, DYING), "and the retiring pool still has a seat");
  }
}
