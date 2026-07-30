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
package com.zw3rk.bean.index.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Proposal;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Role;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Vote;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Voter;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** JSON parity over the complete neutral governance domain. */
final class LedgerEntityApiGovernanceParityTest {

  @Test
  void rendersAllSevenActionsAllFiveRolesAndTreasuryDerivedTotal() {
    byte[] shared = Fixtures.hash28(0x44);
    List<LedgerGovernanceProjection.GovernanceAction> actions =
        List.of(
            new LedgerGovernanceProjection.ParameterChange(
                Optional.empty(), new byte[] {(byte) 0xa0}, Optional.empty()),
            new LedgerGovernanceProjection.HardForkInitiation(
                Optional.empty(), new LedgerGovernanceProjection.ProtocolVersion(10, 2)),
            new LedgerGovernanceProjection.TreasuryWithdrawals(
                List.of(
                    new LedgerGovernanceProjection.Withdrawal(Fixtures.bytes(29, 0x31), 4),
                    new LedgerGovernanceProjection.Withdrawal(Fixtures.bytes(29, 0x32), 6)),
                Optional.empty()),
            new LedgerGovernanceProjection.NoConfidence(Optional.empty()),
            new LedgerGovernanceProjection.UpdateCommittee(
                Optional.empty(),
                List.of(new Credential(false, Fixtures.hash28(0x51))),
                List.of(
                    new LedgerGovernanceProjection.CommitteeMember(
                        new Credential(true, Fixtures.hash28(0x52)), 900)),
                new LedgerGovernanceProjection.Rational(BigInteger.ONE, BigInteger.TWO)),
            new LedgerGovernanceProjection.NewConstitution(
                Optional.empty(), Optional.empty(), Optional.empty()),
            new LedgerGovernanceProjection.InfoAction());
    Map<ActionId, Proposal> proposals = new LinkedHashMap<>();
    for (int index = 0; index < actions.size(); index++) {
      ActionId id = new ActionId(Fixtures.txId(0x10 + index), index);
      proposals.put(
          id,
          new Proposal(
              id,
              1_000_000L + index,
              Fixtures.bytes(29, 0x70 + index),
              actions.get(index),
              Optional.empty()));
    }
    ActionId voted = proposals.keySet().iterator().next();
    Map<Voter, Vote> allRoles = new LinkedHashMap<>();
    for (Role role : Role.values()) {
      allRoles.put(
          new Voter(role, role == Role.DREP_KEY || role == Role.DREP_SCRIPT
              ? shared
              : Fixtures.hash28(0x60 + role.ordinal())),
          Vote.values()[role.ordinal() % Vote.values().length]);
    }
    LedgerProjection ledger =
        Fixtures.neutralGovernanceLedger(
            new LedgerProjection.GovernanceState(proposals, Map.of(voted, allRoles)),
            Set.of(new Credential(false, shared), new Credential(true, shared)));
    LedgerEntityApi api = new LedgerEntityApi(ledger);

    String proposalJson = api.govProposals();
    for (String type :
        List.of(
            "parameter_change",
            "hard_fork_initiation",
            "treasury_withdrawals",
            "no_confidence",
            "update_committee",
            "new_constitution",
            "info_action")) {
      assertTrue(proposalJson.contains("\"type\":\"" + type + "\""), proposalJson);
    }
    assertTrue(proposalJson.contains("\"total_withdrawal\":10"), proposalJson);
    assertTrue(proposalJson.contains("\"withdrawal_count\":2"), proposalJson);

    String votes = api.govVotes();
    for (Role role : Role.values()) {
      assertTrue(votes.contains("\"voter_role\":\"" + role.name().toLowerCase() + "\""), votes);
    }
    String keyDrepVotes = api.drepVotes(shared).orElseThrow();
    assertEquals(1, occurrences(keyDrepVotes, "\"vote\""), keyDrepVotes);
    assertTrue(keyDrepVotes.contains("\"voter_role\":\"drep_key\""), keyDrepVotes);
  }

  private static int occurrences(String value, String needle) {
    int count = 0;
    for (int at = value.indexOf(needle); at >= 0; at = value.indexOf(needle, at + 1)) {
      count++;
    }
    return count;
  }
}
