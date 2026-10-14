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
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.rewardAccount;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerState;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * T5, the snapshot seed: the first boundary after a ledger snapshot ratifies the proposals of the
 * snapshot's DRep pulser ({@code psProposals}), with the votes they held when the pulser froze them
 * at the boundary into the snapshot's epoch. The seed took the live proposals ({@code
 * ConwayGovState} field 0) instead, which also hold everything tabled and voted during the
 * snapshot's epoch, so the first boundary enacted such an action, or counted such a vote, one
 * boundary before the chain.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/}: the
 * pulser freezes {@code dpProposals = proposalsActions props} when it is created ({@code
 * Conway/Governance.hs:510}); it is serialised as {@code DRComplete} with {@code psProposals} as
 * the first field of its {@code PulsingSnapshot} ({@code Conway/Governance/DRepPulser.hs}, {@code
 * EncCBOR DRepPulsingState}); the boundary takes RATIFY's verdict from it and applies it to the
 * live superset ({@code Conway/Rules/Epoch.hs:300-319}). {@code cardano-ledger-conway-1.22.1.0} has
 * the same rule ({@code Governance.hs:512}; {@code Epoch.hs:303-322}).
 *
 * <p>The snapshot is hand-built ({@link #snapshot}) and read by the seed the provider uses ({@code
 * LedgerAccountingSnapshotSeed.fromSnapshot}). The motion of no confidence has the one pool's Yes
 * and, where the test says so, the one DRep's Yes; every threshold is one half.
 */
final class Regression_t5_snapshot_seed_ratifies_the_pulser_proposals_first {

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

  private static final Credential STAKER = Credential.keyHash(bytes(28, 0x76));
  private static final Credential DREP = Credential.keyHash(bytes(28, 0x78));
  private static final long STAKE = 5L;

  private static final GovActionId MOTION = new GovActionId(bytes(32, 0x5A), 0);

  // ---- fail before the fix -------------------------------------------------------------------

  /**
   * A motion tabled and fully voted in the snapshot's epoch is in the live proposals only. The
   * boundary into epoch 43 does not ratify it; the boundary into epoch 44, which ratifies the set
   * frozen entering epoch 43, enacts it.
   */
  @Test
  void aMotionTabledInTheSnapshotsEpochIsNotRatifiedAtTheFirstBoundary() {
    ProjectionGovernanceChain chain = seeded(List.of(motion(true, true)), List.of());

    assertEquals(
        List.of(),
        chain.boundary(SNAPSHOT_EPOCH + 1, ledgerAt(SNAPSHOT_EPOCH + 1), 1L, 2L).enacted(),
        "the pulser of epoch 42 does not hold the motion");
    assertEquals(
        List.of(MOTION),
        chain.boundary(SNAPSHOT_EPOCH + 2, ledgerAt(SNAPSHOT_EPOCH + 2), 1L, 2L).enacted(),
        "the set frozen entering epoch 43 does");
  }

  /**
   * A motion the pulser froze with the pool's Yes alone, which the DRep then voted Yes on during
   * the snapshot's epoch: the first boundary tallies the frozen votes, the DRep ratio is 0 and the
   * motion is not enacted. The boundary after it counts the DRep's Yes.
   */
  @Test
  void aVoteCastInTheSnapshotsEpochDoesNotCountAtTheFirstBoundary() {
    ProjectionGovernanceChain chain =
        seeded(List.of(motion(true, true)), List.of(motion(false, true)));

    assertEquals(
        List.of(),
        chain.boundary(SNAPSHOT_EPOCH + 1, ledgerAt(SNAPSHOT_EPOCH + 1), 1L, 2L).enacted(),
        "the pulser froze the motion without the DRep's Yes");
    assertEquals(
        List.of(MOTION),
        chain.boundary(SNAPSHOT_EPOCH + 2, ledgerAt(SNAPSHOT_EPOCH + 2), 1L, 2L).enacted());
  }

  /**
   * The frozen set is part of the checkpoint: a state restored from one taken right after the seed
   * ratifies what the seed froze, and not the live proposals, at the first boundary.
   */
  @Test
  void theFrozenSetSurvivesTheCheckpoint() {
    ProjectionGovernanceChain chain = seeded(List.of(motion(true, true)), List.of());
    chain.state(LedgerAccountingGovernanceState.decode(chain.state().encode()));

    assertEquals(
        List.of(),
        chain.boundary(SNAPSHOT_EPOCH + 1, ledgerAt(SNAPSHOT_EPOCH + 1), 1L, 2L).enacted());
    chain.state(LedgerAccountingGovernanceState.decode(chain.state().encode()));
    assertEquals(
        List.of(MOTION),
        chain.boundary(SNAPSHOT_EPOCH + 2, ledgerAt(SNAPSHOT_EPOCH + 2), 1L, 2L).enacted());
  }

