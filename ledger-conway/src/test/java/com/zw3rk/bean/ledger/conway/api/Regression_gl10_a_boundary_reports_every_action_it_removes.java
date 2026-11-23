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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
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
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingGovernanceState.Boundary;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.RationalView;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Events;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * GL10: a boundary reports every governance action it removes. The fold removed the competing
 * siblings and descendants of an enacted or expired action and returned their deposits (WS50,
 * L-GOVPRUNE), but reported only the enacted and the expired ids, so a sibling dropped by an
 * enactment appeared nowhere (mainnet: ParameterChange dfdac592...#0, dropped at the boundary into
 * 614 when c21b00f9...#0 enacted; Koios dropped_epoch 614, the fold's report had nothing, its
 * deposits were exact). {@code Boundary.removed()} is the whole removal set upstream returns
 * deposits for ({@code allRemovedGovActions}, cardano-ledger {@code a8202cd7f3} {@code
 * Conway/Rules/Epoch.hs:318-333}), db-sync's {@code dropped_epoch}.
 */
final class Regression_gl10_a_boundary_reports_every_action_it_removes {

  private static final byte[] POOL = bytes(28, 0x61);
  private static final byte[] VRF = bytes(32, 0x62);
  private static final Credential STAKER = Credential.keyHash(bytes(28, 0x71));
  private static final Credential DREP = Credential.keyHash(bytes(28, 0x72));
  private static final Credential COLD = Credential.keyHash(bytes(28, 0x73));
  private static final Credential HOT = Credential.keyHash(bytes(28, 0x74));
  private static final Credential COLD_2 = Credential.keyHash(bytes(28, 0x75));

  @org.junit.jupiter.api.Test
  void theBoundaryReportsACompetingSiblingItRemoves() {
    GovActionId enactedId = action(0x95, 0);
    GovActionId siblingId = action(0x96, 0);
    Credential siblingReturn = Credential.keyHash(bytes(28, 0x97));
    GovAction.ParameterChange enactedAction =
        new GovAction.ParameterChange(
            Optional.empty(), new CborWriter().writeMapHeader(0).toByteArray(), Optional.empty());
    GovAction.ParameterChange siblingAction =
        new GovAction.ParameterChange(
            Optional.empty(), new CborWriter().writeMapHeader(0).toByteArray(), Optional.empty());
    GovState gov =
        GovState.seeded(
            Map.of(
                enactedId, new ProposalProcedure(9L, rewardAccount(STAKER), enactedAction),
                siblingId, new ProposalProcedure(6L, rewardAccount(siblingReturn), siblingAction)),
            Map.of(enactedId, allYesVotes()));
    DRep credentialed = new DRep.Credentialed(DREP);
    LedgerAccountingGovernanceState before =
        LedgerAccountingGovernanceState.fromSnapshot(
            snapshot(
                gov,
                Map.of(enactedId, 10L, siblingId, 10L),
                Map.of(COLD, 20L),
                Ratio.of(1L, 2L),
                new DRepStakeDistribution(Map.of(credentialed, 9L))),
            VoteDelegationState.restore(Map.of(STAKER, credentialed), Set.of(DREP)),
            Map.of(COLD, Optional.of(HOT)),
            0L);
    LedgerState ledger = ledgerAt(0L);
    ledger.seedRegisteredStake(List.of(siblingReturn));
    ledger.seedProposalDeposits(gov.tabledProposals(), Map.of(enactedId, 10L, siblingId, 10L));

    Boundary boundary = before.enact(ledger, protocol(), 1L, false);

    assertEquals(List.of(enactedId), boundary.enacted());
    assertTrue(boundary.state().govState().proposal(enactedId).isEmpty());
    assertTrue(
        boundary.state().govState().proposal(siblingId).isEmpty(),
        "a competing sibling is removed when its purpose enacts");
    assertEquals(9L, ledger.rewardBalanceOf(STAKER));
    assertEquals(
        6L, ledger.rewardBalanceOf(siblingReturn), "the competing sibling's deposit returns too");
    assertEquals(List.of(), boundary.expired(), "nothing expired");
    assertTrue(boundary.removed().contains(siblingId), "the removed sibling is reported");
    assertTrue(boundary.removed().contains(enactedId), "so is the enacted action");
    assertEquals(2, boundary.removed().size());
  }

