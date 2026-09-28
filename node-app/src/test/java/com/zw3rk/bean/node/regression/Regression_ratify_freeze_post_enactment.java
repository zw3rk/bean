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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.UnitInterval;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The pulser frozen at a boundary is the post-enactment state. A value taken from before
 * ratification would let the next boundary ratify against the old thresholds, the old treasury,
 * or the old committee.
 */
final class Regression_ratify_freeze_post_enactment {

  private static final EpochSchedule EPOCHS = EpochSchedule.forNetwork("preview");
  private static final long BOOTSTRAP = 1000;

  private static final byte[] DREP_A = filled(28, 0xA1);
  private static final byte[] DREP_B = filled(28, 0xA2);
  private static final byte[] STAKE_A = filled(28, 0xB1);
  private static final byte[] STAKE_B = filled(28, 0xB2);
  private static final byte[] HOT_1 = filled(28, 0xC1);
  private static final byte[] HOT_2 = filled(28, 0xC2);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static GovActionId id(int b) {
    return new GovActionId(filled(32, b), 0);
  }

  private static LedgerPoint boundary(long epoch) {
    return new LedgerPoint(EPOCHS.firstSlotOf(epoch), filled(32, (int) epoch));
  }

  /** Conway pparams: PV 10, pool thresholds 0/1, DRep thresholds 1/2. */
  private static byte[] pparams() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
      } else if (i == 22) {
        w.writeArrayHeader(5);
        for (int k = 0; k < 5; k++) {
          w.writeTag(30).writeArrayHeader(2).writeUInt(0).writeUInt(1);
        }
      } else if (i == 23) {
        w.writeArrayHeader(10);
        for (int k = 0; k < 10; k++) {
          w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  /** Update key 26 replaces the ten DRep thresholds with 1/1. */
  private static byte[] raiseDrepThresholds() {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(26).writeArrayHeader(10);
    for (int i = 0; i < 10; i++) {
      w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(1);
    }
    return w.toByteArray();
  }

  private static CommitteeState committee(Ratio quorum) {
    return new CommitteeState(
        List.of(
            new CommitteeMember(Optional.of(Credential.keyHash(HOT_1)), true),
            new CommitteeMember(Optional.of(Credential.keyHash(HOT_2)), true)),
        quorum,
        true,
        true);
  }

  private static Inputs inputs(CommitteeState committee, long treasury) {
    return new Inputs(
        new DRepStakeDistribution(Map.of()),
        cred -> false,
        List.of(),
        0L,
        committee,
        gid -> 1_000_000L,
        treasury);
  }

  private static VoteDelegationState twoDreps() {
    return VoteDelegationState.restore(
        Map.of(
            Credential.keyHash(STAKE_A),
            new DRep.Credentialed(Credential.keyHash(DREP_A)),
            Credential.keyHash(STAKE_B),
            new DRep.Credentialed(Credential.keyHash(DREP_B))),
        Set.of(Credential.keyHash(DREP_A), Credential.keyHash(DREP_B)));
  }

  private static long stakeOf(Credential c) {
    byte[] hash = c.hash();
    if (hash.length == 28 && hash[0] == (byte) 0xB1) {
      return 3L;
    }
    if (hash.length == 28 && hash[0] == (byte) 0xB2) {
      return 2L;
    }
    return 0L;
  }

  private static Map<Voter, Vote> yes(byte[] drep, byte[]... hots) {
    Map<Voter, Vote> votes = new LinkedHashMap<>();
    votes.put(new Voter(Role.DREP_KEY, drep), Vote.YES);
    for (byte[] hot : hots) {
      votes.put(new Voter(Role.CC_HOT_KEY, hot), Vote.YES);
    }
    return votes;
  }

  @Test
  void anEnactedThresholdGovernsTheNextBoundary() {
    GovActionId change = id(0x31);
    GovActionId probe = id(0x32);
    Map<GovActionId, ProposalProcedure> tabled = new LinkedHashMap<>();
    tabled.put(
        change,
        new ProposalProcedure(
            100L,
            new byte[29],
            new GovAction.ParameterChange(Optional.empty(), raiseDrepThresholds(), Optional.empty()),
            Optional.empty()));
    tabled.put(
        probe,
        new ProposalProcedure(
            100L, new byte[29], new GovAction.TreasuryWithdrawals(List.of(), 1L), Optional.empty()));
    Map<GovActionId, Map<Voter, Vote>> votes = new LinkedHashMap<>();
    Map<Voter, Vote> changeVotes = yes(DREP_A, HOT_1);
    changeVotes.put(new Voter(Role.DREP_KEY, DREP_B), Vote.YES);
    votes.put(change, changeVotes);
    Map<Voter, Vote> probeVotes = yes(DREP_A, HOT_1);
    probeVotes.put(new Voter(Role.DREP_KEY, DREP_B), Vote.NO);
    votes.put(probe, probeVotes);
    GovernanceTracker tracker =
        new GovernanceTracker(GovState.restore(tabled, votes, Map.of()), twoDreps());
    var monitor =
        monitor(tracker, inputs(committee(Ratio.of(1, 2)), GovernanceEnactment.UNBOUNDED_TREASURY));

    var atE = monitor.enactedIdsForEpoch(BOOTSTRAP + 1);
    assertTrue(atE.contains(change), "the threshold change enacts");
    assertFalse(atE.contains(probe), "3/5 does not clear the threshold just enacted in this fold");
    monitor.applyBlock(boundary(BOOTSTRAP + 1), new byte[0]);

    assertFalse(
        monitor.enactedIdsForEpoch(BOOTSTRAP + 2).contains(probe),
        "the next boundary must use the enacted 1/1 DRep thresholds, not the old 1/2");
  }

  @Test
  void anEnactedWithdrawalReducesTheTreasuryTheNextBoundaryChecks() {
    GovActionId first = id(0x41);
    GovActionId second = id(0x42);
    Map<GovActionId, ProposalProcedure> tabled = new LinkedHashMap<>();
    tabled.put(
        first,
        new ProposalProcedure(
            100L, new byte[29], new GovAction.TreasuryWithdrawals(List.of(), 600L), Optional.empty()));
    tabled.put(
        second,
        new ProposalProcedure(
            100L, new byte[29], new GovAction.TreasuryWithdrawals(List.of(), 500L), Optional.empty()));
    Map<Voter, Vote> allYes = yes(DREP_A, HOT_1);
    allYes.put(new Voter(Role.DREP_KEY, DREP_B), Vote.YES);
    GovernanceTracker tracker =
        new GovernanceTracker(
            GovState.restore(tabled, Map.of(first, allYes, second, allYes), Map.of()), twoDreps());
    var monitor = monitor(tracker, inputs(committee(Ratio.of(1, 2)), 1_000L));

    var atE = monitor.enactedIdsForEpoch(BOOTSTRAP + 1);
    assertTrue(atE.contains(first), "600 fits in 1000");
    assertFalse(atE.contains(second), "500 does not fit after 600");
    monitor.applyBlock(boundary(BOOTSTRAP + 1), new byte[0]);

    assertFalse(
        monitor.enactedIdsForEpoch(BOOTSTRAP + 2).contains(second),
        "the next boundary must see the 400 remainder, not the original 1000");
  }

  @Test
  void anEnactedCommitteeIsTheCommitteeThatVotesAtTheNextBoundary() {
    GovActionId update = id(0x51);
    GovActionId change = id(0x52);
    CommitteeState[] seat = {committee(Ratio.of(1, 2))};
    Map<GovActionId, ProposalProcedure> tabled = new LinkedHashMap<>();
    tabled.put(
        update,
        new ProposalProcedure(
            100L,
            new byte[29],
            new GovAction.UpdateCommittee(
                Optional.empty(),
                List.of(),
                List.of(),
                new UnitInterval(BigInteger.ONE, BigInteger.ONE)),
            Optional.empty()));
    tabled.put(
        change,
        new ProposalProcedure(
            100L,
            new byte[29],
            new GovAction.ParameterChange(
                Optional.empty(),
                new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(1).toByteArray(),
                Optional.empty()),
            Optional.empty()));
    Map<Voter, Vote> votes = yes(DREP_A, HOT_1);
    votes.put(new Voter(Role.DREP_KEY, DREP_B), Vote.YES);
    GovernanceTracker tracker =
        new GovernanceTracker(
            GovState.restore(tabled, Map.of(update, votes, change, votes), Map.of()), twoDreps());
    var monitor =
        monitor(
            tracker,
            epoch -> inputs(seat[0], GovernanceEnactment.UNBOUNDED_TREASURY),
            (point, outcome) -> {
              tracker.pruneRatified(point, outcome.enactedIds(), outcome.expiredIds());
              if (outcome.enactedIds().contains(update)) {
                seat[0] =
                    new CommitteeState(seat[0].members(), Ratio.of(1, 1), true, true);
              }
            });

    var atE = monitor.enactedIdsForEpoch(BOOTSTRAP + 1);
    assertTrue(atE.contains(update), "the quorum change enacts");
    assertFalse(atE.contains(change), "UpdateCommittee is delaying, so the parameter change waits");
    monitor.applyBlock(boundary(BOOTSTRAP + 1), new byte[0]);

    assertFalse(
        monitor.enactedIdsForEpoch(BOOTSTRAP + 2).contains(change),
        "one Yes of two must fail the enacted 1/1 quorum");
  }

  private static com.zw3rk.bean.node.RatifyMonitor monitor(
      GovernanceTracker tracker, Inputs inputs) {
    return monitor(tracker, epoch -> inputs, (point, outcome) ->
        tracker.pruneRatified(point, outcome.enactedIds(), outcome.expiredIds()));
  }

  private static com.zw3rk.bean.node.RatifyMonitor monitor(
      GovernanceTracker tracker,
      java.util.function.LongFunction<Inputs> inputs,
      java.util.function.BiConsumer<LedgerPoint, com.zw3rk.bean.ledger.conway.RatifyLoop.Outcome>
          onOutcome) {
    byte[] pp = pparams();
    return com.zw3rk.bean.node.RatifyMonitor.pointAware(
        EPOCHS,
        BOOTSTRAP,
        GovRelation.ROOT,
        tracker::govState,
        tracker::delegationState,
        Regression_ratify_freeze_post_enactment::stakeOf,
        Map::of,
        () -> pp,
        inputs,
        (epoch, candidate) -> {},
        onOutcome);
  }
}
