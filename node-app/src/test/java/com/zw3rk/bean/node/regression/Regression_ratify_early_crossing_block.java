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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.node.RatifyMonitor;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/**
 * The pulser frozen at the boundary into epoch E is the ledger at the end of E−1. Upstream runs
 * TICK (and {@code setFreshDRepPulsingState}) before BBODY, so a vote carried in the first block
 * of E is not in that pulser. It is frozen at the boundary into E+1 and enacts at E+2.
 */
final class Regression_ratify_early_crossing_block {

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long BOOTSTRAP = 4;
  private static final long E = BOOTSTRAP + 1;

  @Test
  void voteInTheFirstBlockOfEpochEnactsAtEPlusTwoNotEPlusOne() {
    AtomicReference<GovState> gov = new AtomicReference<>(bare());
    RatifyMonitor monitor = monitor(gov);
    // The boundary into E consumes the pulser frozen at E−1. Seed that, then freeze the end of
    // E−1 (proposal, no vote) before the first block of E folds the decisive votes.
    seedPrevious(monitor);
    monitor.captureGovernanceBeforeCrossingBlock(E);
    gov.set(voted());
    monitor.applyBlock(point(E, (byte) 1), new byte[0]);

    assertTrue(
        monitor.enactedIdsForEpoch(E).isEmpty(),
        "the boundary into E consumes the previous pulser, which has no decisive votes");
    assertTrue(
        monitor.enactedIdsForEpoch(E + 1).isEmpty(),
        "a vote in the first block of E enacts at E+2, not E+1; enacted "
            + monitor.enactedIdsForEpoch(E + 1));
    assertEquals(
        List.of(proposalId()),
        monitor.enactedIdsForEpoch(E + 2),
        "the freeze taken at the boundary into E+1 includes the crossing block of E");
  }

  @Test
  void rollbackToThePreviousEpochRecomputesTheFreezeWithoutTheDiscardedVote() {
    AtomicReference<GovState> gov = new AtomicReference<>(bare());
    RatifyMonitor monitor = monitor(gov);
    seedPrevious(monitor);
    monitor.captureGovernanceBeforeCrossingBlock(E);
    gov.set(voted());
    monitor.applyBlock(point(E, (byte) 1), new byte[0]);

    gov.set(bare());
    monitor.rollbackTo(point(E - 1, (byte) 9));
    // A different first block of E. The discarded vote must not stay in the freeze.
    monitor.captureGovernanceBeforeCrossingBlock(E);
    gov.set(bare());
    monitor.applyBlock(point(E, (byte) 2), new byte[0]);

    assertTrue(
        monitor.enactedIdsForEpoch(E + 1).isEmpty(),
        "rolling back to E−1 drops the freeze; the replacement first block has no vote, enacted "
            + monitor.enactedIdsForEpoch(E + 1));
  }

  @Test
  void rollbackInsideTheEpochKeepsTheEndOfPreviousEpochFreeze() {
    AtomicReference<GovState> gov = new AtomicReference<>(bare());
    RatifyMonitor monitor = monitor(gov);
    seedPrevious(monitor);
    monitor.captureGovernanceBeforeCrossingBlock(E);
    gov.set(voted());
    monitor.applyBlock(point(E, (byte) 1), new byte[0]);
    monitor.applyBlock(point(E, (byte) 1, 10), new byte[0]);

    // Still inside E. The end-of-E−1 freeze stays, even though the live gov now has the vote.
    monitor.rollbackTo(point(E, (byte) 1, 10));
    gov.set(voted());

    assertTrue(
        monitor.enactedIdsForEpoch(E + 1).isEmpty(),
        "a rollback that stays inside E keeps the end-of-E−1 freeze; enacted "
            + monitor.enactedIdsForEpoch(E + 1));
    assertEquals(
        List.of(proposalId()),
        monitor.enactedIdsForEpoch(E + 2),
        "the vote from the first block of E is frozen at the next boundary");
  }

