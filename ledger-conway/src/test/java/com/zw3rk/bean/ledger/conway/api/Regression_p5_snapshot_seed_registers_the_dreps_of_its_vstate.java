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
package com.zw3rk.bean.ledger.conway.api;

import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.bytes;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.credentialed;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.drepVotes;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.neutral;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.poolVotes;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.proposals;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.rational;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.voteDelegation;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.RationalView;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * P5: an accounting projection seeded from a ledger snapshot continues from the DReps registered at
 * the snapshot's point, the keys of {@code vsDReps} in its {@code VState}: the map its expiries
 * come from. The DRep pulser inside the snapshot holds a copy of that map frozen at the boundary
 * into the snapshot's epoch ({@code psDRepState}), so a DRep that registered during that epoch is
 * in the first and not in the second. Seeded from the copy, such a DRep had an expiry and no
 * registration: the stake delegated to it backed nobody, and its No left the denominator of every
 * tally after the one the snapshot's own pulser decides.
 *
 * <p>cardano-ledger {@code a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/Conway/} (the
 * relays' {@code cardano-ledger-conway-1.22.1.0} has the same text; its line numbers are in
 * brackets):
 *
 * <ul>
 *   <li>every boundary freezes {@code vsDReps} of that moment into the new pulser ({@code
 *       dpDRepState = vsDReps vState}): {@code Governance.hs:504} [506], called from {@code
 *       Rules/Epoch.hs:376} [379];
 *   <li>the pulser gives a credentialed DRep the stake delegated to it when that map holds it, and
 *       drops the stake otherwise: {@code computeDRepDistr}, {@code
 *       Governance/DRepPulser.hs:209-241}, the membership test at {@code :240} [217-249, 248];
 *   <li>RATIFY reads the same map: a DRep it does not hold is in neither side of the ratio, one it
 *       holds and that voted No is in the total only: {@code Rules/Ratify.hs:264-275} [264-275];
 *   <li>the wire shape of the {@code VState}: {@code State/VState.hs:101-107} [101-107].
 * </ul>
 *
 * <p>The snapshot is hand-built ({@link #snapshot}) and read by the seed the provider uses ({@code
 * LedgerAccountingSnapshotSeed.fromSnapshot}); the transactions after it are hand-built bodies
 * ({@link ProjectionGovernanceChain}). The ratio is the projection's own, read through {@code
 * actionTally}; the boundary's verdict is what {@code enact} returns.
 */
final class Regression_p5_snapshot_seed_registers_the_dreps_of_its_vstate {

  private static final Comparator<Credential> BY_HASH =
      Comparator.comparing(Credential::hash, Arrays::compareUnsigned);

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  /** The epoch the snapshot was taken in. */
  private static final long SNAPSHOT_EPOCH = 42L;

  private static final long TIP_SLOT = 50_000L;
  private static final byte[] TIP_HASH = bytes(32, 0x73);
  private static final long DREP_ACTIVITY = 20L;

  private static final byte[] POOL = bytes(28, 0x61);
  private static final byte[] POOL_VRF = bytes(32, 0x62);
  private static final Credential POOL_REWARD_ACCOUNT = Credential.keyHash(bytes(28, 0x63));

  private static final Credential NO_STAKER = Credential.keyHash(bytes(28, 0x71));
  private static final Credential YES_STAKER = Credential.keyHash(bytes(28, 0x76));

  /** Registered during the snapshot's epoch: in {@code vsDReps}, not in the pulser's copy. */
  private static final Credential NEW_DREP = Credential.keyHash(bytes(28, 0x72));

  /** Unregistered during the snapshot's epoch: in the pulser's copy, not in {@code vsDReps}. */
  private static final Credential GONE_DREP = Credential.keyHash(bytes(28, 0x74));

  /** Registered before the snapshot's epoch: in both. */
  private static final Credential OLD_DREP = Credential.keyHash(bytes(28, 0x78));

  private static final long NO_STAKE = 9L;
  private static final long YES_STAKE = 5L;

