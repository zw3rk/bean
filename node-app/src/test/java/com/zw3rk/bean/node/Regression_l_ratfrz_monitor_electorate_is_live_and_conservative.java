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

import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>L-RATFRZ</b>, the monitor half: the recurring RATIFY monitor tallies a LIVE
 * DRep distribution, and used to do so against a snapshot-FROZEN electorate — the pulser's DRep
 * expiry map (every DRep registered later called expired), the snapshot's committee hot keys, and
 * the boot committee even after the chain enacted an {@code UpdateCommittee}. Now the electorate
 * is live, and where it cannot be exact (DRep expiry) it errs only towards under-ratifying.
 */
final class Regression_l_ratfrz_monitor_electorate_is_live_and_conservative {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final Credential OLD_COLD = Credential.keyHash(filled(28, 0xC0));
  private static final Credential OLD_HOT = Credential.keyHash(filled(28, 0xC1));
  private static final Credential NEW_COLD = Credential.keyHash(filled(28, 0xE0));
  private static final Credential NEW_HOT = Credential.keyHash(filled(28, 0xE1));
  private static final Credential DREP = Credential.keyHash(filled(28, 0xD1));
  private static final GovActionId ACTION = new GovActionId(filled(32, 0x31), 0);
  private static final GovActionId UPDATE = new GovActionId(filled(32, 0x32), 0);
  private static final long ACTIVITY = 20;

  private static ProposalProcedure info() {
    return new ProposalProcedure(100L, new byte[29], new GovAction.InfoAction(), Optional.empty());
  }

  /** A tracker whose one live-tabled action was proposed in {@code proposedIn}. */
  private static GovernanceTracker tracker(long proposedIn) {
    Map<GovActionId, ProposalProcedure> tabled = new LinkedHashMap<>();
    tabled.put(ACTION, info());
    GovState gov =
        GovState.restore(
            tabled,
            Map.of(),
            Map.of(
                ACTION, new GovState.ProposalMeta(proposedIn, proposedIn + 6, new byte[] {0})));
    GovernanceTracker t = new GovernanceTracker(gov, VoteDelegationState.EMPTY);
    t.seedCommitteeHotAuthorizations(
        Map.of(OLD_COLD, Optional.of(OLD_HOT), NEW_COLD, Optional.of(NEW_HOT)));
    return t;
  }

  private static FullNodeMain.LiveCommittee bootCommittee() {
    return new FullNodeMain.LiveCommittee(Map.of(OLD_COLD, 10_000L), Ratio.of(1, 2), true);
  }

  private static Inputs inputs(
      FullNodeMain.LiveCommittee committee, GovernanceTracker t, long enteringEpoch) {
    return FullNodeMain.recurringRatifyInputs(
        committee, t, 1L, enteringEpoch, 0L, id -> 1_000_000L, Map.of(), ACTIVITY);
  }

  @Test
  void noRegisteredDRepIsCalledExpired() {
    assertFalse(
        inputs(bootCommittee(), tracker(100), 200).dRepExpired().test(DREP),
        "a No or a non-vote from a stale DRep must stay in the total: that only lowers the ratio");
  }

  @Test
  void aYesIsCountedWhileItIsProvablyLive() {
    // Proposed in 100, dRepActivity 20: a vote cast in >= 100 keeps its DRep unexpired through
    // reCurrentEpoch 120, i.e. the boundary INTO 121.
    assertTrue(
        inputs(bootCommittee(), tracker(100), 121).dRepYesProof().provablyActive(DREP, ACTION));
  }

  @Test
  void aYesPastTheProvableWindowIsNotCounted() {
    assertFalse(
        inputs(bootCommittee(), tracker(100), 122).dRepYesProof().provablyActive(DREP, ACTION),
        "reCurrentEpoch 121 > 100 + 20: the voter may have expired, so its Yes may not count");
  }

  @Test
  void aYesOnAnActionOfUnknownAgeIsNotCounted() {
    GovActionId unknown = new GovActionId(filled(32, 0x7F), 0);
    assertFalse(
        inputs(bootCommittee(), tracker(100), 101).dRepYesProof().provablyActive(DREP, unknown));
  }

  @Test
  void theCommitteeReadsTheLiveHotKeys() {
    GovernanceTracker t = tracker(100);
    Inputs in = inputs(bootCommittee(), t, 101);
    assertEquals(
        List.of(new CommitteeMember(Optional.of(OLD_HOT), true)), in.committee().members());
  }

  @Test
  void anEnactedUpdateCommitteeReachesTheNextBoundary() {
    GovernanceTracker t = tracker(100);
    Map<GovActionId, ProposalProcedure> tabled = new LinkedHashMap<>();
    tabled.put(
        UPDATE,
        new ProposalProcedure(
            100L,
            new byte[29],
            new GovAction.UpdateCommittee(
                Optional.empty(),
                List.of(OLD_COLD),
                List.of(new Governance.CommitteeMember(NEW_COLD, 10_000L)),
                new Governance.UnitInterval(BigInteger.TWO, BigInteger.valueOf(3))),
            Optional.empty()));
    FullNodeMain.LiveCommittee committee = bootCommittee();
    committee.adopt(
        GovState.seeded(tabled, Map.of()),
        new RatifyLoop.Outcome(new byte[0], GovRelation.ROOT, List.of(UPDATE), List.of()));

    Inputs in = inputs(committee, t, 102);
    assertEquals(
        List.of(new CommitteeMember(Optional.of(NEW_HOT), true)),
        in.committee().members(),
        "the removed member no longer sits; the added one does, under its own hot key");
    assertEquals(Ratio.of(2, 3), in.committee().quorum(), "and the new quorum applies");
  }

  @Test
  void anEnactedNoConfidenceLeavesNoCommittee() {
    Map<GovActionId, ProposalProcedure> tabled = new LinkedHashMap<>();
    tabled.put(
        UPDATE,
        new ProposalProcedure(
            100L, new byte[29], new GovAction.NoConfidence(Optional.empty()), Optional.empty()));
    FullNodeMain.LiveCommittee committee = bootCommittee();
    committee.adopt(
        GovState.seeded(tabled, Map.of()),
        new RatifyLoop.Outcome(new byte[0], GovRelation.ROOT, List.of(UPDATE), List.of()));
    Inputs in = inputs(committee, tracker(100), 102);
    assertFalse(in.committee().elected());
    assertTrue(in.committee().members().isEmpty());
  }
}
