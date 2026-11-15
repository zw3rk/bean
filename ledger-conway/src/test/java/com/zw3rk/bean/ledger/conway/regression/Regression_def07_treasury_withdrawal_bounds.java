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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyLoop.CommitteeStatus;
import com.zw3rk.bean.ledger.conway.RatifyLoop.Outcome;
import com.zw3rk.bean.ledger.conway.RatifyLoop.Proposal;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.DRepVotingThresholds;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.PoolVotingThresholds;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * DEF-07 (W-8) / RUL-72: Enforce the treasury-cover premise ({@code withdrawalCanWithdraw}) in
 * RATIFY and defensive guard against negative treasury in {@code
 * LedgerState.applyEnactedTreasuryWithdrawals}.
 */
class Regression_def07_treasury_withdrawal_bounds {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] pparams() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  private static DRepVotingThresholds dvtHalf() {
    Ratio h = Ratio.of(1, 2);
    return new DRepVotingThresholds(h, h, h, h, h, h, h, h, h, h);
  }

  private static PoolVotingThresholds pvtHalf() {
    Ratio h = Ratio.of(1, 2);
    return new PoolVotingThresholds(h, h, h, h, h);
  }

  private static final CommitteeStatus HEALTHY = new CommitteeStatus(Ratio.of(1, 2), true, true);

  private static Proposal supportedProposal(
      byte[] txId, int index, long amount, long expiresAfter) {
    byte[] acct = filled(29, 0xE0);
    GovAction action = new Governance.GovAction.TreasuryWithdrawals(List.of(acct), amount);
    Ratio nine = Ratio.of(9, 10);
    return new Proposal(new GovActionId(txId, index), expiresAfter, action, nine, nine, nine);
  }

  @Test
  void ratifyRefusesTreasuryWithdrawalExceedingTreasury() {
    // Proposal asking for 1_000_000_001 when treasury has 1_000_000_000
    Proposal p = supportedProposal(filled(32, 0x01), 0, 1_000_000_001L, 100L);

    Outcome outcome =
        RatifyLoop.ratify(
            List.of(p),
            pparams(),
            GovRelation.ROOT,
            10L, // current epoch
            HEALTHY,
            x -> dvtHalf(),
            x -> pvtHalf(),
            pp -> false,
            1_000_000_000L); // treasury

    assertFalse(outcome.enactedIds().contains(p.id()), "exceeding withdrawal must not be ratified");
    assertFalse(
        outcome.expiredIds().contains(p.id()), "unexpired withdrawal stalls, does not expire");
  }

  @Test
  void ratifyAcceptsTreasuryWithdrawalMatchingTreasuryExactly() {
    // Proposal asking for exactly 1_000_000_000 when treasury has 1_000_000_000 (RUL-72 inclusive
    // bound)
    Proposal p = supportedProposal(filled(32, 0x01), 0, 1_000_000_000L, 100L);

    Outcome outcome =
        RatifyLoop.ratify(
            List.of(p),
            pparams(),
            GovRelation.ROOT,
            10L,
            HEALTHY,
            x -> dvtHalf(),
            x -> pvtHalf(),
            pp -> false,
            1_000_000_000L);

    assertTrue(outcome.enactedIds().contains(p.id()), "exact-drain withdrawal must be ratified");
  }

  @Test
  void ratifyCumulativeTreasuryDecrementsAcrossProposals() {
    // Two proposals each asking for 600_000_000 with initial treasury 1_000_000_000
    Proposal p1 = supportedProposal(filled(32, 0x01), 0, 600_000_000L, 100L);
    Proposal p2 = supportedProposal(filled(32, 0x02), 0, 600_000_000L, 100L);

    Outcome outcome =
        RatifyLoop.ratify(
            List.of(p1, p2),
            pparams(),
            GovRelation.ROOT,
            10L,
            HEALTHY,
            x -> dvtHalf(),
            x -> pvtHalf(),
            pp -> false,
            1_000_000_000L);

    assertEquals(
        List.of(p1.id()), outcome.enactedIds(), "only first proposal fits in cumulative treasury");
  }

  @Test
  void applyEnactedTreasuryWithdrawalsGuardsAgainstNegativeTreasury() {
    // HC42: the guard is the one EPOCH rule's: it judges what is PAID (a registered target) and is
    // fail-closed on the strict (indexer) ledger; the lenient ledger floors like the Dijkstra path.
    LedgerState ls = new LedgerState();
    ls.seedPots(new Pots(1_000_000L, 0L, 0L));
    ls.setStrictTreasury(true);
    byte[] acct = filled(29, 0xE0);
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) 0xE0);
    ls.seedRegisteredStake(java.util.Set.of(Credential.keyHash(hash)));

    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () -> ls.applyEnactedTreasuryWithdrawals(List.of(acct), List.of(1_500_000L)));
    assertTrue(ex.getMessage().contains("exceed the treasury"), ex.getMessage());
  }
}
