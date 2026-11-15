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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.SpoStake;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyLoop.CommitteeStatus;
import com.zw3rk.bean.ledger.conway.RatifyLoop.Proposal;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.DRepVotingThresholds;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.PoolVotingThresholds;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteTally;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>T18</b>: RATIFY judged every proposal of a pass against the committee health
 * computed before the pass. A {@code ParameterChange} that raised {@code committeeMinSize} above
 * the number of active members therefore left the committee "healthy" for the proposals behind it,
 * which were enacted on its quorum.
 *
 * <p>Upstream (cardano-ledger {@code a8202cd7f3}, {@code Conway/Governance/Internal.hs:433-442,
 * 452-479}; the same text at {@code :441-450, 460-487} in {@code cardano-ledger-conway-1.22.1.0}):
 *
 * <pre>{@code
 * votingCommitteeThreshold currentEpoch ratifyState committeeState =
 *   toRatifyVotingThreshold . votingCommitteeThresholdInternal currentEpoch pp committee committeeState
 *   where
 *     committee = ratifyState ^. rsEnactStateL . ensCommitteeL
 *     pp = ratifyState ^. rsEnactStateL . ensCurPParamsL
 *
 * votingCommitteeThresholdInternal currentEpoch pp committee (CommitteeState hotKeys) = \case
 *   ...
 *   ParameterChange {} -> threshold
 *   TreasuryWithdrawals {} -> threshold
 *   where
 *     threshold =
 *       case committeeThreshold <$> committee of
 *         SJust t
 *           | hardforkConwayBootstrapPhase (pp ^. ppProtocolVersionL)
 *               || activeCommitteeSize >= minSize ->
 *               VotingThreshold t
 *         _ -> NoVotingThreshold
 *     minSize = pp ^. ppCommitteeMinSizeL
 *     isActive coldKey validUntil =
 *       case Map.lookup coldKey hotKeys of
 *         Just (CommitteeMemberResigned _) -> False
 *         Just _ -> currentEpoch <= validUntil
 *         Nothing -> False
 *     activeCommitteeSize =
 *       fromIntegral . Map.size . Map.filterWithKey isActive $ foldMap' committeeMembers committee
 * }</pre>
 *
 * {@code pp} is the enact state's {@code ensCurPParams}, which the RATIFY rule threads from one
 * proposal to the next ({@code Conway/Rules/Ratify.hs:343-352} in both), so {@code minSize} is the
 * value the previous enactment left; {@code SNothing} from this function is a committee No ({@code
 * Ratify.hs:124-127}). {@code ParameterChange} is priority 4 and not delaying, {@code
 * TreasuryWithdrawals} is priority 5 ({@code Internal.hs:534-541} at the pin, {@code :542-549} in
 * the release), so a withdrawal is always judged after the parameter changes of its pass.
 */
final class Regression_t18_committee_health_follows_enacted_min_size {

  private static final int COMMITTEE_MIN_SIZE_KEY = 27; // update key; pparams idx 24
  private static final int COMMITTEE_MIN_SIZE_INDEX = 24;

  private static final byte[] DREP = f(28, 0xD1);
  private static final byte[] POOL = f(28, 0xB1);
  private static final byte[] HOT_1 = f(28, 0xC1);
  private static final byte[] HOT_2 = f(28, 0xC2);
  private static final byte[] HOT_3 = f(28, 0xC3);

  private static final byte[] CHANGE_TX = f(32, 0x01);
  private static final byte[] WITHDRAWAL_TX = f(32, 0x02);
  private static final GovActionId CHANGE = new GovActionId(CHANGE_TX, 0);
  private static final GovActionId WITHDRAWAL = new GovActionId(WITHDRAWAL_TX, 0);

