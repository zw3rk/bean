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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.CommitteeStateTracker;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.GovernanceStateTracker;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.http.scan.ScanGovApi;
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
 * {@link ScanGovApi} serving a gov action's per-action stake-weighted RATIFY tally (task #70): the
 * DRep + SPO accepted ratios on {@code /govAction/:x}'s {@code votingPower}, assembled from the
 * vote-delegation graph + the ledger set-snapshot / per-pool set stake via {@code BeanRatifyInputs
 * → VoteTally}. Synthetic ground truth: every staker's set-snapshot stake, its pool delegation and
 * its DRep vote-delegation are fixed by construction, so the expected accepted ratios are
 * hand-computable and asserted without any oracle.
 *
 * <p>The scenario:
 *
 * <ul>
 *   <li>set-snapshot stake — s1=100 (→pool P), s2=250 (→pool Q), s3=150 (→pool P);
 *   <li>vote-delegation — s1,s2 → DRep A, s3 → DRep B (both A,B registered);
 *   <li>votes on the action — DRep A votes YES, pool P votes YES (B and Q do not vote).
 * </ul>
 *
 * <p>Hand-computed {@link com.zw3rk.bean.ledger.conway.VoteTally#dRepAcceptedRatio}/{@code
 * spoAcceptedRatio}:
 *
 * <ul>
 *   <li>DRep: A(350) votes YES → yes+total; B(150) did not vote → total only ⇒ 350/500 =
 *       <b>7/10</b>;
 *   <li>SPO (past bootstrap): P(250) votes YES → yes; Q(250) did not vote → default No, denominator
 *       only ⇒ 250/500 = <b>1/2</b>.
 * </ul>
 */
final class ScanGovActionTallyTest {

  // DRep credentials.
  private final Credential drepA = Credential.keyHash(Fixtures.hash28(0xA0));
  private final Credential drepB = Credential.keyHash(Fixtures.hash28(0xB0));
  // Stake credentials (the vote-delegators).
  private final Credential s1 = Credential.keyHash(Fixtures.hash28(0x01));
  private final Credential s2 = Credential.keyHash(Fixtures.hash28(0x02));
  private final Credential s3 = Credential.keyHash(Fixtures.hash28(0x03));
  // Pool ids + their VRF key hashes.
  private final byte[] poolP = Fixtures.hash28(0x70);
  private final byte[] poolQ = Fixtures.hash28(0x71);
  private final byte[] vrfP = Fixtures.hash32(0x7E);
  private final byte[] vrfQ = Fixtures.hash32(0x7F);
  // Committee cold/hot credentials (task #77).
  private final Credential cold1 = Credential.keyHash(Fixtures.hash28(0xC1));
  private final Credential cold2 = Credential.keyHash(Fixtures.hash28(0xC2));
  private final Credential cold3 = Credential.keyHash(Fixtures.hash28(0xC3));
  private final Credential hot1 = Credential.keyHash(Fixtures.hash28(0xD1));
  private final Credential hot2 = Credential.keyHash(Fixtures.hash28(0xD2));
  private final Credential hot3 = Credential.keyHash(Fixtures.hash28(0xD3));

