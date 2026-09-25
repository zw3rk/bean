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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>L-GOVPRUNE</b>, end to end through the recurring RATIFY monitor: what a
 * boundary enacts or expires must leave the live governance state, or it stays eligible to be
 * ratified again — a {@code TreasuryWithdrawals} has no prev-action chain to stop a re-enactment —
 * and a proposal tabled after the snapshot must be able to expire at all.
 */
final class Regression_l_govprune_monitor_prunes_what_the_boundary_removes {

  private static final EpochSchedule EPOCHS = EpochSchedule.forNetwork("preview");
  private static final long BOOTSTRAP = 1000;

  private static final byte[] DREP = filled(28, 0xD1);
  private static final byte[] HOT = filled(28, 0xC1);
  private static final Credential STAKER = Credential.keyHash(filled(28, 0x5A));

  private static final GovActionId WITHDRAWAL = id(0x21);
  private static final GovActionId LATE_INFO = id(0x22);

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

  /** A 31-field Conway PParams array: PV 10, every pool/DRep threshold 1/2. */
  private static byte[] pparams() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
      } else if (i == 22 || i == 23) {
        int n = i == 22 ? 5 : 10;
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

  /** A seed epoch-agnostic base: a healthy one-member committee; far-future seed expiry. */
  private static Inputs base(long epoch) {
    return new Inputs(
        new DRepStakeDistribution(Map.of()),
        cred -> false,
        List.of(),
        0L,
        new CommitteeState(
            List.of(new CommitteeMember(Optional.of(Credential.keyHash(HOT)), true)),
            Ratio.of(1, 2),
            true,
            true),
        gid -> 1_000_000L,
        GovernanceEnactment.UNBOUNDED_TREASURY);
  }

  private static GovernanceTracker tracker() {
    Map<GovActionId, ProposalProcedure> tabled = new LinkedHashMap<>();
    tabled.put(
        WITHDRAWAL,
        new ProposalProcedure(
            100L,
            new byte[29],
            new GovAction.TreasuryWithdrawals(List.of(), 5L),
            Optional.empty()));
    tabled.put(
        LATE_INFO,
        new ProposalProcedure(100L, new byte[29], new GovAction.InfoAction(), Optional.empty()));
    Map<GovActionId, Map<Voter, Vote>> votes =
        Map.of(
            WITHDRAWAL,
            Map.of(
                new Voter(Role.DREP_KEY, DREP),
                Vote.YES,
                new Voter(Role.CC_HOT_KEY, HOT),
                Vote.YES));
    // LATE_INFO was tabled by the live fold after the snapshot, in epoch 994 with lifetime 6: its
    // gasExpiresAfter is 1000, which the seed does not know about.
    Map<GovActionId, GovState.ProposalMeta> meta =
        Map.of(LATE_INFO, new GovState.ProposalMeta(994L, 1000L, new byte[] {(byte) 0x80}));
    VoteDelegationState delegation =
        VoteDelegationState.restore(
            Map.of(STAKER, new DRep.Credentialed(Credential.keyHash(DREP))),
            Set.of(Credential.keyHash(DREP)));
    return new GovernanceTracker(GovState.restore(tabled, votes, meta), delegation);
  }

  private static RatifyMonitor monitor(GovernanceTracker tracker) {
    byte[] pp = pparams();
    return RatifyMonitor.pointAware(
        EPOCHS,
        BOOTSTRAP,
        GovRelation.ROOT,
        tracker::govState,
        tracker::delegationState,
        c -> 1_000L,
        Map::of,
        () -> pp,
        Regression_l_govprune_monitor_prunes_what_the_boundary_removes::base,
        (epoch, candidate) -> {},
        (point, outcome) ->
            tracker.pruneRatified(point, outcome.enactedIds(), outcome.expiredIds()));
  }

  @Test
  void anEnactedWithdrawalLeavesTheStateAndIsNotEnactedAgain() {
    GovernanceTracker tracker = tracker();
    RatifyMonitor m = monitor(tracker);
    assertEquals(List.of(WITHDRAWAL), m.enactedIdsForEpoch(BOOTSTRAP + 1), "precondition");

    m.applyBlock(boundary(BOOTSTRAP + 1), new byte[0]);

    assertFalse(
        tracker.govState().tabledProposals().containsKey(WITHDRAWAL),
        "the enacted withdrawal leaves the tabled set at its boundary");
    assertTrue(
        m.enactedIdsForEpoch(BOOTSTRAP + 2).isEmpty(),
        "and so cannot be enacted — and its treasury drawn, its deposit claimed — a second time");
  }

  @Test
  void aProposalTabledAfterTheSnapshotExpiresOnItsOwnMeta() {
    GovernanceTracker tracker = tracker();
    RatifyMonitor m = monitor(tracker);
    m.applyBlock(boundary(BOOTSTRAP + 1), new byte[0]); // reCurrentEpoch 1000: not yet expired
    assertTrue(tracker.govState().tabledProposals().containsKey(LATE_INFO));

    m.applyBlock(boundary(BOOTSTRAP + 2), new byte[0]); // reCurrentEpoch 1001 > 1000: expired
    assertFalse(
        tracker.govState().tabledProposals().containsKey(LATE_INFO),
        "gasExpiresAfter 1000 from the live meta, not the seed's far-future default");
  }
}
