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
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/**
 * WS25 High 3. TRUST resume builds a fresh {@link RatifyMonitor} from the snapshot seed
 * ({@code firstEpoch = snapshotEpoch + 1}) and replays {@code (checkpoint, tip]}. The checkpoint
 * is mid-epoch E, after a {@code TreasuryWithdrawals} was voted during E, and it does not carry
 * the pulser frozen at the boundary into E. The first replayed block must not prune that action,
 * and the boundary into E+1 must not enact it. Upstream enacts it at E+2, from the pulser taken
 * at the boundary into E+1 ({@code setFreshDRepPulsingState}, Conway {@code Epoch.hs:376} at
 * cardano-ledger {@code a8202cd7f3}).
 */
final class Regression_ws30_trust_resume_false_boundary {

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  /** Snapshot epoch. The resumed monitor's first monitored boundary is this plus one. */
  private static final long SNAPSHOT_EPOCH = 1;
  /** Checkpoint epoch. The resumed block is inside it, not on its boundary. */
  private static final long E = 5;

  @Test
  void resumeMidEpochDoesNotPruneOrEnactTreasuryWithdrawalEarly() {
    List<GovActionId> decisive = new ArrayList<>();
    RatifyMonitor decisiveMonitor = monitor(new AtomicReference<>(voted()), E - 1, decisive);
    decisiveMonitor.captureGovernanceBeforeCrossingBlock(E);
    decisiveMonitor.applyBlock(point(E, (byte) 1, 0), new byte[0]);
    assertEquals(
        List.of(proposalId()),
        decisive,
        "precondition: these votes enact when they are the pulser the boundary consumes");

    List<GovActionId> pruned = new ArrayList<>();
    RatifyMonitor resumed = monitor(new AtomicReference<>(voted()), SNAPSHOT_EPOCH, pruned);
    // Settled replay's first block is inside E. The checkpoint gov already holds the votes.
    resumed.captureGovernanceBeforeCrossingBlock(E);
    resumed.applyBlock(point(E, (byte) 2, 40), new byte[0]);
    List<GovActionId> atNextBoundary = resumed.enactedIdsForEpoch(E + 1);

    assertTrue(
        pruned.isEmpty() && atNextBoundary.isEmpty(),
        "a mid-epoch TRUST resume must not prune or enact a TreasuryWithdrawals voted during E;"
            + " pruned="
            + pruned
            + " enactedAtEPlus1="
            + atNextBoundary);
  }

  private static RatifyMonitor monitor(
      AtomicReference<GovState> gov, long bootstrapEpoch, List<GovActionId> enacted) {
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
    return RatifyMonitor.pointAware(
        EPOCHS,
        bootstrapEpoch,
        GovRelation.ROOT,
        gov::get,
        () -> delegated(),
        cred -> cred.equals(staker()) ? 100L : 0L,
        () -> Map.of(pool(), 100L),
        () -> pparams(10),
        inputs,
        (epoch, pp) -> {},
        (point, outcome) -> enacted.addAll(outcome.enactedIds()));
  }

  private static CommitteeState committee() {
    return new CommitteeState(
        List.of(new CommitteeMember(Optional.of(hot()), true)), Ratio.of(1, 2), true, true);
  }

  private static VoteDelegationState delegated() {
    return VoteDelegationState.restore(
        Map.of(staker(), new DRep.Credentialed(drep())), Set.of(drep()));
  }

  private static GovState voted() {
    Map<Voter, Vote> votes = new LinkedHashMap<>();
    votes.put(new Voter(Role.CC_HOT_KEY, hot().hash()), Vote.YES);
    votes.put(new Voter(Role.DREP_KEY, drep().hash()), Vote.YES);
    votes.put(new Voter(Role.POOL_KEY, pool().hash()), Vote.YES);
    return GovState.seeded(Map.of(proposalId(), procedure()), Map.of(proposalId(), votes));
  }

  private static GovAction.TreasuryWithdrawals action() {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE1;
    return new GovAction.TreasuryWithdrawals(List.of(account), 1L);
  }

  private static ProposalProcedure procedure() {
    return new ProposalProcedure(0, new byte[0], action());
  }

  private static GovActionId proposalId() {
    byte[] tx = new byte[32];
    tx[0] = 7;
    return new GovActionId(tx, 0);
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
