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
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>LED12-1</b> — the snapshot seed dropped the snapshot's completed {@code
 * RatifyState} ({@code DRComplete}, ConwayGovState field 6), so the first post-snapshot boundary
 * re-ran {@code enactForEpoch} over the pulser with the snapshot point's <em>live</em> VState
 * committee authorizations and PState pool reward accounts instead of adopting the verdict the
 * chain already computed at the boundary into the snapshot's epoch ({@code DRepPulser.hs:468-516}).
 *
 * <p>The snapshot is hand-built at epoch 42. Its pulser carries one {@code TreasuryWithdrawals}
 * action P that the chain enacted at the boundary into 42 (recorded in {@code DRComplete}). During
 * epoch 42 the committee's cold key rotated its hot credential (live VState authorizes {@code
 * HOT_NEW}, the frozen pulser votes name {@code HOT_OLD}'s Yes), so re-tallying the frozen
 * proposals with the live committee counts zero Yes and rejects P — the opposite of the recorded
 * verdict.
 */
final class Regression_led12_1_accounting_snapshot_adopts_decoded_ratify_state {

  private static final Comparator<Credential> BY_HASH =
      Comparator.comparing(Credential::hash, Arrays::compareUnsigned);

  private static final long SNAPSHOT_EPOCH = 42L;
  private static final long TIP_SLOT = 50_000L;
  private static final byte[] TIP_HASH = bytes(32, 0x73);

  private static final byte[] POOL = bytes(28, 0x61);
  private static final byte[] POOL_VRF = bytes(32, 0x62);
  private static final Credential POOL_REWARD_ACCOUNT = Credential.keyHash(bytes(28, 0x63));

  private static final Credential STAKER = Credential.keyHash(bytes(28, 0x71));

  private static final Credential COLD = Credential.keyHash(bytes(28, 0x51));
  private static final Credential HOT_OLD = Credential.keyHash(bytes(28, 0x52));
  private static final Credential HOT_NEW = Credential.keyHash(bytes(28, 0x53));

  private static final byte[] ACTION_TX = bytes(32, 0xA1);
  private static final GovActionId ACTION = new GovActionId(ACTION_TX, 0);

  private static final long WITHDRAWAL = 1_000L;
  private static final long TREASURY = 10_000_000L;
  private static final long PROPOSAL_DEPOSIT = 2_000_000L;

  /** The served protocol parameters: Conway major 10, committee min size 1. */
  private static byte[] protocol() {
    return protocol(3L);
  }

  @Test
  @DisplayName("(-) the first boundary adopts the snapshot RatifyState verdict")
  void firstBoundaryAdoptsTheSnapshotVerdict() {
    LedgerAccountingSnapshotSeed.Seeded seed =
        LedgerAccountingSnapshotSeed.fromSnapshot(snapshot(), List.of());
    byte[] rawProtocol = protocol();
    LedgerState ledger = seed.ledger();
    ledger.seedPots(new Pots(TREASURY, 45_000_000_000_000_000L - TREASURY, 0L));

    LedgerAccountingGovernanceState.Boundary boundary =
        seed.governanceState().enact(ledger, rawProtocol, SNAPSHOT_EPOCH + 1, false);

    assertEquals(
        List.of(ACTION),
        boundary.enacted(),
        "the boundary into 43 enacts what DRComplete recorded, not what a live re-tally says");
    assertTrue(boundary.expired().isEmpty(), "nothing expires");
    assertArrayEquals(
        rawProtocol,
        boundary.candidateProtocol(),
        "the adopted post-enactment parameters become the candidate");
    assertTrue(
        boundary.state().govState().proposal(ACTION).isEmpty(),
        "the enacted action leaves the tabled set");
  }

  @Test
  @DisplayName("(-) the adopted verdict survives an encode/decode checkpoint round-trip")
  void adoptedVerdictSurvivesACheckpoint() {
    LedgerAccountingSnapshotSeed.Seeded seed =
        LedgerAccountingSnapshotSeed.fromSnapshot(snapshot(), List.of());
    byte[] checkpoint = seed.governanceState().encode();
    LedgerAccountingGovernanceState restored = LedgerAccountingGovernanceState.decode(checkpoint);
    assertArrayEquals(
        checkpoint, restored.encode(), "the adopted verdict round-trips byte-identically");

    LedgerState ledger = seed.ledger();
    ledger.seedPots(new Pots(TREASURY, 45_000_000_000_000_000L - TREASURY, 0L));
    LedgerAccountingGovernanceState.Boundary boundary =
        restored.enact(ledger, protocol(), SNAPSHOT_EPOCH + 1, false);
    assertEquals(
        List.of(ACTION),
        boundary.enacted(),
        "a restart before the first boundary must not lose the adopted verdict");
  }

