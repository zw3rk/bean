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
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for the deep-review finding <b>LED-6 / B7</b> — rewards and proposal-deposit refunds
 * destined for a <em>deregistered</em> stake account must be routed to the <b>treasury</b>, not
 * credited to the (now-absent) credential. bean previously credited every entry unconditionally in
 * {@link LedgerState#applyRewardUpdate} and in both proposal-deposit return paths ({@code
 * refundExpiredProposalDeposits} / {@code returnEnactedProposalDeposits}), so the treasury drifted
 * low versus the node and a phantom reward accrued to a credential that could resurrect on
 * re-registration. This is the same registered-else-treasury branch {@code reapRetiredPools} already
 * applies for pool deposits.
 *
 * <p>Verified against cardano-ledger source:
 *
 * <ul>
 *   <li>{@code libs/shelley/.../Rules/Rupd.hs} + {@code applyRUpd} — the reward update folds the
 *       rewards of accounts that deregistered between the {@code go}-snapshot freeze and the
 *       boundary into the treasury delta; only registered accounts are credited (a mid-epoch
 *       deregistration by a delegator is common). Conservation {@code deltaReserves + fees ==
 *       deltaTreasury + Σ rewards} is preserved: what would have been credited to an absent account
 *       is added to the treasury instead of vanishing.
 *   <li>{@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs} {@code
 *       returnProposalDepositsUMap} — a removed gov action's deposit is unioned only onto the
 *       registered-accounts {@code RewDepUView}; an unregistered return account receives no
 *       spendable reward. bean routes the unclaimed portion to the treasury for conservation,
 *       matching {@code PoolReap.hs}.
 * </ul>
 *
 * <p>Synthetic ground truth (per CLAUDE.md — no oracle): every credential's registration state, the
 * reward amounts, the pot deltas and the deposit are defined by construction, so the destination of
 * each lovelace and the conserved total are known exactly.
 */
