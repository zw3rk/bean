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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Senior-review P0 #2 (#6379): the monitor's pre-block capture predates σ's POOLREAP tick, so
 * {@code rememberedFreeze(E).gov()} carried a retiring pool's vote all epoch (served by
 * {@code GetProposals} / debug / pulser sidecars) even though the live tracker dropped it. The
 * freeze prune now applies the same {@code withoutStakePoolVotes(reaped)} as the live path.
 */
final class Regression_w51a_frozen_pulser_drops_retired_pool_votes {

  private static final EpochSchedule EPOCHS = EpochSchedule.forNetwork("preview");
  private static final long BOOTSTRAP = 1000;

  private static final byte[] DYING = filled(28, 0xE1);
  private static final byte[] LIVE = filled(28, 0xE2);
  private static final byte[] HOT = filled(28, 0xC1);
  private static final GovActionId ACTION = id(0x31);
  private static final Voter DYING_VOTER = new Voter(Role.POOL_KEY, DYING);
  private static final Voter LIVE_VOTER = new Voter(Role.POOL_KEY, LIVE);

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

  /** A 31-field Conway PParams array: PV 10, every threshold 1/2 (as the L-GOVPRUNE fixture). */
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
    ProposalProcedure withdrawal =
        new ProposalProcedure(
            100L, new byte[29], new GovAction.TreasuryWithdrawals(List.of(), 5L), Optional.empty());
    GovState seed =
        GovState.seeded(
            Map.of(ACTION, withdrawal),
            Map.of(ACTION, Map.of(DYING_VOTER, Vote.YES, LIVE_VOTER, Vote.NO)));
    return new GovernanceTracker(seed, VoteDelegationState.EMPTY);
  }

  @Test
  void theFrozenPulserNoLongerCarriesTheRetiredPoolsVote() {
    GovernanceTracker tracker = tracker();
    byte[] pp = pparams();
    RatifyMonitor monitor =
        RatifyMonitor.pointAware(
            EPOCHS,
            BOOTSTRAP,
            GovRelation.ROOT,
            tracker::govState,
            tracker::delegationState,
            c -> 1_000L,
            Map::of,
            () -> pp,
            Regression_w51a_frozen_pulser_drops_retired_pool_votes::base,
            (epoch, candidate) -> {},
            (point, outcome) ->
                tracker.pruneRatified(point, outcome.enactedIds(), outcome.expiredIds()));
    // The boundary's reap, as GovernanceBoot wires it from σ (DYING retired entering BOOTSTRAP+1).
    monitor.setRetiredPoolIdsAtBoundary(() -> List.of(DYING));

    monitor.applyBlock(boundary(BOOTSTRAP + 1), new byte[0]);

    GovState frozen = monitor.pulserProposals(BOOTSTRAP + 1).orElseThrow();
    assertTrue(
        frozen.tabledProposals().containsKey(ACTION),
        "fixture: the withdrawal was not enacted (no DRep vote), so it stays in the pulser");
    assertFalse(
        frozen.votesFor(ACTION).containsKey(DYING_VOTER),
        "rememberedFreeze(E).gov() no longer contains the retired pool's vote");
    assertEquals(Vote.NO, frozen.votesFor(ACTION).get(LIVE_VOTER), "the live pool keeps its vote");
  }
}