  /**
   * The failing half. The snapshot of epoch 42 holds one DRep more in its {@code VState} than in
   * its pulser. In epoch 43 a motion of no confidence is tabled, the older DRep votes Yes with 5,
   * the pool votes Yes, and the newer DRep is delegated 9 and votes No. The projection's tally is 5
   * of 14 and the boundary into 44 does not enact the motion at a threshold of one half. Before the
   * fix the newer DRep was not registered: the tally was 5 of 5, it had no voting power, and that
   * boundary enacted the motion against 9 of 14.
   */
  @Test
  void aDRepThatRegisteredInTheSnapshotsEpochStillCountsAsNo() {
    LedgerAccountingSnapshotSeed.Seeded seed =
        LedgerAccountingSnapshotSeed.fromSnapshot(
            snapshot(dReps(OLD_DREP, NEW_DREP), dReps(OLD_DREP), Map.of(YES_STAKER, OLD_DREP)),
            List.of());
    ProjectionGovernanceChain chain =
        ProjectionGovernanceChain.from(seed.governanceState(), DREP_ACTIVITY);
    // The boundary after the snapshot is decided by the snapshot's pulser; nothing is tabled yet.
    chain.boundary(SNAPSHOT_EPOCH + 1, ledgerAt(SNAPSHOT_EPOCH + 1), 1L, 2L);

    GovActionId motion = motionWithTheOldDRepsYes(chain);
    chain.tx(
        SNAPSHOT_EPOCH + 1,
        drepVotes(motion, Map.of(NEW_DREP, Vote.NO)),
        voteDelegation(NO_STAKER, credentialed(NEW_DREP)));

    LedgerState tallied = ledgerAt(SNAPSHOT_EPOCH + 1);
    RationalView ratio = chain.drepRatio(motion, tallied);
    OptionalLong power = chain.state().drepVotingPower(neutral(NEW_DREP), tallied);
    LedgerAccountingGovernanceState.Boundary crossed =
        chain.boundary(SNAPSHOT_EPOCH + 2, ledgerAt(SNAPSHOT_EPOCH + 2), 1L, 2L);

    assertAll(
        () ->
            assertEquals(
                Set.of(OLD_DREP, NEW_DREP),
                Set.copyOf(seed.governanceState().voteDelegation().registeredDReps()),
                "the seed registers the DReps of the VState"),
        () ->
            assertEquals(
                rational(YES_STAKE, YES_STAKE + NO_STAKE),
                ratio,
                "the No of the DRep that registered in epoch 42 is in the total"),
        () -> assertEquals(OptionalLong.of(NO_STAKE), power, "and the DRep has its voting power"),
        () ->
            assertEquals(
                List.of(),
                crossed.enacted(),
                "the boundary into epoch 44 does not enact a motion 9 of 14 voted No on"));
  }

  /**
   * The same through the provider: seeded from a snapshot in which an account already delegates to
   * the DRep that registered in the snapshot's epoch, the provider answers that DRep's voting power
   * with the stake of the account. Before the fix it answered empty, as for an unknown DRep.
   */
  @Test
  void theProviderSeededFromThatSnapshotKnowsTheDRepAsRegistered() {
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromSnapshotState(
            new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, bytes(32, 0x11)),
            "CONWAY",
            new LedgerAccountingProvider.Configuration(MAX_SUPPLY, 0L, 0L, 8),
            snapshot(
                dReps(OLD_DREP, NEW_DREP),
                dReps(OLD_DREP),
                Map.of(YES_STAKER, OLD_DREP, NO_STAKER, NEW_DREP)),
            LedgerAccountingProvider.Frontier.at(
                new LedgerAccountingProvider.Point(TIP_SLOT, TIP_HASH), 0L),
            List.of());

