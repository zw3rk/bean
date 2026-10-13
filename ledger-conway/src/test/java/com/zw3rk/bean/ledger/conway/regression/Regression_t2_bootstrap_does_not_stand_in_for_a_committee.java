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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.ProposalDiagnostic;
import com.zw3rk.bean.ledger.conway.Ratify;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.DRepVotingThresholds;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.PoolVotingThresholds;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * T2: the bootstrap phase waives the minimum size of the constitutional committee, not the
 * committee. With no committee, no action the committee votes on is ratified, in the bootstrap
 * phase as after it.
 *
 * <p>The rule is {@code votingCommitteeThresholdInternal} (cardano-ledger {@code a8202cd7f3} {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:444-479}), whose threshold for
 * {@code NewConstitution}, {@code HardForkInitiation}, {@code ParameterChange} and {@code
 * TreasuryWithdrawals} is ({@code :461-470}):
 *
 * <pre>{@code
 * threshold =
 *   case committeeThreshold <$> committee of
 *     SJust t
 *       | hardforkConwayBootstrapPhase (pp ^. ppProtocolVersionL)
 *           || activeCommitteeSize >= minSize ->
 *           VotingThreshold t
 *     _ -> NoVotingThreshold
 * }</pre>
 *
 * The bootstrap test is a guard of the {@code SJust} case: {@code SNothing} is {@code
 * NoVotingThreshold} at every protocol version, and that is a committee No ({@code
 * committeeAccepted}, {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:124-127}).
 * With a committee the vote is {@code r == minBound || acceptedRatio >= r} ({@code :128-130}), so a
 * zero threshold accepts. {@code cardano-ledger-conway-1.22.1.0}, the relays' revision, has the
 * same text ({@code Governance/Internal.hs:452-487}, the threshold at {@code :469-478}; {@code
 * Rules/Ratify.hs:124-130}).
 *
 * <p>The reader here took the bootstrap phase as a healthy committee whether or not one existed, so
 * the quorum of zero that an absent committee is stored with was met by an empty tally.
 */
final class Regression_t2_bootstrap_does_not_stand_in_for_a_committee {

  private static final Ratio HALF = Ratio.of(1, 2);

  private static final PoolVotingThresholds PVT =
      new PoolVotingThresholds(HALF, HALF, HALF, HALF, HALF);

  private static final DRepVotingThresholds DVT =
      new DRepVotingThresholds(HALF, HALF, HALF, HALF, HALF, HALF, HALF, HALF, HALF, HALF);

  /** {@code {10: #6.30([1, 10])}}: a change of {@code rho}, the economic group, not security. */
  private static final byte[] RHO_UPDATE = HexFormat.of().parseHex("a1" + "0a" + "d81e82010a");

  private static final byte[] CHANGE_TX = filled(32, 0x01);
  private static final byte[] WITHDRAWAL_TX = filled(32, 0x02);
  private static final GovActionId CHANGE = new GovActionId(CHANGE_TX, 0);
  private static final GovActionId WITHDRAWAL = new GovActionId(WITHDRAWAL_TX, 0);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static GovAction parameterChange() {
    return new GovAction.ParameterChange(Optional.empty(), RHO_UPDATE, Optional.empty());
  }

  private static GovAction withdrawal() {
    return new GovAction.TreasuryWithdrawals(
        List.of(filled(29, 0xE1)), List.of(5L), 5L, Optional.empty());
  }

  /** The four actions the committee votes on. */
  private static List<GovAction> actionsTheCommitteeVotesOn() {
    return List.of(
        withdrawal(),
        parameterChange(),
        new GovAction.NewConstitution(Optional.empty()),
        new GovAction.HardForkInitiation(Optional.empty(), new ProtocolVersion(10, 0)));
  }

  /**
   * The accept rule with the SPO and DRep gates open (both ratios 1), so the committee gate alone
   * decides.
   */
  private static boolean accepted(
      GovAction action,
      Ratio committeeRatio,
      Ratio quorum,
      boolean elected,
      boolean healthy,
      boolean bootstrap) {
    return Ratify.acceptedByEveryone(
        action,
        Ratio.ONE,
        Ratio.ONE,
        committeeRatio,
        DVT,
        PVT,
        quorum,
        elected,
        healthy,
        bootstrap);
  }

