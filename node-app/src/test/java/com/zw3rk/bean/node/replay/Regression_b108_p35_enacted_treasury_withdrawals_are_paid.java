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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Defect P35 (b108): an enacted {@code TreasuryWithdrawals} action was never paid by the replay's
 * recurring enactment: the registered reward account was not credited and the treasury not debited.
 *
 * <p>Rule: {@code Conway/Rules/Enact.hs:97-103} accumulates the withdrawals as {@code
 * ensWithdrawals}; {@code Conway/Rules/Epoch.hs:213-246} {@code applyEnactedWithdrawals} (called at
 * {@code :304}; cardano-ledger {@code a8202cd7f3}, same at conway-1.22.1.0 where the call is at
 * {@code :307}) adds each to its registered account and debits the treasury by what was added; an
 * unregistered account's share stays in the treasury.
 */
final class Regression_b108_p35_enacted_treasury_withdrawals_are_paid {

  private static final Credential REGISTERED = new Credential(false, new byte[28]);
  private static final byte[] UNREGISTERED_HASH = new byte[28];

  static {
    UNREGISTERED_HASH[0] = 7;
  }

  private static byte[] account(Credential c) {
    byte[] a = new byte[29];
    a[0] = (byte) (c.isScript() ? 0xf1 : 0xe1);
    System.arraycopy(c.hash(), 0, a, 1, 28);
    return a;
  }

  private static GenesisStakingReplay replay(LedgerState ls) {
    GenesisStakingReplay replay =
        new GenesisStakingReplay(ls, new GovernanceTracker(), EpochSchedule.forNetwork("preview"));
    replay.seedGenesis();
    ls.seedPots(new Pots(1_000L, 5_000L, 0L));
    ls.seedRegisteredStake(List.of(REGISTERED));
    return replay;
  }

  @Test
  void anEnactedWithdrawalCreditsTheRegisteredAccountAndDebitsTheTreasury() {
    LedgerState ls = new LedgerState();
    GenesisStakingReplay replay = replay(ls);
    replay.payEnactedTreasuryWithdrawals(
        List.of(
            new GovAction.TreasuryWithdrawals(
                List.of(account(REGISTERED)), List.of(300L), 300L, Optional.empty())));
    assertEquals(300L, ls.rewardBalanceOf(REGISTERED));
    assertEquals(700L, ls.pots().orElseThrow().treasury());
  }

  @Test
  void aWithdrawalToAnUnregisteredAccountStaysInTheTreasury() {
    LedgerState ls = new LedgerState();
    GenesisStakingReplay replay = replay(ls);
    Credential other = new Credential(false, UNREGISTERED_HASH);
    replay.payEnactedTreasuryWithdrawals(
        List.of(
            new GovAction.TreasuryWithdrawals(
                List.of(account(other)), List.of(300L), 300L, Optional.empty())));
    assertEquals(0L, ls.rewardBalanceOf(other));
    assertEquals(1_000L, ls.pots().orElseThrow().treasury());
  }

  @Test
  void otherEnactedActionsMoveNothing() {
    LedgerState ls = new LedgerState();
    GenesisStakingReplay replay = replay(ls);
    replay.payEnactedTreasuryWithdrawals(List.of(new GovAction.InfoAction()));
    assertEquals(1_000L, ls.pots().orElseThrow().treasury());
  }
}