  /**
   * A checkpoint of the format before the frozen set (2: the same fields without it) is refused,
   * with a message that says the provider is folded again: the set its next boundary needs cannot
   * be rebuilt from the live proposals.
   */
  @Test
  void aCheckpointWithoutTheFrozenSetIsRefusedAndSaysARefoldFollows() {
    byte[] current = seeded(List.of(motion(true, true)), List.of()).state().encode();
    CborReader reader = new CborReader(MemorySegment.ofArray(current));
    long arity = reader.readArrayHeader();
    CborWriter formatTwo = new CborWriter().writeArrayHeader(12);
    formatTwo.writeEncoded(reader.readRawItem().toArray(ValueLayout.JAVA_BYTE)); // the magic
    reader.skipValue(); // the format
    formatTwo.writeUInt(2L);
    for (long field = 2; field < 12; field++) {
      formatTwo.writeEncoded(reader.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    }
    assertTrue(arity >= 12);

    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () -> LedgerAccountingGovernanceState.decode(formatTwo.toByteArray()));
    assertTrue(refused.getMessage().contains("format 2"), refused.getMessage());
    assertTrue(refused.getMessage().contains("refold"), refused.getMessage());
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /** The pulser froze the motion with both Yes votes: the first boundary enacts it, as before. */
  @Test
  void aMotionThePulserFrozeWithItsVotesIsEnactedAtTheFirstBoundary() {
    ProjectionGovernanceChain chain =
        seeded(List.of(motion(true, true)), List.of(motion(true, true)));

    LedgerAccountingGovernanceState.Boundary first =
        chain.boundary(SNAPSHOT_EPOCH + 1, ledgerAt(SNAPSHOT_EPOCH + 1), 1L, 2L);

    assertEquals(List.of(MOTION), first.enacted());
    assertEquals(0, first.state().govState().tabledCount(), "the motion leaves the live set");
  }

  private static ProjectionGovernanceChain seeded(List<byte[]> live, List<byte[]> pulser) {
    LedgerAccountingSnapshotSeed.Seeded seed =
        LedgerAccountingSnapshotSeed.fromSnapshot(snapshot(live, pulser), List.of());
    return ProjectionGovernanceChain.from(seed.governanceState(), DREP_ACTIVITY);
  }

  private static LedgerState ledgerAt(long epoch) {
    return ProjectionGovernanceChain.ledgerAt(epoch, stakes(), Map.of(STAKER, POOL));
  }

  private static Map<Credential, Long> stakes() {
    Map<Credential, Long> stakes = new TreeMap<>(BY_HASH);
    stakes.put(STAKER, STAKE);
    return stakes;
  }

  // ---- a hand-built ledger snapshot ----------------------------------------------------------

  /**
   * {@code GovActionState = [gasId, gasCommitteeVotes, gasDRepVotes, gasStakePoolVotes,
   * gasProposalProcedure, gasProposedIn, gasExpiresAfter]} of {@link #MOTION}, a motion of no
   * confidence tabled in the snapshot's epoch, with the DRep's and the pool's Yes where asked.
   */
  private static byte[] motion(boolean drepYes, boolean poolYes) {
    CborWriter w = new CborWriter().writeArrayHeader(7);
    w.writeArrayHeader(2).writeBytes(MOTION.txId()).writeUInt(MOTION.index());
    w.writeMapHeader(0);
    w.writeMapHeader(drepYes ? 1 : 0);
    if (drepYes) {
      w.writeEncoded(credentialed(DREP)).writeUInt(1L);
    }
    w.writeMapHeader(poolYes ? 1 : 0);
    if (poolYes) {
      w.writeBytes(POOL).writeUInt(1L);
    }
    // ProposalProcedure = [deposit, reward_account, gov_action, anchor]; no_confidence = [3, nil]
    w.writeArrayHeader(4).writeUInt(4L).writeBytes(rewardAccount(STAKER));
    w.writeArrayHeader(2).writeUInt(3L).writeNull();
    w.writeArrayHeader(2).writeText("https://example.invalid/t5").writeBytes(bytes(32, 0x5B));
    w.writeUInt(SNAPSHOT_EPOCH).writeUInt(SNAPSHOT_EPOCH + 100L);
    return w.toByteArray();
  }

  /**
   * A ledger-state snapshot of epoch {@link #SNAPSHOT_EPOCH}, reduced to what the accounting seed
   * reads: one pool, the one staker delegated to it and its vote to {@link #DREP}, no committee.
   *
   * @param live the {@code GovActionState}s of {@code ConwayGovState} field 0
   * @param pulser the {@code GovActionState}s of the pulser's {@code psProposals}
   */
  private static byte[] snapshot(List<byte[]> live, List<byte[]> pulser) {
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
    writeDRepStates(w);
    w.writeMapHeader(0).writeUInt(0L);
    // PState = [psVRFKeyHashes, psStakePools]; one registered pool
    w.writeArrayHeader(2).writeMapHeader(0).writeMapHeader(1).writeBytes(POOL);
    w.writeArrayHeader(8).writeBytes(POOL_VRF).writeUInt(0L).writeUInt(0L);
    writeRatio(w, 0L, 1L);
    w.writeEncoded(credentialed(POOL_REWARD_ACCOUNT));
    w.writeArrayHeader(0).writeArrayHeader(0).writeNull();
    // DState = [dsAccounts]; an account is [rewards, deposit, pool, drep]
    w.writeArrayHeader(1).writeMapHeader(1);
    w.writeEncoded(credentialed(STAKER));
    w.writeArrayHeader(4).writeUInt(0L).writeUInt(2_000_000L).writeBytes(POOL);
    w.writeEncoded(credentialed(DREP));
    // UTxOState = [utxo, deposited, fees, govState, instantStake, donation]
    w.writeArrayHeader(6).writeMapHeader(0).writeUInt(0L).writeUInt(0L);
    w.writeEncoded(govState(live, pulser));
    w.writeMapHeader(0).writeUInt(0L);
    // SnapShots = [mark, set, go, fee]
    w.writeArrayHeader(4);
    for (int index = 0; index < 3; index++) {
      writeStakeSnapshot(w);
    }
    w.writeUInt(0L);
    w.writeArrayHeader(0); // nesRu: no reward update
    // nesPd = [{pool => [fraction, total stake, vrf]}, total]
    w.writeArrayHeader(2).writeMapHeader(1).writeBytes(POOL).writeArrayHeader(3);
    writeRatio(w, 1L, 1L);
    w.writeUInt(STAKE).writeBytes(POOL_VRF).writeUInt(STAKE);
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
  private static byte[] govState(List<byte[]> live, List<byte[]> pulser) {
    CborWriter w = new CborWriter().writeArrayHeader(7);
    w.writeArrayHeader(2).writeArrayHeader(4); // proposals = [four roots, the proposals]
    for (int root = 0; root < 4; root++) {
      w.writeArrayHeader(0);
    }
    w.writeArrayHeader(live.size());
    live.forEach(w::writeEncoded);
    w.writeArrayHeader(0); // no committee
    w.writeNull(); // the constitution is not read
    w.writeEncoded(snapshotProtocol()).writeEncoded(snapshotProtocol());
    w.writeNull(); // futurePParams is not read by the seed
    w.writeArrayHeader(2).writeArrayHeader(4).writeArrayHeader(pulser.size());
    pulser.forEach(w::writeEncoded);
    w.writeMapHeader(1).writeEncoded(credentialed(DREP)).writeUInt(STAKE);
    writeDRepStates(w);
    w.writeMapHeader(1).writeBytes(POOL).writeUInt(STAKE); // psPoolDistr: the one pool's mark
    w.writeNull(); // the pulser's RatifyState is not read by the seed
    return w.toByteArray();
  }

  /** {@code {credential => DRepState}}, {@code DRepState = [expiry, anchor, deposit, delegs]}. */
  private static void writeDRepStates(CborWriter w) {
    w.writeMapHeader(1).writeEncoded(credentialed(DREP));
    w.writeArrayHeader(4).writeUInt(SNAPSHOT_EPOCH + DREP_ACTIVITY).writeArrayHeader(0);
    w.writeUInt(500_000_000L).writeArrayHeader(0);
  }

  /**
   * One stake snapshot: {@code [{credential => [stake, pool]}, {pool => its frozen parameters}]}.
   */
  private static void writeStakeSnapshot(CborWriter w) {
    w.writeArrayHeader(2).writeMapHeader(1);
    w.writeEncoded(credentialed(STAKER));
    w.writeArrayHeader(2).writeUInt(STAKE).writeBytes(POOL);
    w.writeMapHeader(1).writeBytes(POOL).writeArrayHeader(10);
    w.writeUInt(0L).writeUInt(0L).writeArrayHeader(0).writeUInt(0L).writeBytes(POOL_VRF);
    w.writeUInt(0L).writeUInt(0L);
    writeRatio(w, 0L, 1L);
    w.writeUInt(0L).writeEncoded(credentialed(POOL_REWARD_ACCOUNT));
  }

  /** The snapshot's protocol parameter array, at protocol version 10.0. */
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
