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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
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
import com.zw3rk.bean.node.GovernanceEnactor;
import com.zw3rk.bean.node.RatifyMonitor;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/**
 * RATIFY-EARLY. Upstream freezes proposals and their votes at the boundary into epoch E
 * ({@code setFreshDRepPulsingState}, Conway {@code Rules/Epoch.hs} and {@code Governance.hs} at
 * cardano-ledger {@code a8202cd7f3}) and enacts that freeze at the boundary into E+1. Votes that
 * land during E are in the next freeze and enact at E+2.
 *
 * <p>Bean's default-live paths are the one-shot {@link GovernanceEnactor} (snapshot boot, no flag;
 * writes served pparams) and {@link RatifyMonitor#enactedIdsForEpoch} (wired whenever a RATIFY seed
 * exists, not behind {@code -Dcardano.bean.ratify.enact}; returns deposits). Both used to tally the
 * live {@link GovState} at the boundary into E+1.
 */
final class Regression_ratify_early_votes_during_epoch {

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  /** Snapshot / bootstrap epoch. The one-shot fires entering {@code BOOTSTRAP + 1}. */
  private static final long BOOTSTRAP = 4;

  private static final long E = BOOTSTRAP + 1;

  @Test
  void delegationThatArrivesDuringEpochDoesNotChangeTheNextBoundary() {
    AtomicReference<GovState> gov = new AtomicReference<>(voted());
    AtomicReference<VoteDelegationState> delegation =
        new AtomicReference<>(VoteDelegationState.EMPTY);
    RatifyMonitor monitor = monitor(gov, delegation::get);
    monitor.applyBlock(point(EPOCHS, E), new byte[0]);
    assertTrue(
        monitor.enactedIdsForEpoch(E).isEmpty(),
        "no DRep stake in the freeze taken on entry to E");

    delegation.set(delegated());
    assertTrue(
        monitor.enactedIdsForEpoch(E + 1).isEmpty(),
        "a delegation that lands during E is not in the pulser consumed at E+1; enacted "
            + monitor.enactedIdsForEpoch(E + 1));

    RatifyMonitor control = monitor(gov, () -> delegated());
    assertEquals(
        List.of(proposalId()),
        control.enactedIdsForEpoch(E),
        "the same votes and delegation, present when the pulser is captured, do enact");
  }

  @Test
  void votesCastDuringEpochEnactAtEPlusTwoNotAtEPlusOne() {
    AtomicReference<GovState> gov = new AtomicReference<>(bare());
    RatifyMonitor monitor = monitor(gov);
    // Boundary into E. The proposal is tabled but the decisive votes have not landed, so this
    // boundary's freeze must not contain them.
    monitor.applyBlock(point(EPOCHS, E), new byte[0]);
    assertTrue(
        monitor.enactedIdsForEpoch(E).isEmpty(),
        "no decisive votes yet — nothing enacts on the boundary into E");

    gov.set(voted());
    assertTrue(
        monitor.enactedIdsForEpoch(E + 1).isEmpty(),
        "votes cast during E must wait: upstream enacts them at E+2, not at the boundary into E+1;"
            + " enacted "
            + monitor.enactedIdsForEpoch(E + 1));
    assertEquals(
        List.of(proposalId()),
        monitor.enactedIdsForEpoch(E + 2),
        "the freeze taken at the boundary into E+1 includes the votes cast during E");
  }

  @Test
  void oneShotAdoptsSnapshotRatifyStateAndDoesNotRetallyLiveVotes() {
    AtomicReference<GovState> gov = new AtomicReference<>(voted());
    byte[][] served = {pparams(10)};
    GovernanceEnactor enactor = enactor(gov, served);
    // DRComplete said this boundary enacts nothing. Live votes that arrived during the snapshot
    // epoch must not overturn that.
    enactor.adoptSnapshotRatifyState(
        new SnapshotGovStateLoader.DecodedRatifyState(
            pparams(10), 0L, GovRelation.ROOT, List.of(), List.of(), false));
    enactor.applyBlock(point(EPOCHS, BOOTSTRAP + 1), new byte[0]);
    assertEquals(
        10,
        Enact.protocolVersionOf(served[0]).major(),
        "rsEnacted is empty, so live Yes votes do not enact");
  }

  @Test
  void oneShotAdoptsEnactedPParamsFromRatifyStateWithoutLiveVotes() {
    AtomicReference<GovState> gov = new AtomicReference<>(bare());
    byte[][] served = {pparams(10)};
    GovernanceEnactor enactor = enactor(gov, served);
    enactor.adoptSnapshotRatifyState(
        new SnapshotGovStateLoader.DecodedRatifyState(
            pparams(11), 0L, GovRelation.ROOT, List.of(proposalId()), List.of(), false));
    enactor.applyBlock(point(EPOCHS, BOOTSTRAP + 1), new byte[0]);
    assertEquals(
        11,
        Enact.protocolVersionOf(served[0]).major(),
        "ensCurPParams is adopted even though the live gov state has no Yes votes");
  }

  @Test
  void oneShotRatifiesPulsingProposalsEvenWhenTheFirstObservationAlreadyVoted() {
    AtomicReference<GovState> gov = new AtomicReference<>(voted());
    byte[][] served = {pparams(10)};
    GovernanceEnactor enactor = enactor(gov, served);
    enactor.ratifyPulsingProposals(bare());
    enactor.applyBlock(point(EPOCHS, BOOTSTRAP), new byte[0]);
    enactor.applyBlock(point(EPOCHS, BOOTSTRAP + 1), new byte[0]);
    assertEquals(
        10,
        Enact.protocolVersionOf(served[0]).major(),
        "psProposals without the decisive votes is the signal, not the live gov state");
  }