  /**
   * A 31-field Conway parameters array at the given protocol major with all-1/2 voting thresholds;
   * every other field {@code i} is the unsigned integer {@code i}.
   */
  private static byte[] pparams(int major) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(major).writeUInt(0); // protocol_version
      } else if (i == 22 || i == 23) {
        int n = i == 22 ? 5 : 10; // pool_voting_thresholds, drep_voting_thresholds
        w.writeArrayHeader(n);
        for (int k = 0; k < n; k++) {
          w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  /** A parameter change and a treasury withdrawal, tabled and voted on by nobody. */
  private static GovState tabled() {
    return GovState.EMPTY
        .applyTx(
            CHANGE_TX,
            new TxGovernance(
                List.of(new ProposalProcedure(0L, filled(29, 0xE0), parameterChange())), Map.of()))
        .applyTx(
            WITHDRAWAL_TX,
            new TxGovernance(
                List.of(new ProposalProcedure(0L, filled(29, 0xE0), withdrawal())), Map.of()));
  }

  /** Nobody votes and nobody holds stake; the committee is the given one; the treasury is 1000. */
  private static Inputs inputs(CommitteeState committee) {
    return new Inputs(
        new DRepStakeDistribution(Map.of()),
        credential -> false,
        List.of(),
        0L,
        committee,
        id -> 1_000L,
        1_000L);
  }

  /** No committee, as a motion of no confidence leaves it: no members, quorum zero. */
  private static CommitteeState noCommittee() {
    return new CommitteeState(List.of(), Ratio.ZERO, false, false);
  }

  /** The defect: with no committee, the bootstrap phase passed the committee gate at quorum 0. */
  @Test
  void inBootstrapNoActionPassesAnAbsentCommittee() {
    for (GovAction action : actionsTheCommitteeVotesOn()) {
      assertFalse(
          accepted(action, Ratio.ZERO, Ratio.ZERO, false, false, true),
          action.getClass().getSimpleName());
    }
  }

  /**
   * The same through the boundary: at protocol major 9 with no committee, a parameter change and a
   * treasury withdrawal nobody voted on are not enacted and the served parameters do not move.
   */
  @Test
  void inBootstrapNothingIsEnactedWithoutACommittee() {
    byte[] entering = pparams(9);

    RatifyLoop.Outcome outcome =
        GovernanceEnactment.enactForEpoch(
            tabled(), entering, GovRelation.ROOT, 100, inputs(noCommittee()));

    assertEquals(List.of(), outcome.enactedIds());
    assertArrayEquals(entering, outcome.pparams());
  }

  /** The diagnostic judges by the same rule: the committee gate is closed, so nothing accepts. */
  @Test
  void theDiagnosticReportsTheCommitteeGateClosedWithoutACommittee() {
    List<ProposalDiagnostic> diagnostics =
        GovernanceEnactment.explain(tabled(), pparams(9), GovRelation.ROOT, inputs(noCommittee()));

    assertEquals(2, diagnostics.size());
    for (ProposalDiagnostic d : diagnostics) {
      assertFalse(d.committeeOk(), d.action());
      assertFalse(d.accept(), d.action());
    }
  }

  /**
   * The valid neighbour, the waiver itself: in the bootstrap phase a committee below its minimum
   * size votes with its quorum.
   */
  @Test
  void inBootstrapACommitteeBelowItsMinimumSizeVotesWithItsQuorum() {
    Ratio quorum = Ratio.of(2, 3);
    for (GovAction action : actionsTheCommitteeVotesOn()) {
      String name = action.getClass().getSimpleName();
      assertTrue(accepted(action, Ratio.of(2, 3), quorum, true, false, true), name);
      assertFalse(accepted(action, HALF, quorum, true, false, true), name);
      // After the bootstrap phase the same committee is too small to vote.
      assertFalse(accepted(action, Ratio.ONE, quorum, true, false, false), name);
    }
  }

  /**
   * The valid neighbour: a committee that exists with no members and a zero threshold, which a
   * genesis may define (the genesis committee is {@code SJust} whatever it holds, {@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/Translation.hs:177} at {@code a8202cd7f3}, {@code
   * :174} at {@code cardano-ledger-conway-1.22.1.0}). Its zero threshold accepts ({@code r ==
   * minBound}), so in the bootstrap phase the tabled parameter change and withdrawal are enacted.
   */
  @Test
  void inBootstrapAnEmptyCommitteeWithAZeroQuorumStillAccepts() {
    for (GovAction action : actionsTheCommitteeVotesOn()) {
      assertTrue(
          accepted(action, Ratio.ZERO, Ratio.ZERO, true, false, true),
          action.getClass().getSimpleName());
    }

    CommitteeState emptyButElected = new CommitteeState(List.of(), Ratio.ZERO, true, false);
    RatifyLoop.Outcome outcome =
        GovernanceEnactment.enactForEpoch(
            tabled(), pparams(9), GovRelation.ROOT, 100, inputs(emptyButElected));

    assertEquals(List.of(CHANGE, WITHDRAWAL), outcome.enactedIds());
  }

  /** The valid neighbour: after the bootstrap phase an absent committee passed nothing before. */
  @Test
  void afterBootstrapAnAbsentCommitteePassesNothing() {
    for (GovAction action : actionsTheCommitteeVotesOn()) {
      assertFalse(
          accepted(action, Ratio.ZERO, Ratio.ZERO, false, false, false),
          action.getClass().getSimpleName());
    }
  }

  /**
   * The valid neighbour: the committee does not vote on a motion of no confidence or on its own
   * replacement ({@code NoVotingAllowed}, {@code Internal.hs:453-454}), so neither needs one.
   */
  @Test
  void theCommitteeGateStaysOpenForActionsItDoesNotVoteOn() {
    for (boolean bootstrap : new boolean[] {true, false}) {
      assertTrue(
          accepted(
              new GovAction.NoConfidence(Optional.empty()),
              Ratio.ZERO,
              Ratio.ZERO,
              false,
              false,
              bootstrap));
      assertTrue(
          accepted(
              new GovAction.UpdateCommittee(Optional.empty()),
              Ratio.ZERO,
              Ratio.ZERO,
              false,
              false,
              bootstrap));
    }
  }
}