  @Test
  @DisplayName("(+) the one-shot is consumed: the second boundary tallies the fresh pulser")
  void secondBoundaryUsesTheFreshPulser() {
    LedgerAccountingSnapshotSeed.Seeded seed =
        LedgerAccountingSnapshotSeed.fromSnapshot(snapshot(), List.of());
    LedgerState ledger = seed.ledger();
    ledger.seedPots(new Pots(TREASURY, 45_000_000_000_000_000L - TREASURY, 0L));
    LedgerAccountingGovernanceState.Boundary first =
        seed.governanceState().enact(ledger, protocol(), SNAPSHOT_EPOCH + 1, false);

    LedgerAccountingGovernanceState.Boundary second =
        first.state().enact(ledger, protocol(), SNAPSHOT_EPOCH + 2, false);
    assertTrue(second.enacted().isEmpty(), "nothing left to enact");
    assertTrue(second.expired().isEmpty(), "nothing left to expire");
  }

  // ---- hand-built snapshot ---------------------------------------------------------------

  /**
   * A ledger-state snapshot of epoch 42 whose pulser enacted P at the boundary into 42: the live
   * proposals and the pulser's {@code psProposals} both table P (with the pre-rotation hot key's
   * Yes), while the live VState already authorizes the rotated hot key.
   */
  private static byte[] snapshot() {
    byte[] actionState = govActionState();
    byte[] pparams = protocol();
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
    w.writeArrayHeader(2).writeUInt(TREASURY).writeUInt(45_000_000_000_000_000L - TREASURY);
    // LedgerState = [CertState, UTxOState]; CertState = [VState, PState, DState]
    w.writeArrayHeader(2).writeArrayHeader(3);
    // VState = [vsDReps, vsCommitteeState, vsNumDormantEpochs]: no DReps, the ROTATED
    // authorization.
    w.writeArrayHeader(3).writeMapHeader(0);
    w.writeMapHeader(1);
    w.writeEncoded(credentialed(COLD));
    w.writeArrayHeader(2).writeUInt(0L).writeEncoded(credentialed(HOT_NEW));
    w.writeUInt(0L);
    // PState = [psVRFKeyHashes, psStakePools]; one registered pool
    w.writeArrayHeader(2).writeMapHeader(0).writeMapHeader(1).writeBytes(POOL);
    w.writeArrayHeader(8).writeBytes(POOL_VRF).writeUInt(0L).writeUInt(0L);
    writeRatio(w, 0L, 1L);
    w.writeEncoded(credentialed(POOL_REWARD_ACCOUNT));
    w.writeArrayHeader(0).writeArrayHeader(0).writeNull();
    // DState = [dsAccounts]; an account is [rewards, deposit, pool, drep]
    w.writeArrayHeader(1).writeMapHeader(1);
    w.writeEncoded(credentialed(STAKER));
    w.writeArrayHeader(4).writeUInt(0L).writeUInt(2_000_000L).writeBytes(POOL).writeNull();
    // UTxOState = [utxo, deposited, fees, govState, instantStake, donation]
    w.writeArrayHeader(6).writeMapHeader(0).writeUInt(0L).writeUInt(0L);
    w.writeEncoded(govState(actionState, pparams));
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
    w.writeUInt(9L).writeBytes(POOL_VRF).writeUInt(9L);
    // The header state: its tip is [era index, [slot, hash, block number]], era 6 being Conway.
    w.writeArrayHeader(2).writeArrayHeader(1).writeArrayHeader(2).writeUInt(6L);
    w.writeArrayHeader(3).writeUInt(TIP_SLOT).writeBytes(TIP_HASH).writeUInt(0L);
    w.writeUInt(0L);
    return w.toByteArray();
  }