  @Test
  void decodePulsingProposalsDropsProposalsThatWereAddedDuringTheEpoch() {
    byte[] txLive = new byte[32];
    txLive[0] = 1;
    byte[] txFrozen = new byte[32];
    txFrozen[0] = 2;
    CborWriter w = new CborWriter().writeArrayHeader(7);
    w.writeArrayHeader(2);
    w.writeArrayHeader(4);
    for (int i = 0; i < 4; i++) {
      w.writeArrayHeader(0);
    }
    w.writeArrayHeader(1);
    writeInfo(w, txLive);
    w.writeArrayHeader(0); // no committee
    for (int i = 0; i < 4; i++) {
      w.writeNull();
    }
    w.writeArrayHeader(2); // DRComplete
    w.writeArrayHeader(4); // PulsingSnapshot
    w.writeArrayHeader(1);
    writeInfo(w, txFrozen);
    w.writeMapHeader(0);
    w.writeMapHeader(0);
    w.writeMapHeader(0);
    w.writeArrayHeader(0); // RatifyState, unread

    GovState frozen = SnapshotGovStateLoader.decodePulsingProposals(w.toByteArray());
    assertEquals(1, frozen.tabledProposals().size());
    assertTrue(frozen.tabledProposals().containsKey(new GovActionId(txFrozen, 0)));
    assertFalse(
        frozen.tabledProposals().containsKey(new GovActionId(txLive, 0)),
        "idx 0 is the live superset; psProposals must not include it");
  }

  @Test
  void decodeRatifyStateReadsTheForcedDrCompleteAnswer() {
    byte[] tx = new byte[32];
    tx[0] = 9;
    byte[] pp = pparams(11);
    CborWriter w = new CborWriter().writeArrayHeader(7);
    for (int i = 0; i < 6; i++) {
      w.writeNull();
    }
    w.writeArrayHeader(2); // DRComplete
    w.writeNull(); // PulsingSnapshot, skipped
    w.writeArrayHeader(4); // RatifyState
    w.writeArrayHeader(7); // EnactState
    w.writeNull(); // committee
    w.writeNull(); // constitution
    w.writeEncoded(pp);
    w.writeNull(); // prev pparams
    w.writeUInt(42); // treasury
    w.writeMapHeader(0); // withdrawals
    w.writeArrayHeader(4);
    for (int i = 0; i < 4; i++) {
      w.writeArrayHeader(0);
    }
    w.writeArrayHeader(1);
    writeInfo(w, tx); // rsEnacted
    w.writeArrayHeader(0); // rsExpired
    w.writeBool(false);

    SnapshotGovStateLoader.DecodedRatifyState decoded =
        SnapshotGovStateLoader.decodeRatifyState(w.toByteArray());
    assertEquals(42L, decoded.treasury());
    assertEquals(List.of(new GovActionId(tx, 0)), decoded.enacted());
    assertTrue(decoded.expired().isEmpty());
    assertFalse(decoded.delayed());
    assertEquals(GovRelation.ROOT, decoded.prevGovActionIds());
    org.junit.jupiter.api.Assertions.assertArrayEquals(pp, decoded.curPParams());
  }

  private static void writeInfo(CborWriter w, byte[] txId) {
    w.writeArrayHeader(7);
    w.writeArrayHeader(2).writeBytes(txId).writeUInt(0);
    w.writeMapHeader(0);
    w.writeMapHeader(0);
    w.writeMapHeader(0);
    w.writeArrayHeader(4).writeUInt(0).writeBytes(new byte[0]).writeArrayHeader(1).writeUInt(6).writeNull();
    w.writeUInt(1);
    w.writeUInt(100);
  }

  private static RatifyMonitor monitor(AtomicReference<GovState> gov) {
    return monitor(gov, () -> delegated());
  }

  private static RatifyMonitor monitor(
      AtomicReference<GovState> gov, java.util.function.Supplier<VoteDelegationState> delegation) {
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
        delegation,
        cred -> cred.equals(staker()) ? 100L : 0L,
        () -> Map.of(pool(), 100L),
        () -> pparams(10),
        inputs);
  }

  private static GovernanceEnactor enactor(AtomicReference<GovState> gov, byte[][] served) {
    Credential cold = cold();
    SnapshotGovState seed =
        new SnapshotGovState(
            GovState.EMPTY,
            Map.of(cold, 1_000L),
            Ratio.of(1, 2),
            Map.of(proposalId(), 1_000_000L),
            List.of(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
            new DRepStakeDistribution(Map.of(new DRep.Credentialed(drep()), 100L)),
            Map.of(drep(), 1_000L),
            Map.of(pool(), 100L));
    return new GovernanceEnactor(
        EPOCHS,
        BOOTSTRAP,
        seed,
        Map.of(cold, Optional.of(hot())),
        1,
        gov::get,
        () -> served[0],
        () -> 0L,
        pp -> served[0] = pp);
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

  private static ProposalProcedure procedure() {
    return new ProposalProcedure(
        0, new byte[0], new GovAction.HardForkInitiation(Optional.empty(), new ProtocolVersion(11, 0)));
  }

  private static GovActionId proposalId() {
    byte[] tx = new byte[32];
    tx[0] = 7;
    return new GovActionId(tx, 0);
  }

  private static LedgerPoint point(EpochSchedule epochs, long epoch) {
    long slot = epochs.shelleyFirstSlot() + (epoch - epochs.shelleyFirstEpoch()) * epochs.shelleyEpochLength();
    return new LedgerPoint(slot, new byte[32]);
  }

  private static Credential cold() {
    return key((byte) 1);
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