  private static SnapshotGovState snapshot(
      GovState gov,
      Map<GovActionId, Long> expiry,
      Map<Credential, Long> committee,
      Ratio threshold,
      DRepStakeDistribution distribution) {
    return new SnapshotGovState(
        gov,
        committee,
        threshold,
        expiry,
        List.of(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
        distribution,
        Map.of(DREP, 20L),
        Map.of(Credential.keyHash(POOL), 9L));
  }

  private static LedgerState ledgerAt(long epoch) {
    LedgerState ledger = new LedgerState();
    StakeSnapshot snapshot = snapshotStake();
    ledger.seedSnapshots(snapshot, snapshot, snapshot, epoch);
    ledger.seedPoolVrf(
        new PoolDistribution(List.of(new PoolDistribution.PoolStake(POOL, VRF, 1L, 1L, 9L)), 9L));
    ledger.seedDelegations(Map.of(STAKER, POOL));
    ledger.seedRewards(Map.of(STAKER, 0L));
    return ledger;
  }

  private static StakeSnapshot snapshotStake() {
    return new StakeSnapshot(Map.of(STAKER, 9L), Map.of(STAKER, POOL));
  }

  private static Map<Voter, Vote> allYesVotes() {
    return Map.of(
        new Voter(Role.DREP_KEY, DREP.hash()),
        Vote.YES,
        new Voter(Role.POOL_KEY, POOL),
        Vote.YES,
        new Voter(Role.CC_HOT_KEY, HOT.hash()),
        Vote.YES);
  }

  private static ProposalProcedure proposal(GovAction action, long deposit) {
    return new ProposalProcedure(deposit, rewardAccount(STAKER), action);
  }

  private static GovActionId action(int fill, int index) {
    return new GovActionId(bytes(32, fill), index);
  }

  private static Events emptyEvents() {
    return new Events(List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
  }

  private static LedgerStateEventProjection.Credential neutral(Credential credential) {
    return new LedgerStateEventProjection.Credential(credential.isScript(), credential.hash());
  }

  private static byte[] rewardAccount(Credential credential) {
    byte[] reward = new byte[29];
    reward[0] = (byte) (credential.isScript() ? 0xf0 : 0xe0);
    System.arraycopy(credential.hash(), 0, reward, 1, 28);
    return reward;
  }

  private static RationalView rational(long numerator, long denominator) {
    return new RationalView(BigInteger.valueOf(numerator), BigInteger.valueOf(denominator));
  }

  private static String genesisCommittee() {
    return """
    {
      "committee": {
        "members": {
          "keyHash-73737373737373737373737373737373737373737373737373737373": 20
        },
        "threshold": { "numerator": 1, "denominator": 2 }
      }
    }
    """;
  }

  private static byte[] protocol() {
    CborWriter writer = new CborWriter().writeArrayHeader(31);
    for (int index = 0; index < 31; index++) {
      if (index == 12) {
        writer.writeArrayHeader(2).writeUInt(9L).writeUInt(0L);
      } else if (index == 22) {
        writeRatios(writer, 5);
      } else if (index == 23) {
        writeRatios(writer, 10);
      } else if (index == 24) {
        writer.writeUInt(1L);
      } else if (index == 25) {
        writer.writeUInt(100L);
      } else {
        writer.writeUInt(0L);
      }
    }
    return writer.toByteArray();
  }

  /**
   * {@link #protocol} with protocol major 10 (post-bootstrap): the DRep-gate waiver and the
   * committee min-size bypass no longer apply, so a {@code ParameterChange}/{@code
   * NewConstitution}/{@code HardForkInitiation}/{@code TreasuryWithdrawals} with no healthy
   * committee cannot ratify by any vote ({@code RatifyThresholds.committeeThreshold}'s {@code
   * NoVotingThreshold} case).
   */
  private static byte[] protocolMajor10() {
    CborWriter writer = new CborWriter().writeArrayHeader(31);
    for (int index = 0; index < 31; index++) {
      if (index == 12) {
        writer.writeArrayHeader(2).writeUInt(10L).writeUInt(0L);
      } else if (index == 22) {
        writeRatios(writer, 5);
      } else if (index == 23) {
        writeRatios(writer, 10);
      } else if (index == 24) {
        writer.writeUInt(1L);
      } else if (index == 25) {
        writer.writeUInt(100L);
      } else {
        writer.writeUInt(0L);
      }
    }
    return writer.toByteArray();
  }

  private static void writeRatios(CborWriter writer, int count) {
    writer.writeArrayHeader(count);
    for (int index = 0; index < count; index++) {
      writer.writeTag(30L).writeArrayHeader(2).writeUInt(0L).writeUInt(1L);
    }
  }

  private static List<byte[]> topLevelFields(byte[] encoded) {
    CborReader reader = new CborReader(MemorySegment.ofArray(encoded));
    assertEquals(15L, reader.readArrayHeader());
    List<byte[]> fields = new ArrayList<>(15);
    for (int index = 0; index < 15; index++) {
      fields.add(reader.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    }
    assertFalse(reader.hasRemaining());
    return fields;
  }

  private static byte[] replaceField(List<byte[]> fields, int replaced, byte[] value) {
    CborWriter writer = new CborWriter().writeArrayHeader(fields.size());
    for (int index = 0; index < fields.size(); index++) {
      writer.writeEncoded(index == replaced ? value : fields.get(index));
    }
    return writer.toByteArray();
  }

  private static void writeCredential(CborWriter writer, Credential credential) {
    writer.writeArrayHeader(2).writeBool(credential.isScript()).writeBytes(credential.hash());
  }

  private static byte[] bytes(int count, int fill) {
    byte[] value = new byte[count];
    Arrays.fill(value, (byte) fill);
    return value;
  }
}