    assertAll(
        () ->
            assertEquals(
                OptionalLong.of(NO_STAKE),
                provider.drepVotingPower(neutral(NEW_DREP)),
                "a DRep of the VState that the pulser's copy does not hold"),
        () ->
            assertEquals(
                OptionalLong.of(YES_STAKE),
                provider.drepVotingPower(neutral(OLD_DREP)),
                "a DRep both hold"));
  }

  /**
   * The valid neighbour: a DRep that the pulser's copy holds too is counted as before. The same
   * chain, with the No DRep registered before the snapshot's epoch: 5 of 14, and no enactment.
   */
  @Test
  void aDRepThePulserAlsoHoldsCountsAsBefore() {
    LedgerAccountingSnapshotSeed.Seeded seed =
        LedgerAccountingSnapshotSeed.fromSnapshot(
            snapshot(
                dReps(OLD_DREP, NEW_DREP),
                dReps(OLD_DREP, NEW_DREP),
                Map.of(YES_STAKER, OLD_DREP, NO_STAKER, NEW_DREP)),
            List.of());
    ProjectionGovernanceChain chain =
        ProjectionGovernanceChain.from(seed.governanceState(), DREP_ACTIVITY);
    chain.boundary(SNAPSHOT_EPOCH + 1, ledgerAt(SNAPSHOT_EPOCH + 1), 1L, 2L);

    GovActionId motion = motionWithTheOldDRepsYes(chain);
    chain.tx(SNAPSHOT_EPOCH + 1, drepVotes(motion, Map.of(NEW_DREP, Vote.NO)));

    LedgerState tallied = ledgerAt(SNAPSHOT_EPOCH + 1);
    assertEquals(rational(YES_STAKE, YES_STAKE + NO_STAKE), chain.drepRatio(motion, tallied));
    assertEquals(
        OptionalLong.of(NO_STAKE), chain.state().drepVotingPower(neutral(NEW_DREP), tallied));
    assertEquals(
        List.of(),
        chain.boundary(SNAPSHOT_EPOCH + 2, ledgerAt(SNAPSHOT_EPOCH + 2), 1L, 2L).enacted());
  }

  /**
   * The valid neighbour on the other side: a DRep that only the pulser's copy holds (it left during
   * the snapshot's epoch) is not a DRep after the snapshot. The hand-built accounts still name it;
   * the 9 delegated to it back nobody and it has no voting power: 5 of 5.
   */
  @Test
  void aDRepOnlyThePulserHoldsIsNotCounted() {
    LedgerAccountingSnapshotSeed.Seeded seed =
        LedgerAccountingSnapshotSeed.fromSnapshot(
            snapshot(
                dReps(OLD_DREP),
                dReps(OLD_DREP, GONE_DREP),
                Map.of(YES_STAKER, OLD_DREP, NO_STAKER, GONE_DREP)),
            List.of());
    ProjectionGovernanceChain chain =
        ProjectionGovernanceChain.from(seed.governanceState(), DREP_ACTIVITY);
    chain.boundary(SNAPSHOT_EPOCH + 1, ledgerAt(SNAPSHOT_EPOCH + 1), 1L, 2L);

    GovActionId motion = motionWithTheOldDRepsYes(chain);

    LedgerState tallied = ledgerAt(SNAPSHOT_EPOCH + 1);
    assertEquals(rational(1L, 1L), chain.drepRatio(motion, tallied));
    assertEquals(OptionalLong.empty(), chain.state().drepVotingPower(neutral(GONE_DREP), tallied));
  }

  // ---- the chain after the snapshot ----------------------------------------------------------

  /**
   * In the epoch after the snapshot's: a motion of no confidence is tabled, {@link #OLD_DREP} votes
   * Yes on it, and so does the one pool.
   */
  private static GovActionId motionWithTheOldDRepsYes(ProjectionGovernanceChain chain) {
    long epoch = SNAPSHOT_EPOCH + 1;
    GovActionId motion =
        new GovActionId(
            chain.tx(epoch, proposals(new GovAction.NoConfidence(Optional.empty()), NO_STAKER)), 0);
    chain.tx(epoch, drepVotes(motion, Map.of(OLD_DREP, Vote.YES)));
    chain.tx(epoch, poolVotes(motion, Map.of(POOL, Vote.YES)));
    return motion;
  }

  private static LedgerState ledgerAt(long epoch) {
    return ProjectionGovernanceChain.ledgerAt(
        epoch, stakes(), Map.of(NO_STAKER, POOL, YES_STAKER, POOL));
  }

  private static Map<Credential, Long> stakes() {
    Map<Credential, Long> stakes = new TreeMap<>(BY_HASH);
    stakes.put(NO_STAKER, NO_STAKE);
    stakes.put(YES_STAKER, YES_STAKE);
    return stakes;
  }

  /** Each of {@code registered} with an expiry no epoch of these tests reaches. */
  private static Map<Credential, Long> dReps(Credential... registered) {
    Map<Credential, Long> expiryByDRep = new TreeMap<>(BY_HASH);
    for (Credential dRep : registered) {
      expiryByDRep.put(dRep, SNAPSHOT_EPOCH + DREP_ACTIVITY);
    }
    return expiryByDRep;
  }

  // ---- a hand-built ledger snapshot ----------------------------------------------------------

  /**
   * A ledger-state snapshot of epoch {@link #SNAPSHOT_EPOCH}, reduced to what the accounting seed
   * reads: one pool, the two stakers of this test delegated to it in every stake snapshot, no
   * proposal and no committee.
   *
   * @param liveDReps {@code vsDReps} of the {@code VState}: each DRep registered at the snapshot's
   *     point and its expiry
   * @param pulserDReps {@code psDRepState} of the DRep pulser: the same map as the boundary into
   *     the snapshot's epoch froze it
   * @param voteDelegationOf the DRep each account delegates its vote to; the pulser's {@code
   *     psDRepDistr} gives every DRep of {@code pulserDReps} the stake of the accounts naming it
   */
  private static byte[] snapshot(
      Map<Credential, Long> liveDReps,
      Map<Credential, Long> pulserDReps,
      Map<Credential, Credential> voteDelegationOf) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(1L); // [version, [ledger state, header state]]
    w.writeArrayHeader(2);
    // The ledger state: a telescope of one era, [bound, [2, [tip, NewEpochState]]].
    w.writeArrayHeader(1).writeArrayHeader(2);
    w.writeArrayHeader(3).writeUInt(0L).writeUInt(0L).writeUInt(0L);
    w.writeArrayHeader(2).writeUInt(2L).writeArrayHeader(2).writeUInt(0L);
    // NewEpochState = [nesEL, nesBprev, nesBcur, nesEs, nesRu, nesPd]
    w.writeArrayHeader(6).writeUInt(SNAPSHOT_EPOCH);
    w.writeMapHeader(1).writeBytes(POOL).writeUInt(3L);
    w.writeMapHeader(1).writeBytes(POOL).writeUInt(4L);
    // nesEs = [AccountState, LedgerState, SnapShots]
    w.writeArrayHeader(3);
    w.writeArrayHeader(2).writeUInt(1_000L).writeUInt(MAX_SUPPLY - 1_000L);
    // LedgerState = [CertState, UTxOState]; CertState = [VState, PState, DState]
    w.writeArrayHeader(2).writeArrayHeader(3);
    // VState = [vsDReps, vsCommitteeState, vsNumDormantEpochs]
    w.writeArrayHeader(3);
    writeDRepStates(w, liveDReps);
    w.writeMapHeader(0).writeUInt(0L);
    // PState = [psVRFKeyHashes, psStakePools]; one registered pool
    w.writeArrayHeader(2).writeMapHeader(0).writeMapHeader(1).writeBytes(POOL);
    w.writeArrayHeader(8).writeBytes(POOL_VRF).writeUInt(0L).writeUInt(0L);
    writeRatio(w, 0L, 1L);
    w.writeEncoded(credentialed(POOL_REWARD_ACCOUNT));
    w.writeArrayHeader(0).writeArrayHeader(0).writeNull();
    // DState = [dsAccounts]; an account is [rewards, deposit, pool, drep]
    Map<Credential, Long> stakes = stakes();
    w.writeArrayHeader(1).writeMapHeader(stakes.size());
    for (Credential staker : stakes.keySet()) {
      w.writeEncoded(credentialed(staker));
      w.writeArrayHeader(4).writeUInt(0L).writeUInt(2_000_000L).writeBytes(POOL);
      Credential dRep = voteDelegationOf.get(staker);
      if (dRep == null) {
        w.writeNull();
      } else {
        w.writeEncoded(credentialed(dRep));
      }
    }
    // UTxOState = [utxo, deposited, fees, govState, instantStake, donation]
    w.writeArrayHeader(6).writeMapHeader(0).writeUInt(0L).writeUInt(0L);
    w.writeEncoded(govState(pulserDReps, voteDelegationOf));
    w.writeMapHeader(0).writeUInt(0L);
    // SnapShots = [mark, set, go, fee]
    w.writeArrayHeader(4);
    for (int index = 0; index < 3; index++) {
      writeStakeSnapshot(w);
    }
    w.writeUInt(0L);
    w.writeArrayHeader(0); // nesRu: no reward update
    // nesPd = [{pool => [fraction, total stake, vrf]}, total]
    long total = NO_STAKE + YES_STAKE;
    w.writeArrayHeader(2).writeMapHeader(1).writeBytes(POOL).writeArrayHeader(3);
    writeRatio(w, 1L, 1L);
    w.writeUInt(total).writeBytes(POOL_VRF).writeUInt(total);
    // The header state: its tip is [era index, [slot, hash, block number]], era 6 being Conway.
    w.writeArrayHeader(2).writeArrayHeader(1).writeArrayHeader(2).writeUInt(6L);
    w.writeArrayHeader(3).writeUInt(TIP_SLOT).writeBytes(TIP_HASH).writeUInt(0L);
    w.writeUInt(0L);
    return w.toByteArray();
  }

  /**
   * {@code ConwayGovState = [proposals, committee, constitution, curPParams, prevPParams,
   * futurePParams, dRepPulsingState]}, with a completed pulser {@code [PulsingSnapshot,
   * RatifyState]} whose {@code PulsingSnapshot = [psProposals, psDRepDistr, psDRepState,
   * psPoolDistr]}.
   */
  private static byte[] govState(
      Map<Credential, Long> pulserDReps, Map<Credential, Credential> voteDelegationOf) {
    CborWriter w = new CborWriter().writeArrayHeader(7);
    w.writeArrayHeader(2).writeArrayHeader(4); // proposals = [four roots, the proposals]
    for (int root = 0; root < 4; root++) {
      w.writeArrayHeader(0);
    }
    w.writeArrayHeader(0);
    w.writeArrayHeader(0); // no committee
    w.writeNull(); // the constitution is not read
    w.writeEncoded(snapshotProtocol()).writeEncoded(snapshotProtocol());
    w.writeNull(); // futurePParams is not read by the seed
    w.writeArrayHeader(2).writeArrayHeader(4).writeArrayHeader(0);
    Map<Credential, Long> pulserStake = new TreeMap<>(BY_HASH);
    stakes()
        .forEach(
            (staker, stake) -> {
              Credential dRep = voteDelegationOf.get(staker);
              if (dRep != null && pulserDReps.containsKey(dRep)) {
                pulserStake.merge(dRep, stake, Math::addExact);
              }
            });
    w.writeMapHeader(pulserStake.size());
    pulserStake.forEach((dRep, stake) -> w.writeEncoded(credentialed(dRep)).writeUInt(stake));
    writeDRepStates(w, pulserDReps);
    w.writeMapHeader(0);
    w.writeNull(); // the pulser's RatifyState is not read by the seed
    return w.toByteArray();
  }

  /** {@code {credential => DRepState}}, {@code DRepState = [expiry, anchor, deposit, delegs]}. */
  private static void writeDRepStates(CborWriter w, Map<Credential, Long> expiryByDRep) {
    w.writeMapHeader(expiryByDRep.size());
    expiryByDRep.forEach(
        (dRep, expiry) -> {
          w.writeEncoded(credentialed(dRep));
          w.writeArrayHeader(4).writeUInt(expiry).writeArrayHeader(0).writeUInt(500_000_000L);
          w.writeArrayHeader(0);
        });
  }

  /**
   * One stake snapshot: {@code [{credential => [stake, pool]}, {pool => its frozen parameters}]}.
   */
  private static void writeStakeSnapshot(CborWriter w) {
    Map<Credential, Long> stakes = stakes();
    w.writeArrayHeader(2).writeMapHeader(stakes.size());
    stakes.forEach(
        (staker, stake) -> {
          w.writeEncoded(credentialed(staker));
          w.writeArrayHeader(2).writeUInt(stake).writeBytes(POOL);
        });
    w.writeMapHeader(1).writeBytes(POOL).writeArrayHeader(10);
    w.writeUInt(0L).writeUInt(0L).writeArrayHeader(0).writeUInt(0L).writeBytes(POOL_VRF);
    w.writeUInt(0L).writeUInt(0L);
    writeRatio(w, 0L, 1L);
    w.writeUInt(0L).writeEncoded(credentialed(POOL_REWARD_ACCOUNT));
  }

  /**
   * The snapshot's protocol parameter array, at protocol version 10.0. The seed reads the deposits,
   * the reward parameters and the governance-action lifetime from it; the tallies of these tests
   * run under {@link ProjectionGovernanceChain#protocol}.
   */
  private static byte[] snapshotProtocol() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int index = 0; index < 31; index++) {
      if (index == 6) {
        w.writeUInt(500_000_000L);
      } else if (index == 9 || index == 10 || index == 11 || index == 30) {
        writeRatio(w, index == 10 ? 3L : 0L, 1000L);
      } else if (index == 12) {
        w.writeArrayHeader(2).writeUInt(10L).writeUInt(0L);
      } else if (index == 15) {
        w.writeMapHeader(0);
      } else if (index == 16) {
        w.writeArrayHeader(2);
        writeRatio(w, 1L, 10L);
        writeRatio(w, 1L, 10L);
      } else if (index == 17 || index == 18) {
        w.writeArrayHeader(2).writeUInt(1L).writeUInt(1L);
      } else if (index == 22 || index == 23) {
        int thresholds = index == 22 ? 5 : 10;
        w.writeArrayHeader(thresholds);
        for (int threshold = 0; threshold < thresholds; threshold++) {
          writeRatio(w, 1L, 2L);
        }
      } else {
        w.writeUInt(index);
      }
    }
    return w.toByteArray();
  }

  private static void writeRatio(CborWriter w, long numerator, long denominator) {
    w.writeTag(30L).writeArrayHeader(2).writeUInt(numerator).writeUInt(denominator);
  }
}