  /** The accounting projection: set-snapshot stake (DRep weight) + per-pool set stake (SPO). */
  private LedgerAccountingProjection accounting() {
    LedgerState ls = new LedgerState();
    // Register both pools' VRF keys so the set-snapshot distribution carries them.
    ls.seedPoolVrf(
        new PoolDistribution(
            List.of(
                new PoolDistribution.PoolStake(poolP, vrfP, 0L, 0L, 0L),
                new PoolDistribution.PoolStake(poolQ, vrfQ, 0L, 0L, 0L)),
            0L));
    // The `set` snapshot (2nd arg) is the ratification weight: stake + pool delegation.
    StakeSnapshot set =
        new StakeSnapshot(
            Map.of(s1, 100L, s2, 250L, s3, 150L), Map.of(s1, poolP, s2, poolQ, s3, poolP));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, set, empty, 300L); // currentEpoch = 300
    return new LedgerAccountingProjection(ls, slot -> slot / 100L, 45_000_000_000_000_000L, 8);
  }

  /** A tracker with s1,s2 vote-delegated to DRep A and s3 to DRep B. */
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
                    new Cert.DelegStaking(s2, new Cert.Delegatee.Vote(new Cert.DRep.Cred(drepA))),
                    new Cert.DelegStaking(
                        s3, new Cert.Delegatee.Vote(new Cert.DRep.Cred(drepB)))))));
    return t;
  }

  /**
   * A ledger with DReps A,B registered, an InfoAction proposal tabled, and DRep A + pool P voting
   * YES on it. Returns the tabled action's id (populated by side-effect on {@code ledger}).
   */
  private GovActionId seedLedger(LedgerProjection ledger) {
    // Block 1: register both DReps.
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
                            new Cert.RegDRep(drepB, 500_000L, Optional.empty())))))));
    // Block 2: table an InfoAction proposal. Its GovActionId is (propTx.txId(), 0).
    ProposalProcedure prop =
        new ProposalProcedure(1_000_000L, Fixtures.bytes(29, 0xE0), new GovAction.InfoAction());
    Transaction propTx = Fixtures.txGov(0x30, new TxGovernance(List.of(prop), Map.of()));
    ledger.apply(
        new IngestBlock(Fixtures.point(200, 0xB2), 2, List.of(Fixtures.btxStateEvents(propTx))));
    var projectedAction = ledger.governance().tabledProposals().keySet().iterator().next();
    GovActionId action = new GovActionId(projectedAction.txId(), projectedAction.index());
    // Block 3: DRep A votes YES, pool P votes YES (B and Q abstain from voting).
    Map<Voter, Map<GovActionId, Vote>> votes =
        Map.of(
            new Voter(Role.DREP_KEY, drepA.hash()), Map.of(action, Vote.YES),
            new Voter(Role.POOL_KEY, poolP), Map.of(action, Vote.YES));
    Transaction voteTx = Fixtures.txGov(0x31, new TxGovernance(List.of(), votes));
    ledger.apply(
        new IngestBlock(Fixtures.point(300, 0xC3), 3, List.of(Fixtures.btxStateEvents(voteTx))));
    return action;
  }

  @Test
  void servesStakeWeightedDRepAndSpoAcceptedRatios() {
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

    String json = api.action(neutral(action)).orElseThrow();
    // DRep accepted ratio 350/500 → reduced 7/10 (A yes, B non-voting counts as No).
    assertTrue(
        json.contains("\"drep\":{\"numerator\":7,\"denominator\":10,\"ratio\":\"0.700000\"}"),
        json);
    // SPO accepted ratio 250/500 → reduced 1/2 (P yes, Q non-voting default No stays in
    // denominator).
    assertTrue(
        json.contains("\"spo\":{\"numerator\":1,\"denominator\":2,\"ratio\":\"0.500000\"}"), json);
    // No committee fold wired here (4-arg constructor) ⇒ committee ratio honestly null (task #77
    // serves it only when the CommitteeStateTracker + current-epoch source are wired).
    assertTrue(json.contains("\"committee\":null"), json);
    // The raw NO/YES/ABSTAIN head counts are preserved alongside: A yes + P yes = 2 yes.
    assertTrue(json.contains("\"tally\":{\"yes\":2,\"no\":0,\"abstain\":0}"), json);
  }

  @Test
  void withoutAccountingTheTallyStaysStubbed() {
    LedgerProjection ledger = new LedgerProjection();
    GovActionId action = seedLedger(ledger);
    // Tracker present but no accounting projection → honest null stub (cannot weight without
    // stake).
    ScanGovApi noAccounting =
        new ScanGovApi(
            ledger, Fixtures.legacyGovernanceQueries(ledger, tracker(), null, null, null, null));
    String json = noAccounting.action(neutral(action)).orElseThrow();
    assertTrue(json.contains("\"votingPower\":null"), json);
    // The raw counts are still served.
    assertTrue(json.contains("\"tally\":{\"yes\":2,\"no\":0,\"abstain\":0}"), json);

    // No tracker either (the default single-arg constructor path) → still null.
    ScanGovApi bare = new ScanGovApi(ledger);
    assertTrue(bare.action(neutral(action)).orElseThrow().contains("\"votingPower\":null"));
  }

  // ---- committee accepted ratio (task #77) ----------------------------------------------------

  /**
   * A committee of three (term epoch 500, quorum 2/3) evaluated as-of epoch 300: cold1→hot1 and
   * cold2→hot2 are authorized, cold3→hot3 authorizes then resigns (stops counting). Folds the
   * auth/resign certs exactly like production.
   */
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

  /**
   * Seed the ledger with the DRep/proposal scaffolding <em>and</em> committee (CC_HOT) votes on the
   * action: DRep A YES, pool P YES, hot1 YES, hot2 NO, hot3 YES. Returns the tabled action's id.
   */
  private GovActionId seedLedgerWithCommitteeVotes(LedgerProjection ledger) {
    // Block 1: register both DReps.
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
                            new Cert.RegDRep(drepB, 500_000L, Optional.empty())))))));
    // Block 2: table an InfoAction proposal.
    ProposalProcedure prop =
        new ProposalProcedure(1_000_000L, Fixtures.bytes(29, 0xE0), new GovAction.InfoAction());
    Transaction propTx = Fixtures.txGov(0x30, new TxGovernance(List.of(prop), Map.of()));
    ledger.apply(
        new IngestBlock(Fixtures.point(200, 0xB2), 2, List.of(Fixtures.btxStateEvents(propTx))));
    var projectedAction = ledger.governance().tabledProposals().keySet().iterator().next();
    GovActionId action = new GovActionId(projectedAction.txId(), projectedAction.index());
    // Block 3: DRep A + pool P vote YES; committee hot1 YES, hot2 NO, hot3 YES (hot3 resigned).
    Map<Voter, Map<GovActionId, Vote>> votes =
        Map.of(
            new Voter(Role.DREP_KEY, drepA.hash()), Map.of(action, Vote.YES),
            new Voter(Role.POOL_KEY, poolP), Map.of(action, Vote.YES),
            new Voter(Role.CC_HOT_KEY, hot1.hash()), Map.of(action, Vote.YES),
            new Voter(Role.CC_HOT_KEY, hot2.hash()), Map.of(action, Vote.NO),
            new Voter(Role.CC_HOT_KEY, hot3.hash()), Map.of(action, Vote.YES));
    Transaction voteTx = Fixtures.txGov(0x31, new TxGovernance(List.of(), votes));
    ledger.apply(
        new IngestBlock(Fixtures.point(300, 0xC3), 3, List.of(Fixtures.btxStateEvents(voteTx))));
    return action;
  }

  @Test
  void servesCommitteeAcceptedRatioOverCountingMembers() {
    LedgerProjection ledger = new LedgerProjection();
    GovActionId action = seedLedgerWithCommitteeVotes(ledger);
    LedgerAccountingProjection accounting = accounting(); // currentEpoch = 300
    // Fullest wiring: the committee fold + the current-epoch source (300) alongside the accounting.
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

    String json = api.action(neutral(action)).orElseThrow();
    // DRep + SPO ratios unchanged by the committee votes (7/10, 1/2).
    assertTrue(
        json.contains("\"drep\":{\"numerator\":7,\"denominator\":10,\"ratio\":\"0.700000\"}"),
        json);
    assertTrue(
        json.contains("\"spo\":{\"numerator\":1,\"denominator\":2,\"ratio\":\"0.500000\"}"), json);
    // Committee accepted ratio = active-hot yes / active-hot total: cold1 YES + cold2 NO count
    // (cold3 resigned → ignored) ⇒ 1/2. Hand-counted, no oracle.
    assertTrue(
        json.contains("\"committee\":{\"numerator\":1,\"denominator\":2,\"ratio\":\"0.500000\"}"),
        json);
    // Raw head counts span every body: DRep A + pool P + hot1 + hot3 = 4 yes, hot2 = 1 no.
    assertTrue(json.contains("\"tally\":{\"yes\":4,\"no\":1,\"abstain\":0}"), json);
  }

  @Test
  void withoutTheCommitteeFoldTheCommitteeRatioStaysNull() {
    LedgerProjection ledger = new LedgerProjection();
    GovActionId action = seedLedgerWithCommitteeVotes(ledger);
    LedgerAccountingProjection accounting = accounting();
    // Graph + accounting wired but NO committee tracker → DRep/SPO served, committee honestly null.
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

    String json = api.action(neutral(action)).orElseThrow();
    assertTrue(
        json.contains("\"drep\":{\"numerator\":7,\"denominator\":10,\"ratio\":\"0.700000\"}"),
        json);
    assertTrue(json.contains("\"committee\":null"), json);
  }

  private static com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId neutral(
      GovActionId action) {
    return new com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId(
        action.txId(), action.index());
  }
}