final class Regression_led6_unregistered_reward_to_treasury {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  /** The testnet stake-key reward account (CIP-19 type 14) of {@code key(stakeByte)}. */
  private static byte[] rewardAccount(int stakeByte) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0; // type 14 (stake key), network 0 (testnet)
    Arrays.fill(a, 1, 29, (byte) stakeByte);
    return a;
  }

  private static TxStakeCerts register(Credential c) {
    return new TxStakeCerts(List.of(), List.of(c), List.of(), List.of(), List.of());
  }

  private static TxStakeCerts deregister(Credential c) {
    return new TxStakeCerts(List.of(), List.of(), List.of(c), List.of(), List.of());
  }

  private static final StakeSnapshot EMPTY = new StakeSnapshot(Map.of(), Map.of());

  private static long totalMoney(LedgerState s) {
    Pots p = s.pots().orElseThrow();
    long rewards =
        List.of(key(0x11), key(0x22), key(0x44), key(0x55)).stream()
            .mapToLong(s::rewardBalanceOf)
            .sum();
    return p.treasury() + p.reserves() + p.fees() + rewards;
  }

  // ---- applyRewardUpdate ------------------------------------------------------------------------

  /**
   * The core case: a reward update crediting one registered and one deregistered delegator. The
   * registered delegator's reward lands in its reward balance; the deregistered delegator's reward
   * is added to the treasury (on top of {@code deltaTreasury}), never to the absent credential.
   * Total money is conserved.
   */
  @Test
  void unregisteredDelegatorRewardGoesToTreasuryNotTheCredential() {
    LedgerState s = new LedgerState();
    s.seedPots(new Pots(1_000L, 5_000L, 0L)); // treasury, reserves, fees
    s.applyStakeCerts(register(key(0x11))); // D_reg stays registered
    s.applyStakeCerts(register(key(0x22))); // D_dereg registered …
    s.applyStakeCerts(deregister(key(0x22))); // … then deregisters before the boundary

    long before = totalMoney(s);
    // nesRu convention: deltaTreasury is a +inflow (10), deltaReserves a +outflow (30).
    s.applyRewardUpdate(
        new RewardsCalculator.Result(
            Map.of(key(0x11), 7L, key(0x22), 13L), 10L, 30L, Map.of()));

    assertEquals(7L, s.rewardBalanceOf(key(0x11)), "registered delegator is credited its reward");
    assertEquals(
        0L,
        s.rewardBalanceOf(key(0x22)),
        "deregistered delegator gets no phantom reward credit");
    assertEquals(
        new Pots(1_000L + 10L + 13L, 5_000L - 30L, 0L),
        s.pots().orElseThrow(),
        "treasury += deltaTreasury + the deregistered delegator's reward; reserves -= deltaReserves");
    assertEquals(before, totalMoney(s), "no lovelace created or destroyed by the routing");
  }

  // ---- refundExpiredProposalDeposits (tickEpoch expiry path) ------------------------------------

  /**
   * A gov action whose return account has deregistered: the expired deposit is routed to the
   * treasury at the boundary, not credited to the absent return credential.
   */
  @Test
  void expiredProposalDepositToDeregisteredAccountGoesToTreasury() {
    LedgerState s = new LedgerState();
    s.seedPots(new Pots(1_000L, 0L, 0L));
    s.seedSnapshots(EMPTY, EMPTY, EMPTY, 100L);
    s.applyStakeCerts(register(key(0x44)));
    s.applyStakeCerts(deregister(key(0x44))); // return account deregistered before expiry

    var id = new Governance.GovActionId(filled(32, 0x01), 0);
    s.seedProposalDeposits(
        Map.of(
            id,
            new Governance.ProposalProcedure(
                500L, rewardAccount(0x44), new Governance.GovAction.InfoAction())),
        Map.of(id, 100L)); // expires entering epoch 101

    s.tickEpoch(); // enter epoch 101: 101 > 100 ⇒ expire + return
    assertEquals(
        0L,
        s.rewardBalanceOf(key(0x44)),
        "deregistered return account gets no reward credit for the expired deposit");
    assertEquals(
        1_500L,
        s.pots().orElseThrow().treasury(),
        "the unclaimed expired deposit goes to the treasury (1000 + 500)");
  }

  /**
   * Positive control for the expiry path: a still-registered return account IS credited (the branch
   * routes to treasury only when deregistered).
   */
  @Test
  void expiredProposalDepositToRegisteredAccountIsCreditedNotTreasury() {
    LedgerState s = new LedgerState();
    s.seedPots(new Pots(1_000L, 0L, 0L));
    s.seedSnapshots(EMPTY, EMPTY, EMPTY, 100L);
    s.applyStakeCerts(register(key(0x44))); // stays registered

    var id = new Governance.GovActionId(filled(32, 0x02), 0);
    s.seedProposalDeposits(
        Map.of(
            id,
            new Governance.ProposalProcedure(
                500L, rewardAccount(0x44), new Governance.GovAction.InfoAction())),
        Map.of(id, 100L));

    s.tickEpoch(); // enter epoch 101
    assertEquals(
        500L, s.rewardBalanceOf(key(0x44)), "registered return account is credited the deposit");
    assertEquals(
        1_000L, s.pots().orElseThrow().treasury(), "treasury unchanged when the account is credited");
  }

  // ---- returnEnactedProposalDeposits (enact path) ----------------------------------------------

  /**
   * The enacted-return path (#31) routes to the treasury the same way when the return account has
   * deregistered.
   */
  @Test
  void enactedProposalDepositToDeregisteredAccountGoesToTreasury() {
    LedgerState s = new LedgerState();
    s.seedPots(new Pots(1_000L, 0L, 0L));
    s.applyStakeCerts(register(key(0x55)));
    s.applyStakeCerts(deregister(key(0x55)));

    var id = new Governance.GovActionId(filled(32, 0x03), 0);
    s.seedProposalDeposits(
        Map.of(
            id,
            new Governance.ProposalProcedure(
                700L, rewardAccount(0x55), new Governance.GovAction.InfoAction())),
        Map.of(id, 100L));

    s.returnEnactedProposalDeposits(List.of(id));
    assertEquals(
        0L, s.rewardBalanceOf(key(0x55)), "deregistered return account gets no enacted reward credit");
    assertEquals(
        1_700L,
        s.pots().orElseThrow().treasury(),
        "the enacted deposit for a deregistered account goes to the treasury (1000 + 700)");
  }
}
