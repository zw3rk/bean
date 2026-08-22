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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * σ-8: an ENACTED gov action's deposit returns to its return account's reward balance — and on the
 * from-genesis path the deposit must have been TRACKED in the first place.
 *
 * <p><b>The musashi incident, measured.</b> Two actions (a ParameterChange, a HardForkInitiation),
 * each with the 1e11 {@code govActionDeposit}, enacted entering epochs 2 and 4. The network
 * credited both deposits back to the proposer's reward account at enactment ({@code
 * Epoch.hs:314-335} returns a removed action's deposit at the removal boundary). bean returned
 * NEITHER, twice over:
 *
 * <ul>
 *   <li>σ-8a: the tracker's enacted-ids source was wired only under the pparam-application flip
 *       ({@code -Dcardano.bean.ratify.enact}), and the "returned later when the action expires"
 *       consolation was false — an enacted action is REMOVED, so the expiry pass never reaches it;
 *   <li>σ-8b: the from-genesis path never seeded {@code govActionLifetime} (it lives in the CONWAY
 *       genesis, which bean's CLI never read), and {@code LedgerState} gates deposit TRACKING on a
 *       seeded lifetime — so there was nothing to return by any path.
 * </ul>
 *
 * The 2e11 never credited deflated bean's total active stake by 0.24%, which raised every pool's
 * σA, lowered every pool's apparent performance, and under-paid EVERY reward by ~0.25% every epoch
 * (measured against KleioScan's per-epoch {@code total_rewards} across epochs 53–60) — until two
 * weight-adjacent committee seats transposed at the epoch-63 boundary and the own-vote fail-closed
 * guard suspended bean's certificates.
 */
final class Regression_sigma8_enacted_gov_deposit_returns_to_sigma {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static final byte[] POOL_A = filled(28, 0xAA);
  private static final long EPOCH_0 = 100L;
  private static final long DEPOSIT = 100_000_000_000L; // musashi's govActionDeposit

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

  /** A tx whose only effect is tabling one gov action with {@link #DEPOSIT}, returning to D1. */
  private static Transaction tableProposal(int txByte, int returnAcctByte) {
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(),
        0L,
        0L,
        0L,
        com.zw3rk.bean.ledger.conway.Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        0L,
        List.of(),
        List.of(),
        List.of(),
        true,
        new Governance.TxGovernance(
            List.of(
                new Governance.ProposalProcedure(
                    DEPOSIT, rewardAccount(returnAcctByte), new Governance.GovAction.InfoAction())),
            Map.of()));
  }

  /** D1=key(0x11) registered + delegated to pool A with UTxO 100; lifetime seeding per test. */
  private static LedgerState scenario(long govActionLifetime) {
    LedgerState s = new LedgerState();
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(key(0x11)),
            List.of(),
            List.of(
                new PoolRegistration(
                    POOL_A,
                    filled(32, 0xBA),
                    new PoolParameters(1_000L, 340L, Ratio.of(1, 50), key(0x91), List.of(key(0x77))))),
            List.of()));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(key(0x11), POOL_A)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));
    s.applyTransaction(produce(0xA1, 0x11, 100L));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, EPOCH_0);
    if (govActionLifetime >= 0) {
      s.seedGovActionLifetime(govActionLifetime); // sigma-8b: what the conway-genesis sibling seeds
    }
    return s;
  }

  /** The LIVE delegated stake of pool A (UTxO + reward halves) — what the next freeze captures. */
  private static long sigmaOf(LedgerState s) {
    return s.liveDelegatedStake(HexFormat.of().formatHex(POOL_A));
  }

  private static Governance.GovActionId id(int txByte) {
    return new Governance.GovActionId(filled(32, txByte), 0);
  }

  @Test
  @DisplayName("(-) the musashi case: a tracked deposit returns to σ at ENACTMENT, exactly once")
  void enactedDepositReturnsToSigmaExactlyOnce() {
    LedgerState s = scenario(30); // sigma-8b armed, as the conway-genesis sibling now seeds
    s.applyTransaction(tableProposal(0xC1, 0x11));
    assertEquals(100L, sigmaOf(s), "precondition: only the UTxO counts while the action is live");

    // The enactment boundary (what LedgerStateTracker.advanceEpochTo drives via the — now
    // unconditional, sigma-8a — RatifyMonitor::enactedIdsForEpoch source).
    s.returnEnactedProposalDeposits(List.of(id(0xC1)));
    assertEquals(
        100L + DEPOSIT,
        sigmaOf(s),
        "the enacted action's deposit is back in the return account's reward half of σ");

    // (+) enact-then-expiry must not double-return: the tracked entry was consumed.
    s.returnEnactedProposalDeposits(List.of(id(0xC1)));
    s.tickEpoch(); // the boundary's expiry pass
    assertEquals(
        100L + DEPOSIT,
        sigmaOf(s),
        "no double credit — returnEnactedProposalDeposits consumed the tracked entry");
  }

  @Test
  @DisplayName("(-) sigma-8b pinned: with the lifetime UNSEEDED the deposit was never even tracked")
  void unseededLifetimeTracksNothing() {
    LedgerState s = scenario(-1); // the pre-sigma-8b from-genesis path
    s.applyTransaction(tableProposal(0xC1, 0x11));
    s.returnEnactedProposalDeposits(List.of(id(0xC1)));
    assertTrue(
        sigmaOf(s) == 100L,
        "the old genesis path: nothing tracked, nothing returned — the 2e11 musashi hole");
  }
}