  private static byte[] f(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A 31-field Conway PParams array: the given protocol major, all-1/2 voting thresholds, and
   * {@code committeeMinSize} at idx 24.
   */
  private static byte[] pparams(int major, long committeeMinSize) {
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
      } else if (i == COMMITTEE_MIN_SIZE_INDEX) {
        w.writeUInt(committeeMinSize);
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  private static long committeeMinSizeOf(byte[] pparams) {
    CborReader r = new CborReader(MemorySegment.ofArray(pparams));
    r.readArrayHeader();
    for (int i = 0; i < COMMITTEE_MIN_SIZE_INDEX; i++) {
      r.skipValue();
    }
    return r.readUInt();
  }

  private static GovAction parameterChange(int key, long value) {
    byte[] update =
        new CborWriter().writeMapHeader(1).writeUInt(key).writeUInt(value).toByteArray();
    return new GovAction.ParameterChange(Optional.empty(), update, Optional.empty());
  }

  private static GovAction withdrawal() {
    return new GovAction.TreasuryWithdrawals(
        List.of(f(29, 0xE1)), List.of(100L), 100L, Optional.empty());
  }

  /** Three seated members that count: a hot key each, not resigned, term not expired. */
  private static List<CommitteeMember> threeActive() {
    return List.of(
        new CommitteeMember(Optional.of(Credential.keyHash(HOT_1)), true),
        new CommitteeMember(Optional.of(Credential.keyHash(HOT_2)), true),
        new CommitteeMember(Optional.of(Credential.keyHash(HOT_3)), true));
  }

  /**
   * The inputs a production builder hands over: {@code healthy} is the verdict against the pparams
   * ENTERING the boundary ({@code elected && active >= committeeMinSize}).
   */
  private static Inputs inputs(List<CommitteeMember> members, long enteringMinSize) {
    long active = members.stream().filter(m -> m.active() && m.hotCredential().isPresent()).count();
    return new Inputs(
        new DRepStakeDistribution(Map.of(new DRep.Credentialed(Credential.keyHash(DREP)), 1_000L)),
        c -> false, // no DRep is expired
        List.of(new SpoStake(Credential.keyHash(POOL), 1_000L, VoteTally.DefaultVote.NO)),
        1_000L,
        new CommitteeState(members, Ratio.of(1, 2), true, active >= enteringMinSize),
        actionId -> 1_000L, // expires long after this boundary
        1_000_000L); // the treasury covers the withdrawal
  }

  /** Table {@code change} then the withdrawal; every DRep, pool and member votes Yes on both. */
  private static GovState tabledAndUnanimous(GovAction change) {
    Map<GovActionId, Vote> both = new LinkedHashMap<>();
    both.put(CHANGE, Vote.YES);
    both.put(WITHDRAWAL, Vote.YES);
    Map<Voter, Map<GovActionId, Vote>> votes = new LinkedHashMap<>();
    votes.put(new Voter(Role.DREP_KEY, DREP), both);
    votes.put(new Voter(Role.POOL_KEY, POOL), both);
    for (byte[] hot : List.of(HOT_1, HOT_2, HOT_3)) {
      votes.put(new Voter(Role.CC_HOT_KEY, hot), both);
    }
    return GovState.EMPTY
        .applyTx(
            CHANGE_TX,
            new TxGovernance(List.of(new ProposalProcedure(0L, f(29, 0xE0), change)), Map.of()))
        .applyTx(
            WITHDRAWAL_TX,
            new TxGovernance(
                List.of(new ProposalProcedure(0L, f(29, 0xE0), withdrawal())), Map.of()))
        .applyTx(f(32, 0x03), new TxGovernance(List.of(), votes));
  }

  private static RatifyLoop.Outcome enact(
      GovAction change, int major, long enteringMinSize, List<CommitteeMember> members) {
    return GovernanceEnactment.enactForEpoch(
        tabledAndUnanimous(change),
        pparams(major, enteringMinSize),
        GovRelation.ROOT,
        100,
        inputs(members, enteringMinSize));
  }

  @Test
  void aMinSizeRaisedAboveTheActiveCountGatesTheWithdrawalBehindIt() {
    // Three active members meet the entering minimum of 3 and enact the change to 5. The
    // withdrawal is judged against the pparams that change left: 3 < 5, NoVotingThreshold.
    RatifyLoop.Outcome out =
        enact(parameterChange(COMMITTEE_MIN_SIZE_KEY, 5), 10, 3, threeActive());
    assertEquals(5, committeeMinSizeOf(out.pparams()), "precondition: the change was enacted");
    assertEquals(
        List.of(CHANGE),
        out.enactedIds(),
        "the withdrawal is not enacted: the committee is below the new minimum");
    assertTrue(out.expiredIds().isEmpty(), "the withdrawal carries forward");
  }

  @Test
  void onlyMembersThatCountAreMeasuredAgainstTheNewMinimum() {
    // Five seats, three that count: one seat has no hot key, one is inactive (expired or resigned).
    // activeCommitteeSize is 3, so a minimum of 4 is not met even though five members are seated.
    List<CommitteeMember> members = new ArrayList<>(threeActive());
    members.add(new CommitteeMember(Optional.empty(), true));
    members.add(new CommitteeMember(Optional.of(Credential.keyHash(f(28, 0xC5))), false));
    RatifyLoop.Outcome out = enact(parameterChange(COMMITTEE_MIN_SIZE_KEY, 4), 10, 3, members);
    assertEquals(List.of(CHANGE), out.enactedIds());
  }

  @Test
  void aMinSizeRaisedToExactlyTheActiveCountKeepsTheQuorum() {
    // The valid neighbour: activeCommitteeSize >= minSize is inclusive.
    RatifyLoop.Outcome out =
        enact(parameterChange(COMMITTEE_MIN_SIZE_KEY, 3), 10, 2, threeActive());
    assertEquals(3, committeeMinSizeOf(out.pparams()));
    assertEquals(List.of(CHANGE, WITHDRAWAL), out.enactedIds());
  }

  @Test
  void aChangeThatLeavesMinSizeAloneKeepsTheQuorum() {
    // The valid neighbour: update key 16 (minPoolCost) does not touch the committee.
    RatifyLoop.Outcome out = enact(parameterChange(16, 600), 10, 3, threeActive());
    assertEquals(List.of(CHANGE, WITHDRAWAL), out.enactedIds());
  }

  @Test
  void duringBootstrapTheSizeGateStaysBypassed() {
    // hardforkConwayBootstrapPhase (pp ^. ppProtocolVersionL) || ...: at protocol major 9 the
    // minimum is not consulted, whatever an enacted change set it to.
    RatifyLoop.Outcome out = enact(parameterChange(COMMITTEE_MIN_SIZE_KEY, 5), 9, 3, threeActive());
    assertEquals(5, committeeMinSizeOf(out.pparams()));
    assertEquals(List.of(CHANGE, WITHDRAWAL), out.enactedIds());
  }

  // ---- the loop itself, with the proposals in a hand-picked order -------------------------------

  private static DRepVotingThresholds dvt() {
    Ratio h = Ratio.of(1, 2);
    return new DRepVotingThresholds(h, h, h, h, h, h, h, h, h, h);
  }

  private static PoolVotingThresholds pvt() {
    Ratio h = Ratio.of(1, 2);
    return new PoolVotingThresholds(h, h, h, h, h);
  }

  private static Proposal supported(GovActionId id, GovAction action) {
    Ratio nine = Ratio.of(9, 10);
    return new Proposal(id, 1_000L, action, nine, nine, nine);
  }

  /** A ParameterChange whose parent is {@code prev} on the pparams chain. */
  private static GovAction childChange(GovActionId prev, int key, long value) {
    byte[] update =
        new CborWriter().writeMapHeader(1).writeUInt(key).writeUInt(value).toByteArray();
    return new GovAction.ParameterChange(Optional.of(prev), update, Optional.empty());
  }

  private static RatifyLoop.Outcome ratify(
      List<Proposal> ordered, long enteringMinSize, CommitteeStatus committee) {
    return RatifyLoop.ratify(
        ordered,
        pparams(10, enteringMinSize),
        GovRelation.ROOT,
        99,
        committee,
        x -> dvt(),
        x -> pvt(),
        unusedPParams -> false,
        Long.MAX_VALUE);
  }

  /** Elected, healthy at the entering minimum, three active members. */
  private static final CommitteeStatus THREE_ACTIVE =
      new CommitteeStatus(Ratio.of(1, 2), true, true, 3);

  @Test
  void aProposalJudgedBeforeTheChangeUsesTheEnteringVerdict() {
    // The valid neighbour: health is read when a proposal is judged, so what was judged against
    // the entering minimum stays enacted when a later change raises it.
    RatifyLoop.Outcome out =
        ratify(
            List.of(
                supported(WITHDRAWAL, withdrawal()),
                supported(CHANGE, parameterChange(COMMITTEE_MIN_SIZE_KEY, 5))),
            3,
            THREE_ACTIVE);
    assertEquals(List.of(WITHDRAWAL, CHANGE), out.enactedIds());
  }

  @Test
  void theGateStaysShutForEveryProposalBehindTheChange() {
    GovActionId child = new GovActionId(f(32, 0x04), 0);
    RatifyLoop.Outcome out =
        ratify(
            List.of(
                supported(CHANGE, parameterChange(COMMITTEE_MIN_SIZE_KEY, 5)),
                supported(child, childChange(CHANGE, 16, 600)),
                supported(WITHDRAWAL, withdrawal())),
            3,
            THREE_ACTIVE);
    assertEquals(
        List.of(CHANGE),
        out.enactedIds(),
        "neither the child parameter change nor the withdrawal has a committee threshold");
    assertEquals(Optional.of(CHANGE), out.enacted().pparams(), "the pparams parent stops there");
  }

  @Test
  void aSecondChangeCanNotLowerTheMinimumItNoLongerMeets() {
    // Once below the minimum the committee cannot enact the change that would lower it again:
    // that change is a ParameterChange and needs the committee threshold too.
    GovActionId child = new GovActionId(f(32, 0x04), 0);
    RatifyLoop.Outcome out =
        ratify(
            List.of(
                supported(CHANGE, parameterChange(COMMITTEE_MIN_SIZE_KEY, 5)),
                supported(child, childChange(CHANGE, COMMITTEE_MIN_SIZE_KEY, 3)),
                supported(WITHDRAWAL, withdrawal())),
            3,
            THREE_ACTIVE);
    assertEquals(List.of(CHANGE), out.enactedIds());
    assertEquals(5, committeeMinSizeOf(out.pparams()));
  }

  @Test
  void aChangeThatWritesTheEnteringMinimumBackKeepsTheVerdict() {
    // The valid neighbour: key 27 is in the update, but the minimum it leaves is the entering one.
    RatifyLoop.Outcome out =
        ratify(
            List.of(
                supported(CHANGE, parameterChange(COMMITTEE_MIN_SIZE_KEY, 3)),
                supported(WITHDRAWAL, withdrawal())),
            3,
            THREE_ACTIVE);
    assertEquals(List.of(CHANGE, WITHDRAWAL), out.enactedIds());
  }

  @Test
  void aStatusWithoutAMemberCountIsNotHealthyOnceTheMinimumMoves() {
    // The three-argument status counts nobody. It keeps its verdict while the minimum stands, and
    // meets a moved minimum only at zero.
    CommitteeStatus verdictOnly = new CommitteeStatus(Ratio.of(1, 2), true, true);
    assertEquals(
        List.of(CHANGE),
        ratify(
                List.of(
                    supported(CHANGE, parameterChange(COMMITTEE_MIN_SIZE_KEY, 1)),
                    supported(WITHDRAWAL, withdrawal())),
                3,
                verdictOnly)
            .enactedIds(),
        "no counted member meets a minimum of 1");
    assertEquals(
        List.of(CHANGE, WITHDRAWAL),
        ratify(
                List.of(
                    supported(CHANGE, parameterChange(COMMITTEE_MIN_SIZE_KEY, 0)),
                    supported(WITHDRAWAL, withdrawal())),
                3,
                verdictOnly)
            .enactedIds(),
        "an elected committee meets a minimum of zero");
    assertEquals(
        List.of(CHANGE, WITHDRAWAL),
        ratify(
                List.of(
                    supported(CHANGE, parameterChange(16, 600)),
                    supported(WITHDRAWAL, withdrawal())),
                3,
                verdictOnly)
            .enactedIds(),
        "the minimum stands, so does the verdict");
  }
}
