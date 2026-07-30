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

import com.zw3rk.bean.index.CommitteeStateTracker;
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
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression for task #77 (cardanoscan gov action committee accepted ratio). A gov action's {@code
 * votingPower.committee} on {@code /govAction/:x} was an <em>unconditional</em> {@code
 * .nul("committee")} — {@link ScanGovApi} computed the DRep + SPO ratios (#70) but always emitted
 * {@code committee: null}, even though it already held a {@link CommitteeStateTracker} + a
 * current-epoch source (task #69). It now bridges the folded committee as-of the current epoch
 * ({@link com.zw3rk.bean.index.BeanRatifyInputs#committeeStateFrom}) and emits the head-count
 * {@link com.zw3rk.bean.ledger.conway.VoteTally#committeeAcceptedRatio} over the counting
 * members' hot-credential votes.
 *
 * <p>Synthetic ground truth (all fixed by construction, no oracle) — a committee of three, term
 * epoch 500, evaluated as-of epoch 300:
 *
 * <ul>
 *   <li>cold1 → hot1 (authorized, active) votes <b>YES</b>;
 *   <li>cold2 → hot2 (authorized, active) votes <b>NO</b>;
 *   <li>cold3 → hot3 authorizes then <em>resigns</em> — it does not count — votes <b>YES</b>
 *       (ignored).
 * </ul>
 *
 * <p>Hand-counted {@code committeeAcceptedRatio}: counting members are cold1 (YES → yes+total) and
 * cold2 (NO → total only); cold3 is excluded. ⇒ 1/2 = <b>0.500000</b>. This pins: (1) the committee
 * ratio is served (never the old flat {@code null}) when the committee fold + epoch source are
 * wired; (2) a resigned member's vote is excluded; (3) without the committee fold the ratio stays
 * honestly null; (4) the stub registry no longer says the committee ratio is pending #69.
 */
final class Regression_77_GovActionCommitteeAcceptedRatio {

  private final Credential drepA = Credential.keyHash(Fixtures.hash28(0xA0));
  private final Credential s1 = Credential.keyHash(Fixtures.hash28(0x01));
  private final byte[] poolP = Fixtures.hash28(0x70);
  private final Credential cold1 = Credential.keyHash(Fixtures.hash28(0xC1));
  private final Credential cold2 = Credential.keyHash(Fixtures.hash28(0xC2));
  private final Credential cold3 = Credential.keyHash(Fixtures.hash28(0xC3));
  private final Credential hot1 = Credential.keyHash(Fixtures.hash28(0xD1));
  private final Credential hot2 = Credential.keyHash(Fixtures.hash28(0xD2));
  private final Credential hot3 = Credential.keyHash(Fixtures.hash28(0xD3));

  private LedgerAccountingProjection accounting() {
    LedgerState ls = new LedgerState();
    ls.seedPoolVrf(
        new PoolDistribution(
            List.of(new PoolDistribution.PoolStake(poolP, Fixtures.hash32(0x7E), 0L, 0L, 0L)), 0L));
    StakeSnapshot set = new StakeSnapshot(Map.of(s1, 100L), Map.of(s1, poolP));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, set, empty, 300L); // currentEpoch = 300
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
                    new Cert.DelegStaking(
                        s1, new Cert.Delegatee.Vote(new Cert.DRep.Cred(drepA)))))));
    return t;
  }

  private CommitteeStateTracker committeeTracker() {
    LinkedHashMap<Credential, Long> members = new LinkedHashMap<>();
    members.put(cold1, 500L);
    members.put(cold2, 500L);
    members.put(cold3, 500L);
    CommitteeStateTracker t = new CommitteeStateTracker(members, Ratio.of(2, 3));
    t.apply(
        committeeBlock(
            400,
            0xE1,
            1,
            new Cert.AuthHotCommittee(cold1, hot1),
            new Cert.AuthHotCommittee(cold2, hot2),
            new Cert.AuthHotCommittee(cold3, hot3)));
    t.apply(committeeBlock(500, 0xE2, 2, new Cert.ResignColdCommittee(cold3)));
    return t;
  }

  private static IngestBlock committeeBlock(long slot, int hash, long blockNo, Cert... certs) {
    return new IngestBlock(
        Fixtures.point(slot, hash), blockNo, List.of(Fixtures.btxCerts(true, certs)));
  }

  private GovActionId seedLedger(LedgerProjection ledger) {
    ledger.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(
                        0x10, List.of(new Cert.RegDRep(drepA, 500_000L, Optional.empty())))))));
    ProposalProcedure prop =
        new ProposalProcedure(1_000_000L, Fixtures.bytes(29, 0xE0), new GovAction.InfoAction());
    Transaction propTx = Fixtures.txGov(0x30, new TxGovernance(List.of(prop), Map.of()));
    ledger.apply(
        new IngestBlock(Fixtures.point(200, 0xB2), 2, List.of(Fixtures.btxStateEvents(propTx))));
    var projectedAction = ledger.governance().tabledProposals().keySet().iterator().next();
    GovActionId action = new GovActionId(projectedAction.txId(), projectedAction.index());
    // hot1 YES, hot2 NO, hot3 YES (hot3's cold has resigned, so it does not count).
    Map<Voter, Map<GovActionId, Vote>> votes =
        Map.of(
            new Voter(Role.CC_HOT_KEY, hot1.hash()), Map.of(action, Vote.YES),
            new Voter(Role.CC_HOT_KEY, hot2.hash()), Map.of(action, Vote.NO),
            new Voter(Role.CC_HOT_KEY, hot3.hash()), Map.of(action, Vote.YES));
    Transaction voteTx = Fixtures.txGov(0x31, new TxGovernance(List.of(), votes));
    ledger.apply(
        new IngestBlock(Fixtures.point(300, 0xC3), 3, List.of(Fixtures.btxStateEvents(voteTx))));
    return action;
  }

  @Test
  void committeeRatioIsComputedNotFlatNull() {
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
                committeeTracker(),
                () -> 300L,
                accounting));

    String json =
        api.action(
                new com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId(
                    action.txId(), action.index()))
            .orElseThrow();
    // The old bug: committee was always null. Now it carries the head-count accepted ratio.
    assertFalse(json.contains("\"committee\":null"), json);
    // 1/2: cold1 YES + cold2 NO count; cold3 resigned → excluded (its YES is ignored).
    assertTrue(
        json.contains("\"committee\":{\"numerator\":1,\"denominator\":2,\"ratio\":\"0.500000\"}"),
        json);
  }

  @Test
  void withoutTheCommitteeFoldTheRatioStaysNull() {
    LedgerProjection ledger = new LedgerProjection();
    GovActionId action = seedLedger(ledger);
    LedgerAccountingProjection accounting = accounting();
    // Committee tracker present but NO current-epoch source ⇒ cannot evaluate term expiry ⇒ null.
    ScanGovApi noEpoch =
        new ScanGovApi(
            ledger,
            Fixtures.legacyGovernanceQueries(
                ledger,
                tracker(),
                accounting.ledger()::setSnapshotStakeOf,
                committeeTracker(),
                null,
                accounting));
    var neutralAction =
        new com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId(
            action.txId(), action.index());
    assertTrue(noEpoch.action(neutralAction).orElseThrow().contains("\"committee\":null"));

    // No committee tracker at all ⇒ null too.
    ScanGovApi noCommittee =
        new ScanGovApi(
            ledger,
            Fixtures.legacyGovernanceQueries(
                ledger,
                tracker(),
                accounting.ledger()::setSnapshotStakeOf,
                null,
                null,
                accounting));
    assertTrue(noCommittee.action(neutralAction).orElseThrow().contains("\"committee\":null"));
  }

  @Test
  void stubRegistryNoLongerClaimsTheCommitteeRatioIsPending69() {
    String reason = ScanStubs.reason("governance.votingPower");
    assertTrue(reason.contains("committee"), reason);
    assertFalse(reason.contains("pending the enacted"), reason);
  }
}
