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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRetirement;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Hotspot-2/3 regression: the boundary fast paths must read exactly what the defensive copies
 * read.
 *
 * <ul>
 *   <li>{@link LedgerState#blocksThisEpochView} carries the same entries as {@link
 *       LedgerState#blocksThisEpoch} for the provider's per-block {@code StateView}; the copy keeps
 *       its snapshot semantics (unaffected by later blocks) while the view is for immediate use
 *       only.
 *   <li>The in-place boundary totals ({@code *Total}/{@code *Count}) equal the sums over the
 *       copied maps, so the boundary read-out can skip the full-map copies.
 *   <li>Retiring several pools at one boundary clears exactly their delegations in the single
 *       delegation-map pass ({@code O(D)}, not one scan per retired pool), keeps every other
 *       delegation, and stays journaled across a reorg.
 * </ul>
 */
final class LedgerStateHotpathTest {

  private static final StakeSnapshot EMPTY_SNAPSHOT = new StakeSnapshot(Map.of(), Map.of());

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static PoolParameters poolParams(int rewardAcctByte) {
    return new PoolParameters(
        1_000L, 340L, Ratio.of(1, 50), key(rewardAcctByte), List.of(key(0x77)));
  }

  private static LedgerPoint pt(long slot) {
    return new LedgerPoint(slot, filled(32, (int) slot));
  }

  private static LedgerState ledgerWithSnapshots(long epoch) {
    LedgerState s = new LedgerState();
    s.seedSnapshots(EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, epoch);
    return s;
  }

  private static long sumValues(Map<Credential, Long> m) {
    long total = 0L;
    for (long v : m.values()) {
      total = Math.addExact(total, v);
    }
    return total;
  }

  @Test
  void blocksThisEpochViewMatchesCopyAndIsReadOnly() {
    LedgerState s = ledgerWithSnapshots(300L);
    assertTrue(s.blocksThisEpochView().isEmpty());

    s.recordBlock(hex(filled(28, 0xAA)));
    s.recordBlock(hex(filled(28, 0xAA)));
    s.recordBlock(hex(filled(28, 0xBB)));

    // Same entries as the copy, and immutable.
    assertEquals(s.blocksThisEpoch(), s.blocksThisEpochView());
    assertThrows(UnsupportedOperationException.class, () -> s.blocksThisEpochView().put("x", 1L));

    // Unlike the retained copy, the view observes later blocks: immediate use only.
    Map<String, Long> retained = s.blocksThisEpoch();
    s.recordBlock(hex(filled(28, 0xAA)));
    assertEquals(2L, retained.get(hex(filled(28, 0xAA))));
    assertEquals(3L, s.blocksThisEpochView().get(hex(filled(28, 0xAA))));
    assertEquals(s.blocksThisEpoch(), s.blocksThisEpochView());
  }

  @Test
  void boundaryTotalsMatchCopyBasedSums() {
    Credential c1 = key(0x11);
    Credential c2 = key(0x22);
    Credential c3 = key(0x33);
    byte[] poolA = filled(28, 0xAA);
    byte[] poolB = filled(28, 0xBB);

    LedgerState s = ledgerWithSnapshots(300L);
    s.seedKeyDeposit(2_000_000L);
    s.seedPoolDeposit(500_000_000L);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(c1, poolA), new PoolDelegation(c2, poolB)),
            List.of(c1, c2, c3),
            List.of(),
            List.of(
                new PoolRegistration(poolA, filled(32, 0x01), poolParams(0x99)),
                new PoolRegistration(poolB, filled(32, 0x02), poolParams(0x98))),
            List.of()));
    s.seedDRepDeposits(Map.of(c1, 500_000L, c2, 500_000L));
    // A tabled proposal returning 1_000_000 to c3's reward account (type-14 key account).
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(filled(28, 0x33), 0, rewardAccount, 1, 28);
    Governance.GovActionId action = new Governance.GovActionId(filled(32, 0x41), 0);
    Governance.ProposalProcedure procedure =
        new Governance.ProposalProcedure(1_000_000L, rewardAccount, new Governance.GovAction.InfoAction());
    s.seedProposalDeposits(Map.of(action, procedure), Map.of(action, 310L));

    // Counts.
    assertEquals(s.registeredStakeCredentials().size(), s.registeredStakeCount());

    // Deposit totals: the folded map (registrations above), the seeded bootstrap map, DReps.
    assertEquals(sumValues(s.stakeDeposits()), s.stakeDepositsTotal());
    assertEquals(sumValues(s.bootstrapStakeDeposits()), s.bootstrapStakeDepositsTotal());
    assertEquals(sumValues(s.drepDeposits()), s.drepDepositsTotal());

    // Pool deposits: one PoolParameters-tracked entry per registered pool.
    long expectedPoolDeposits = 0L;
    for (String pool : s.registeredPoolIds()) {
      expectedPoolDeposits = Math.addExact(expectedPoolDeposits, s.poolDepositOf(pool));
    }
    assertEquals(2, s.registeredPoolCount());
    assertEquals(expectedPoolDeposits, s.poolDepositsTotal());

    // Proposal deposits: the regrouped-by-credential map sums to the same total.
    long expectedProposals = 0L;
    for (long deposit : s.proposalDepositsByReturnCredential().values()) {
      expectedProposals = Math.addExact(expectedProposals, deposit);
    }
    assertEquals(1_000_000L, expectedProposals);
    assertEquals(expectedProposals, s.proposalDepositsTotal());
  }

  @Test
  void boundaryTotalsAreZeroOnAnEmptyLedger() {
    LedgerState s = ledgerWithSnapshots(300L);
    assertEquals(0, s.registeredStakeCount());
    assertEquals(0L, s.stakeDepositsTotal());
    assertEquals(0L, s.bootstrapStakeDepositsTotal());
    assertEquals(0L, s.drepDepositsTotal());
    assertEquals(0L, s.poolDepositsTotal());
    assertEquals(0L, s.proposalDepositsTotal());
  }

  @Test
  void retiringTwoPoolsClearsExactlyTheirDelegations() {
    // c1, c2 delegate to retiring pool A; c3 delegates to retiring pool B; c4 to surviving pool
    // C; c5 is registered but undelegated. One boundary reaps A and B together.
    Credential c1 = key(0x11);
    Credential c2 = key(0x22);
    Credential c3 = key(0x33);
    Credential c4 = key(0x44);
    Credential c5 = key(0x55);
    byte[] poolA = filled(28, 0xAA);
    byte[] poolB = filled(28, 0xBB);
    byte[] poolC = filled(28, 0xCC);

    LedgerState s = ledgerWithSnapshots(300L);
    s.enableJournal(10);
    s.seedPoolVrfKeys(
        Map.of(hex(poolA), filled(32, 0x01), hex(poolB), filled(32, 0x02), hex(poolC), filled(32, 0x03)));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(
                new PoolDelegation(c1, poolA),
                new PoolDelegation(c2, poolA),
                new PoolDelegation(c3, poolB),
                new PoolDelegation(c4, poolC)),
            List.of(c1, c2, c3, c4, c5),
            List.of(),
            List.of(
                new PoolRegistration(poolA, filled(32, 0x01), poolParams(0x99)),
                new PoolRegistration(poolB, filled(32, 0x02), poolParams(0x98)),
                new PoolRegistration(poolC, filled(32, 0x03), poolParams(0x97))),
            List.of()));

    s.beginBlock(pt(100));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRetirement(poolA, 301L), new PoolRetirement(poolB, 301L))));
    s.tickEpoch(); // cross into 301 → reap A and B in one pass

    assertEquals(301L, s.currentEpoch());
    assertFalse(s.isPoolRegistered(hex(poolA)));
    assertFalse(s.isPoolRegistered(hex(poolB)));
    assertTrue(s.isPoolRegistered(hex(poolC)));

    // Exactly the retired pools' delegations are gone; everything else is untouched.
    assertEquals(Optional.empty(), s.delegatedPool(c1));
    assertEquals(Optional.empty(), s.delegatedPool(c2));
    assertEquals(Optional.empty(), s.delegatedPool(c3));
    assertEquals(Optional.of(hex(poolC)), s.delegatedPool(c4));
    assertEquals(Optional.empty(), s.delegatedPool(c5));
    assertTrue(s.isRegistered(c1), "only the delegation is dropped, not the registration");
    assertTrue(s.isRegistered(c5));

    // Journaled: a reorg across the boundary restores the pools and their delegations.
    s.rollbackTo(pt(0));
    assertTrue(s.isPoolRegistered(hex(poolA)));
    assertTrue(s.isPoolRegistered(hex(poolB)));
    assertEquals(Optional.of(hex(poolA)), s.delegatedPool(c1));
    assertEquals(Optional.of(hex(poolB)), s.delegatedPool(c3));
    assertEquals(Optional.of(hex(poolC)), s.delegatedPool(c4));
  }

  @Test
  void retiringOnePoolKeepsTheSinglePoolFastPathIdentical() {
    Credential c1 = key(0x11);
    Credential c2 = key(0x22);
    byte[] poolA = filled(28, 0xAA);
    byte[] poolB = filled(28, 0xBB);

    LedgerState s = ledgerWithSnapshots(300L);
    s.seedPoolVrfKeys(Map.of(hex(poolA), filled(32, 0x01), hex(poolB), filled(32, 0x02)));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(c1, poolA), new PoolDelegation(c2, poolB)),
            List.of(c1, c2),
            List.of(),
            List.of(
                new PoolRegistration(poolA, filled(32, 0x01), poolParams(0x99)),
                new PoolRegistration(poolB, filled(32, 0x02), poolParams(0x98))),
            List.of()));

    s.beginBlock(pt(100));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(), List.of(), List.of(), List.of(), List.of(new PoolRetirement(poolA, 301L))));
    s.tickEpoch();

    assertFalse(s.isPoolRegistered(hex(poolA)));
    assertTrue(s.isPoolRegistered(hex(poolB)));
    assertEquals(Optional.empty(), s.delegatedPool(c1));
    assertEquals(Optional.of(hex(poolB)), s.delegatedPool(c2));
  }
}