  /** The pulser the boundary into E consumes. Empty, so that boundary enacts nothing. */
  private static void seedPrevious(RatifyMonitor monitor) {
    monitor.seedEmptyEraEntryPulser(E - 1, pparams(10), GovRelation.ROOT);
  }

  private static RatifyMonitor monitor(AtomicReference<GovState> gov) {
    LongFunction<Inputs> inputs =
        epoch ->
            new Inputs(
                new DRepStakeDistribution(Map.of()),
                cred -> false,
                List.of(),
                0L,
                committee(),
                id -> 1_000_000L,
                GovernanceEnactment.UNBOUNDED_TREASURY);
    return new RatifyMonitor(
        EPOCHS,
        BOOTSTRAP,
        GovRelation.ROOT,
        gov::get,
        () -> delegated(),
        cred -> cred.equals(staker()) ? 100L : 0L,
        () -> Map.of(pool(), 100L),
        () -> pparams(10),
        inputs);
  }

  private static CommitteeState committee() {
    return new CommitteeState(
        List.of(new CommitteeMember(Optional.of(hot()), true)), Ratio.of(1, 2), true, true);
  }

  private static VoteDelegationState delegated() {
    return VoteDelegationState.restore(
        Map.of(staker(), new DRep.Credentialed(drep())), Set.of(drep()));
  }

  private static GovState bare() {
    return GovState.seeded(Map.of(proposalId(), procedure()), Map.of());
  }

  private static GovState voted() {
    Map<Voter, Vote> votes = new LinkedHashMap<>();
    votes.put(new Voter(Role.CC_HOT_KEY, hot().hash()), Vote.YES);
    votes.put(new Voter(Role.DREP_KEY, drep().hash()), Vote.YES);
    votes.put(new Voter(Role.POOL_KEY, pool().hash()), Vote.YES);
    return GovState.seeded(Map.of(proposalId(), procedure()), Map.of(proposalId(), votes));
  }

  private static GovAction.HardForkInitiation action() {
    return new GovAction.HardForkInitiation(Optional.empty(), new ProtocolVersion(11, 0));
  }

  private static com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure procedure() {
    return new com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure(0, new byte[0], action());
  }

  private static GovActionId proposalId() {
    byte[] tx = new byte[32];
    tx[0] = 7;
    return new GovActionId(tx, 0);
  }

  private static LedgerPoint point(long epoch, byte mark) {
    return point(epoch, mark, 0);
  }

  private static LedgerPoint point(long epoch, byte mark, int slotOffset) {
    long slot =
        EPOCHS.shelleyFirstSlot()
            + (epoch - EPOCHS.shelleyFirstEpoch()) * EPOCHS.shelleyEpochLength()
            + slotOffset;
    byte[] hash = new byte[32];
    hash[0] = mark;
    hash[1] = (byte) slotOffset;
    return new LedgerPoint(slot, hash);
  }

  private static Credential hot() {
    return key((byte) 2);
  }

  private static Credential drep() {
    return key((byte) 3);
  }

  private static Credential pool() {
    return key((byte) 4);
  }

  private static Credential staker() {
    return key((byte) 5);
  }

  private static Credential key(byte b) {
    byte[] hash = new byte[28];
    java.util.Arrays.fill(hash, b);
    return Credential.keyHash(hash);
  }

  /** Conway pparams: protocol version at index 12, pool/DRep thresholds 1/2 at 22/23. */
  private static byte[] pparams(long major) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(major).writeUInt(0);
      } else if (i == 22) {
        w.writeArrayHeader(5);
        for (int k = 0; k < 5; k++) {
          unitInterval(w);
        }
      } else if (i == 23) {
        w.writeArrayHeader(10);
        for (int k = 0; k < 10; k++) {
          unitInterval(w);
        }
      } else {
        w.writeUInt(0);
      }
    }
    return w.toByteArray();
  }

  private static void unitInterval(CborWriter w) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
  }
}