  /**
   * ConwayGovState: the live proposals table P (with the pre-rotation vote), the committee seats
   * the cold key at term 100 with quorum one half, cur/prev pparams identical, and the pulser
   * records P as enacted.
   */
  private static byte[] govState(byte[] actionState, byte[] pparams) {
    CborWriter w = new CborWriter().writeArrayHeader(7);
    // idx 0: proposals = [roots, omap]
    w.writeArrayHeader(2).writeArrayHeader(4);
    for (int root = 0; root < 4; root++) {
      w.writeArrayHeader(0);
    }
    w.writeArrayHeader(1).writeEncoded(actionState);
    // idx 1: committee = SJust [members, threshold]
    w.writeArrayHeader(1).writeArrayHeader(2);
    w.writeMapHeader(1);
    w.writeEncoded(credentialed(COLD)).writeUInt(100L);
    writeRatio(w, 1L, 2L);
    w.writeNull(); // the constitution is not read
    w.writeEncoded(pparams).writeEncoded(pparams);
    w.writeNull(); // futurePParams is not read by the seed
    // idx 6: dRepPulsingState = [pulsing, ratify]
    w.writeArrayHeader(2);
    // pulsing = [psProposals, psDRepDistr, psDRepState, psPoolDistr]
    w.writeArrayHeader(4).writeArrayHeader(1).writeEncoded(actionState);
    w.writeMapHeader(0).writeMapHeader(0).writeMapHeader(0);
    // ratify = [enactState, enacted, expired, delayed]
    w.writeArrayHeader(4);
    w.writeArrayHeader(7)
        .writeNull()
        .writeNull()
        .writeEncoded(pparams)
        .writeNull()
        .writeUInt(1_000L)
        .writeMapHeader(0);
    w.writeArrayHeader(4);
    for (int root = 0; root < 4; root++) {
      w.writeArrayHeader(0);
    }
    w.writeArrayHeader(1).writeEncoded(actionState);
    w.writeArrayHeader(0);
    w.writeBool(false);
    return w.toByteArray();
  }

  /**
   * One {@code GovActionState}: id (tx, 0), the pre-rotation hot key's Yes, no DRep or pool votes,
   * a TreasuryWithdrawals procedure of {@code WITHDRAWAL} to the staker's account, proposed in 42,
   * expiring after 100.
   */
  private static byte[] govActionState() {
    CborWriter w = new CborWriter().writeArrayHeader(7);
    w.writeArrayHeader(2).writeBytes(ACTION_TX).writeUInt(0L); // gasId
    w.writeMapHeader(1); // gasCommitteeVotes: HOT_OLD votes Yes (0/1/2 = No/Yes/Abstain)
    w.writeEncoded(credentialed(HOT_OLD)).writeUInt(1L);
    w.writeMapHeader(0); // gasDRepVotes
    w.writeMapHeader(0); // gasStakePoolVotes
    // gasProposalProcedure = [deposit, reward_account, gov_action, anchor]
    w.writeArrayHeader(4).writeUInt(PROPOSAL_DEPOSIT).writeBytes(rewardAccount());
    w.writeArrayHeader(3).writeUInt(2L); // TreasuryWithdrawals = [discriminant, map, guardrail]
    w.writeMapHeader(1).writeBytes(rewardAccount()).writeUInt(WITHDRAWAL);
    w.writeNull(); // no guardrail script
    w.writeNull(); // no anchor
    w.writeUInt(SNAPSHOT_EPOCH); // gasProposedIn
    w.writeUInt(100L); // gasExpiresAfter
    return w.toByteArray();
  }

  /** A testnet stake-key reward account (CIP-19 type 14). */
  private static byte[] rewardAccount() {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    Arrays.fill(a, 1, 29, (byte) 0x77);
    return a;
  }

  /** A Conway positional pparams array with ρ = {@code rhoNum}/1000. */
  private static byte[] protocol(long rhoNum) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int index = 0; index < 31; index++) {
      if (index == 6) {
        w.writeUInt(500_000_000L);
      } else if (index == 8) {
        w.writeUInt(500L); // nOpt
      } else if (index == 9 || index == 10 || index == 11 || index == 30) {
        writeRatio(w, index == 10 ? rhoNum : 0L, 1000L);
      } else if (index == 12) {
        w.writeArrayHeader(2).writeUInt(10L).writeUInt(0L); // protocol version 10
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
      } else if (index == 24) {
        w.writeUInt(1L); // committeeMinSize: the one live member is a healthy committee
      } else {
        w.writeUInt(index);
      }
    }
    return w.toByteArray();
  }

  private static Map<Credential, Long> stakes() {
    Map<Credential, Long> stakes = new TreeMap<>(BY_HASH);
    stakes.put(STAKER, 9L);
    return stakes;
  }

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

  private static void writeRatio(CborWriter w, long numerator, long denominator) {
    w.writeTag(30L).writeArrayHeader(2).writeUInt(numerator).writeUInt(denominator);
  }
}
