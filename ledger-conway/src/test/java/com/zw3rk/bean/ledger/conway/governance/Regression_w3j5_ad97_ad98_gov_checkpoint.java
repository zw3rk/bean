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
package com.zw3rk.bean.ledger.conway.governance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.UnitInterval;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * AD97 / AD98: the governance checkpoint decoder fails closed on a corrupt UpdateCommittee quorum
 * and on unequal TreasuryWithdrawals parallel lists, while every state a valid chain can produce
 * (quorum within [0, 1], paired lists) still decodes (compat).
 */
final class Regression_w3j5_ad97_ad98_gov_checkpoint {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] account(int b) {
    byte[] acct = filled(29, b);
    acct[0] = (byte) 0xE0;
    return acct;
  }

  private static byte[] checkpointWith(GovAction action) {
    Map<GovActionId, ProposalProcedure> tabled = new LinkedHashMap<>();
    tabled.put(new GovActionId(filled(32, 1), 0), new ProposalProcedure(1L, account(2), action));
    return GovStateCheckpointCodec.encode(
        GovState.restore(tabled, Map.of(), Map.of()),
        VoteDelegationState.EMPTY,
        OptionalLong.empty(),
        Map.of());
  }

  private static GovAction committee(long num, long den) {
    return new GovAction.UpdateCommittee(
        Optional.empty(),
        List.of(),
        List.of(),
        new UnitInterval(BigInteger.valueOf(num), BigInteger.valueOf(den)));
  }

  @Test
  void ad97_validQuorumsStillDecode() {
    for (long[] q : new long[][] {{0, 1}, {1, 2}, {1, 1}, {2, 3}}) {
      GovStateCheckpointCodec.GovStateCheckpoint c =
          GovStateCheckpointCodec.decode(checkpointWith(committee(q[0], q[1])));
      assertEquals(1, c.gov().tabledProposals().size(), q[0] + "/" + q[1]);
    }
  }

  @Test
  void ad97_corruptQuorumIsRefused() {
    for (long[] q : new long[][] {{1, 0}, {-1, 2}, {3, 2}, {0, 0}, {1, -2}}) {
      byte[] bytes = checkpointWith(committee(q[0], q[1]));
      assertThrows(
          IllegalStateException.class,
          () -> GovStateCheckpointCodec.decode(bytes),
          q[0] + "/" + q[1]);
    }
  }

  @Test
  void ad98_pairedWithdrawalListsStillDecode() {
    byte[] bytes =
        checkpointWith(
            new GovAction.TreasuryWithdrawals(
                List.of(account(3), account(4)), List.of(5L, 6L), 11L, Optional.empty()));
    assertEquals(1, GovStateCheckpointCodec.decode(bytes).gov().tabledProposals().size());
  }

  /**
   * Regression (Wave 3 integrated gate): the accounts-only shape {@code TreasuryWithdrawals(accounts,
   * total)} is what the encoder writes for that constructor, so it must still decode. Refusing it
   * broke every node-app pulser-freeze sidecar round-trip that tables such a proposal.
   */
  @Test
  void ad98_accountsOnlyWithdrawalsStillRoundTrip() {
    byte[] bytes =
        checkpointWith(new GovAction.TreasuryWithdrawals(List.of(account(3), account(4)), 7L));
    GovAction decoded =
        GovStateCheckpointCodec.decode(bytes).gov().tabledProposals().values().iterator().next()
            .action();
    GovAction.TreasuryWithdrawals tw =
        assertInstanceOf(GovAction.TreasuryWithdrawals.class, decoded);
    assertEquals(2, tw.rewardAccounts().size());
    assertEquals(List.of(), tw.coins());
    assertEquals(BigInteger.valueOf(7), tw.totalWithdrawal());
  }

  @Test
  void ad98_unequalWithdrawalListsAreRefused() {
    byte[] bytes =
        checkpointWith(
            new GovAction.TreasuryWithdrawals(
                List.of(account(3), account(4)), List.of(5L), 5L, Optional.empty()));
    assertThrows(IllegalStateException.class, () -> GovStateCheckpointCodec.decode(bytes));
  }
}
