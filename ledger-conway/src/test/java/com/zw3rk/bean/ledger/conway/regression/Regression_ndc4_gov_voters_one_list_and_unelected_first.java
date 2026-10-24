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

import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.HOT;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.MEMBER;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.TABLED;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.armed;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.certState;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.committee;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.filled;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.gov;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.hotKey;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.refusal;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.structuredRefusal;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.tx;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * NDC-B4 and NDC-B9 at admission.
 *
 * <p><b>NDC-B4.</b> GOV tests {@code UnelectedCommitteeVoters} before it folds the proposals
 * (cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Gov.hs:478-481} against {@code :568-570};
 * the relays' tag {@code :489-492} against {@code :579-581}), so a transaction that both votes with
 * an unelected hot credential and carries a refusable proposal reports the voters first.
 *
 * <p><b>NDC-B9.</b> Upstream builds one {@code Set Voter} of the unknown committee, DRep and stake
 * pool voters and makes one {@code failOnNonEmpty} ({@code Gov.hs:593-604}; tag {@code :605-616}),
 * so one {@code VotersDoNotExist} lists all three kinds in the {@code Set Voter} order.
 */
final class Regression_ndc4_gov_voters_one_list_and_unelected_first {

  private static final Governance.Voter DREP =
      new Governance.Voter(Governance.Role.DREP_KEY, filled(28, 0x44));
  private static final Governance.Voter POOL =
      new Governance.Voter(Governance.Role.POOL_KEY, filled(28, 0x55));

  private static Governance.TxGovernance votesAndAProposal(Governance.Voter... voters) {
    Map<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> votes =
        new LinkedHashMap<>();
    for (Governance.Voter voter : voters) {
      votes.put(voter, Map.of(TABLED, Governance.Vote.YES));
    }
    return new Governance.TxGovernance(
        List.of(Ndc4CommitteeFixture.proposal(new Governance.GovAction.InfoAction())), votes);
  }

  private static LedgerValidator validator(int major) {
    LedgerValidator v = armed(certState(committee(Map.of(), MEMBER)), gov(), major, true);
    v.pinDRepRegistrations(new CertState.DRepRegistrations(CertState.EMPTY));
    return v;
  }

  // ---- NDC-B4
  // -------------------------------------------------------------------------------------

  /**
   * (+) The proposal's return account is registered nowhere, and so is the voter's authorisation:
   * both would refuse, and the first reported is {@code UnelectedCommitteeVoters}.
   */
  @Test
  void unelectedVotersAreReportedBeforeTheProposalFailure() {
    Transaction both = tx(70, Certificates.NONE, votesAndAProposal(hotKey(HOT)));
    assertEquals("Unelected:[key:1111]", refusal(validator(11), both));
  }

  /**
   * (-) The same proposal without the vote is refused by the proposal rule, so the order above is
   * the reordering and not a lost proposal check.
   */
  @Test
  void theProposalIsStillRefusedOnItsOwn() {
    Transaction proposalOnly =
        tx(
            71,
            Certificates.NONE,
            new Governance.TxGovernance(
                List.of(Ndc4CommitteeFixture.proposal(new Governance.GovAction.InfoAction())),
                Map.of()));
    assertInstanceOf(
        ConwayApplyTxErr.ProposalReturnAccountDoesNotExist.class,
        structuredRefusal(validator(11), proposalOnly).orElseThrow());
  }

  // ---- NDC-B9
  // -------------------------------------------------------------------------------------

  /**
   * (+) One failure lists the unknown committee, DRep and stake-pool voters, in upstream's order.
   */
  @Test
  void committeeDRepAndPoolVotersAreOneVotersDoNotExist() {
    Transaction all =
        tx(
            72,
            Certificates.NONE,
            new Governance.TxGovernance(
                List.of(), voteMap(POOL, DREP, hotKey(HOT)))); // given out of order on purpose
    assertEquals("NoVoter:[0/1111, 2/4444, 4/5555]", refusal(validator(10), all));
  }

  /** (-) A known pool voter is not in the list: only the unknown kinds are reported. */
  @Test
  void aRegisteredPoolVoterIsLeftOut() {
    String poolId = java.util.HexFormat.of().formatHex(POOL.hash());
    LedgerValidator v =
        armed(
            CertState.registeredPools(java.util.Set.of(poolId))
                .withCommittee(committee(Map.of(), MEMBER)),
            gov(),
            10,
            true);
    v.pinDRepRegistrations(new CertState.DRepRegistrations(CertState.EMPTY));
    Transaction all =
        tx(
            73,
            Certificates.NONE,
            new Governance.TxGovernance(List.of(), voteMap(POOL, DREP, hotKey(HOT))));
    assertEquals("NoVoter:[0/1111, 2/4444]", refusal(v, all));
  }

  private static Map<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> voteMap(
      Governance.Voter... voters) {
    Map<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> votes =
        new LinkedHashMap<>();
    for (Governance.Voter voter : voters) {
      votes.put(voter, Map.of(TABLED, Governance.Vote.YES));
    }
    return votes;
  }
}
