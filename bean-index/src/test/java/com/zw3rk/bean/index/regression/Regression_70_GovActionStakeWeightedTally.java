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
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.GovernanceStateTracker;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.http.scan.ScanGovApi;
import com.zw3rk.bean.index.http.scan.ScanStubs;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression for task #70 (cardanoscan gov action per-action stake-weighted RATIFY tally). A gov
 * action's {@code votingPower} on {@code /govAction/:x} was an <em>unconditional</em> null stub
 * ({@code ScanStubs.nul(o, "votingPower")}) — the stake-weighted per-body tally was never computed
 * even though ledger-conway carried the full engine and #68 landed {@link
 * com.zw3rk.bean.index.BeanRatifyInputs}. {@link ScanGovApi} now assembles the ratify inputs
 * from the vote-delegation graph + the accounting set-snapshot / per-pool set stake and emits the
 * <b>DRep + SPO</b> accepted ratios ({@code VoteTally}).
 *
 * <p>Synthetic ground truth (all fixed by construction, no oracle):
 *
 * <ul>
 *   <li>set-snapshot stake — s1=300 (→pool P, DRep A), s2=100 (→pool Q, DRep B), s3=100 (→pool Q,
 *       DRep C);
 *   <li>votes — DRep A YES, DRep B ABSTAIN, pool P YES (DRep C + pool Q do not vote).
 * </ul>
 *
 * <p>Hand-computed {@code VoteTally}:
 *
 * <ul>
 *   <li>DRep: A(300) YES → yes+total; B(100) ABSTAIN → removed entirely; C(100) did not vote →
 *       total only ⇒ 300/400 = <b>3/4</b>;
 *   <li>SPO (past bootstrap): P(300) YES → yes; Q(200) did not vote → default No, denominator only
 *       ⇒ 300/500 = <b>3/5</b>.
 * </ul>
 *
 * This pins: (1) the tally is computed (never the old flat null) when the graph + accounting are
 * wired, and equals the hand-computed ratios (the ABSTAIN stake is removed from the DRep total);
 * (2) the stub registry no longer claims the per-action tally is out of the accounting scope.
 */
final class Regression_70_GovActionStakeWeightedTally {

  private final Credential drepA = Credential.keyHash(Fixtures.hash28(0xA0));
  private final Credential drepB = Credential.keyHash(Fixtures.hash28(0xB0));
  private final Credential drepC = Credential.keyHash(Fixtures.hash28(0xC0));
  private final Credential s1 = Credential.keyHash(Fixtures.hash28(0x01));
  private final Credential s2 = Credential.keyHash(Fixtures.hash28(0x02));
  private final Credential s3 = Credential.keyHash(Fixtures.hash28(0x03));
  private final byte[] poolP = Fixtures.hash28(0x70);
  private final byte[] poolQ = Fixtures.hash28(0x71);

  private LedgerAccountingProjection accounting() {
    LedgerState ls = new LedgerState();
    ls.seedPoolVrf(
        new PoolDistribution(
            List.of(
                new PoolDistribution.PoolStake(poolP, Fixtures.hash32(0x7E), 0L, 0L, 0L),
                new PoolDistribution.PoolStake(poolQ, Fixtures.hash32(0x7F), 0L, 0L, 0L)),
            0L));
    StakeSnapshot set =
        new StakeSnapshot(
            Map.of(s1, 300L, s2, 100L, s3, 100L), Map.of(s1, poolP, s2, poolQ, s3, poolQ));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, set, empty, 42L);
    return new LedgerAccountingProjection(ls, slot -> slot / 100L, 45_000_000_000_000_000L, 8);
  }

  private GovernanceStateTracker tracker() {
    GovernanceStateTracker t = new GovernanceStateTracker();
    t.apply(
        new IngestBlock(
            Fixtures.point(150, 0xD1),
            1,
            List.of(
                Fixtures.btxCerts(
                    true,
                    new Cert.DelegStaking(s1, new Cert.Delegatee.Vote(new Cert.DRep.Cred(drepA))),
                    new Cert.DelegStaking(s2, new Cert.Delegatee.Vote(new Cert.DRep.Cred(drepB))),
                    new Cert.DelegStaking(
                        s3, new Cert.Delegatee.Vote(new Cert.DRep.Cred(drepC)))))));
    return t;
  }

  private GovActionId seedLedger(LedgerProjection ledger) {
    ledger.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(
                        0x10,
                        List.of(
                            new Cert.RegDRep(drepA, 500_000L, Optional.empty()),
                            new Cert.RegDRep(drepB, 500_000L, Optional.empty()),
                            new Cert.RegDRep(drepC, 500_000L, Optional.empty())))))));
    ProposalProcedure prop =
        new ProposalProcedure(1_000_000L, Fixtures.bytes(29, 0xE0), new GovAction.InfoAction());
    Transaction propTx = Fixtures.txGov(0x30, new TxGovernance(List.of(prop), Map.of()));
    ledger.apply(
        new IngestBlock(Fixtures.point(200, 0xB2), 2, List.of(Fixtures.btxStateEvents(propTx))));
    var projectedAction = ledger.governance().tabledProposals().keySet().iterator().next();
    GovActionId action = new GovActionId(projectedAction.txId(), projectedAction.index());
    Map<Voter, Map<GovActionId, Vote>> votes =
        Map.of(
            new Voter(Role.DREP_KEY, drepA.hash()), Map.of(action, Vote.YES),
            new Voter(Role.DREP_KEY, drepB.hash()), Map.of(action, Vote.ABSTAIN),
            new Voter(Role.POOL_KEY, poolP), Map.of(action, Vote.YES));
    Transaction voteTx = Fixtures.txGov(0x31, new TxGovernance(List.of(), votes));
    ledger.apply(
        new IngestBlock(Fixtures.point(300, 0xC3), 3, List.of(Fixtures.btxStateEvents(voteTx))));
    return action;
  }

  @Test
  void perActionTallyIsComputedNotFlatNull() {
    LedgerProjection ledger = new LedgerProjection();
    GovActionId action = seedLedger(ledger);
    LedgerAccountingProjection accounting = accounting();
    ScanGovApi api =
        new ScanGovApi(
            ledger,
            Fixtures.legacyGovernanceQueries(
                ledger,
                tracker(),
                accounting.ledger()::setSnapshotStakeOf,
                null,
                null,
                accounting));

    String json =
        api.action(
                new com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId(
                    action.txId(), action.index()))
            .orElseThrow();
    // The old bug: votingPower was always null. Now it carries the stake-weighted tally.
    assertFalse(json.contains("\"votingPower\":null"), json);
    // DRep 300/400 → 3/4 (B's ABSTAIN stake removed from the total, not counted as a No).
    assertTrue(
        json.contains("\"drep\":{\"numerator\":3,\"denominator\":4,\"ratio\":\"0.750000\"}"), json);
    // SPO 300/500 → 3/5 (Q's non-vote defaults to No, staying in the denominator).
    assertTrue(
        json.contains("\"spo\":{\"numerator\":3,\"denominator\":5,\"ratio\":\"0.600000\"}"), json);
  }

  @Test
  void stubRegistryDocumentsTheServedPerActionTally() {
    // The reason no longer says the per-action tally is out of scope; it now cites /govAction.
    String reason = ScanStubs.reason("governance.votingPower");
    assertTrue(reason.contains("/govAction"), reason);
    assertFalse(reason.contains("out of the accounting scope"), reason);
  }
}
