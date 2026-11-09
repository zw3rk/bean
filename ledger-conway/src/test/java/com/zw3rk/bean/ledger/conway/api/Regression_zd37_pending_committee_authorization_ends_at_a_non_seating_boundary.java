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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingGovernanceState.Boundary;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * ZD37: a hot-key authorization pended for a cold that no boundary has seated does not outlive the
 * boundary that does not seat it, even while an {@code UpdateCommittee} proposing the cold stays
 * tabled.
 *
 * <p>Upstream intersects the VState committee state with the members of the committee as enacted,
 * at every boundary: {@code vsCommitteeStateL %~ updateCommitteeState (govState1 ^.
 * cgsCommitteeL)}, {@code updateCommitteeState c (CommitteeState creds) = CommitteeState $
 * Map.intersection creds members} (cardano-ledger {@code 9df9f98c}, {@code
 * Conway/Rules/Epoch.hs:341-348, :423-427}). bean kept the authorization while a tabled {@code
 * UpdateCommittee} named the cold, so a postponed {@code UpdateCommittee} later seated the member
 * with a hot key the chain no longer had.
 */
final class Regression_zd37_pending_committee_authorization_ends_at_a_non_seating_boundary {

  private static final byte[] POOL = bytes(28, 0x61);
  private static final byte[] VRF = bytes(32, 0x62);
  private static final Credential STAKER = Credential.keyHash(bytes(28, 0x71));
  private static final Credential DREP = Credential.keyHash(bytes(28, 0x72));
  private static final Credential COLD = Credential.keyHash(bytes(28, 0x73));
  private static final Credential HOT = Credential.keyHash(bytes(28, 0x74));
  private static final Credential COLD_2 = Credential.keyHash(bytes(28, 0x75));
  private static final Credential HOT_2 = Credential.keyHash(bytes(28, 0x76));

  /** (−) The UpdateCommittee gathers no votes, stays tabled; the pended authorization is gone. */
  @Test
  void aTabledUpdateCommitteeDoesNotKeepThePendingAuthorizationAlive() {
    GovActionId updateId = new GovActionId(bytes(32, 0x40), 0);
    LedgerAccountingGovernanceState before = state(updateId, Map.of());
    assertEquals(16, topLevelArity(before.encode()), "precondition: one authorization pends");
    LedgerState ledger = ledgerAt(0L);
    ledger.seedProposalDeposits(
        Map.of(updateId, before.govState().proposal(updateId).orElseThrow()),
        Map.of(updateId, 10L));

    Boundary boundary = before.enact(ledger, protocol(), 1L, false);

    assertTrue(boundary.enacted().isEmpty(), "the UpdateCommittee is not ratified");
    assertTrue(
        boundary.state().govState().proposal(updateId).isPresent(), "and it stays tabled");
    assertEquals(
        15, topLevelArity(boundary.state().encode()), "the authorization did not survive it");
  }

  /** (+) The seating boundary still applies the pended key (the neighbour LED8-1 pins). */
  @Test
  void theSeatingBoundaryStillAppliesThePendingAuthorization() {
    GovActionId updateId = new GovActionId(bytes(32, 0x41), 0);
    LedgerAccountingGovernanceState before = state(updateId, allYesVotes());
    LedgerState ledger = ledgerAt(0L);
    ledger.seedProposalDeposits(
        Map.of(updateId, before.govState().proposal(updateId).orElseThrow()),
        Map.of(updateId, 10L));

    Boundary boundary = before.enact(ledger, protocol(), 1L, false);

    assertEquals(List.of(updateId), boundary.enacted());
    assertEquals(
        neutral(HOT_2),
        boundary.state().committee().orElseThrow().members().stream()
            .filter(m -> m.cold().equals(neutral(COLD_2)))
            .findFirst()
            .orElseThrow()
            .hot()
            .orElseThrow());
  }

  // ---- fixtures (as Regression_led8_1_...) ------------------------------------------------

  private static LedgerAccountingGovernanceState state(
      GovActionId updateId, Map<Governance.Voter, Governance.Vote> votes) {
    GovAction.UpdateCommittee update =
        new GovAction.UpdateCommittee(
            Optional.empty(),
            List.of(),
            List.of(new Governance.CommitteeMember(COLD_2, 30L)),
            new Governance.UnitInterval(BigInteger.ONE, BigInteger.valueOf(2L)));
    return LedgerAccountingGovernanceState.fromSnapshot(
        snapshot(
            GovState.seeded(
                Map.of(updateId, new ProposalProcedure(5L, rewardAccount(STAKER), update)),
                Map.of(updateId, votes)),
            Map.of(updateId, 10L),
            Map.of(COLD, 20L)),
        VoteDelegationState.restore(Map.of(STAKER, new DRep.Credentialed(DREP)), Set.of(DREP)),
        // COLD authorizes at once; COLD_2 authorizes ahead of being seated.
        Map.of(COLD, Optional.of(HOT), COLD_2, Optional.of(HOT_2)),
        0L);
  }

  private static Map<Governance.Voter, Governance.Vote> allYesVotes() {
    return Map.of(
        new Governance.Voter(Governance.Role.DREP_KEY, DREP.hash()),
        Governance.Vote.YES,
        new Governance.Voter(Governance.Role.POOL_KEY, POOL),
        Governance.Vote.YES,
        new Governance.Voter(Governance.Role.CC_HOT_KEY, HOT.hash()),
        Governance.Vote.YES);
  }

  private static long topLevelArity(byte[] encoded) {
    return new CborReader(MemorySegment.ofArray(encoded)).readArrayHeader();
  }

  private static SnapshotGovState snapshot(
      GovState gov, Map<GovActionId, Long> expiry, Map<Credential, Long> committee) {
    return new SnapshotGovState(
        gov,
        committee,
        Ratio.of(1L, 2L),
        expiry,
        List.of(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
        new DRepStakeDistribution(Map.of(new DRep.Credentialed(DREP), 9L)),
        Map.of(DREP, 20L),
        Map.of(Credential.keyHash(POOL), 9L));
  }

  private static LedgerState ledgerAt(long epoch) {
    LedgerState ledger = new LedgerState();
    StakeSnapshot snapshot = new StakeSnapshot(Map.of(STAKER, 9L), Map.of(STAKER, POOL));
    ledger.seedSnapshots(snapshot, snapshot, snapshot, epoch);
    ledger.seedPoolVrf(
        new PoolDistribution(List.of(new PoolDistribution.PoolStake(POOL, VRF, 1L, 1L, 9L)), 9L));
    ledger.seedDelegations(Map.of(STAKER, POOL));
    ledger.seedRewards(Map.of(STAKER, 0L));
    return ledger;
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

  private static void writeRatios(CborWriter writer, int count) {
    writer.writeArrayHeader(count);
    for (int index = 0; index < count; index++) {
      writer.writeArrayHeader(2).writeUInt(1L).writeUInt(2L);
    }
  }

  private static byte[] bytes(int count, int fill) {
    byte[] out = new byte[count];
    Arrays.fill(out, (byte) fill);
    return out;
  }
}
