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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.SpoStake;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Increment 6 step 5, end-to-end: from accumulated {@link GovState} + the epoch's stake/committee
 * inputs, {@link GovernanceEnactment#enactForEpoch} ratifies a tabled action and enacts it into the
 * served pparams — composing GovVotes → VoteTally → RatifyThresholds → RatifyLoop → Enact.
 */
final class GovernanceEnactmentTest {

  private static byte[] f32(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] f28(int b) {
    byte[] a = new byte[28];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A 31-field Conway PParams array: idx 12 = [10,0]; idx 22/23 = all-½ pool/drep thresholds. */
  private static byte[] pparams() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(10).writeUInt(0); // protocol_version
      } else if (i == 22) {
        w.writeArrayHeader(5); // pool_voting_thresholds
        for (int k = 0; k < 5; k++) {
          w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else if (i == 23) {
        w.writeArrayHeader(10); // drep_voting_thresholds
        for (int k = 0; k < 10; k++) {
          w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  /** A PV-9 (Conway bootstrap) variant of {@link #pparams()} — only idx 12 differs ([9,0]). */
  private static byte[] pparams9() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(9).writeUInt(0); // protocol_version: bootstrap
      } else if (i == 22) {
        w.writeArrayHeader(5);
        for (int k = 0; k < 5; k++) {
          w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else if (i == 23) {
        w.writeArrayHeader(10);
        for (int k = 0; k < 10; k++) {
          w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  @Test
  void bootstrapEnactsParameterChangeOnCommitteeAloneWithoutDReps() {
    byte[] txId = f32(0x03);
    byte[] ccHot = f28(0xC1);
    GovActionId id = new GovActionId(txId, 0);
    // A non-security ParameterChange touching only the DRep economic group (key 10) — post-bootstrap
    // this needs a DRep economic-group vote (½ here); in bootstrap the DRep gate is waived and SPOs
    // do not vote on a non-security change, so the committee alone can enact it.
    byte[] ppu = new CborWriter().writeMapHeader(1).writeUInt(10).writeUInt(1).toByteArray();
    GovAction change = new GovAction.ParameterChange(Optional.empty(), ppu, Optional.empty());
    GovState gov =
        GovState.EMPTY
            .applyTx(
                txId,
                new TxGovernance(List.of(new ProposalProcedure(0L, f28(0xE0), change)), Map.of()))
            .applyTx(
                f32(0x04),
                new TxGovernance(
                    List.of(),
                    Map.of(new Voter(Role.CC_HOT_KEY, ccHot), Map.of(id, Vote.YES))));

    // No DReps registered or voting, no SPO votes — only the committee approves.
    Inputs inputs =
        new Inputs(
            new DRepStakeDistribution(Map.of()),
            c -> false,
            List.of(),
            0L,
            new CommitteeState(
                List.of(new CommitteeMember(Optional.of(Credential.keyHash(ccHot)), true)),
                Ratio.of(1, 2),
                true,
                true),
            actionId -> 1_000L,
            GovernanceEnactment.UNBOUNDED_TREASURY);

    // Bootstrap (PV9): the DRep gate is waived → committee approval alone ratifies + enacts it.
    RatifyLoop.Outcome boot =
        GovernanceEnactment.enactForEpoch(gov, pparams9(), GovRelation.ROOT, 100, inputs);
    assertEquals(List.of(id), boot.enactedIds());

    // Post-bootstrap (PV10): the DRep economic threshold (½) is unmet (no DReps) → not enacted.
    RatifyLoop.Outcome post =
        GovernanceEnactment.enactForEpoch(gov, pparams(), GovRelation.ROOT, 100, inputs);
    assertTrue(post.enactedIds().isEmpty());
  }

  @Test
  void ratifiesAndEnactsAHardForkFromAccumulatedGovState() {
    byte[] txId = f32(0x01);
    byte[] drep = f28(0xD1);
    byte[] pool = f28(0xB1);
    byte[] ccHot = f28(0xC1);
    GovActionId id = new GovActionId(txId, 0);

    // A HardForkInitiation (PV 11) tabled by tx `txId`, then unanimously voted Yes by a DRep, an
    // SPO and a committee member.
    GovAction hardFork =
        new GovAction.HardForkInitiation(Optional.empty(), new ProtocolVersion(11, 0));
    GovState gov =
        GovState.EMPTY
            .applyTx(
                txId,
                new TxGovernance(List.of(new ProposalProcedure(0L, f28(0xE0), hardFork)), Map.of()))
            .applyTx(
                f32(0x02),
                new TxGovernance(
                    List.of(),
                    Map.of(
                        new Voter(Role.DREP_KEY, drep), Map.of(id, Vote.YES),
                        new Voter(Role.POOL_KEY, pool), Map.of(id, Vote.YES),
                        new Voter(Role.CC_HOT_KEY, ccHot), Map.of(id, Vote.YES))));

    Inputs inputs =
        new Inputs(
            new DRepStakeDistribution(
                Map.of(new DRep.Credentialed(Credential.keyHash(drep)), 1_000L)),
            c -> false, // no DReps expired
            List.of(new SpoStake(Credential.keyHash(pool), 1_000L, VoteTally.DefaultVote.NO)),
            1_000L, // total active stake
            new CommitteeState(
                List.of(new CommitteeMember(Optional.of(Credential.keyHash(ccHot)), true)),
                Ratio.of(1, 2),
                true,
                true),
            actionId -> 1_000L,
            GovernanceEnactment.UNBOUNDED_TREASURY); // expires well after the current epoch

    RatifyLoop.Outcome out =
        GovernanceEnactment.enactForEpoch(gov, pparams(), GovRelation.ROOT, 100, inputs);

    assertEquals(List.of(id), out.enactedIds()); // the hard fork ratified + enacted
    assertEquals(11, Enact.protocolVersionOf(out.pparams()).major()); // PV bumped in served pparams
    assertTrue(out.expiredIds().isEmpty());
  }

  @Test
  void doesNotEnactWhenDRepSupportBelowThreshold() {
    byte[] txId = f32(0x01);
    byte[] drep = f28(0xD1);
    GovActionId id = new GovActionId(txId, 0);
    GovAction hardFork =
        new GovAction.HardForkInitiation(Optional.empty(), new ProtocolVersion(11, 0));
    // DRep votes NO → DRep ratio 0 < ½ → not accepted.
    GovState gov =
        GovState.EMPTY
            .applyTx(
                txId,
                new TxGovernance(List.of(new ProposalProcedure(0L, f28(0xE0), hardFork)), Map.of()))
            .applyTx(
                f32(0x02),
                new TxGovernance(
                    List.of(), Map.of(new Voter(Role.DREP_KEY, drep), Map.of(id, Vote.NO))));

    Inputs inputs =
        new Inputs(
            new DRepStakeDistribution(
                Map.of(new DRep.Credentialed(Credential.keyHash(drep)), 1_000L)),
            c -> false,
            List.of(),
            0L,
            new CommitteeState(List.of(), Ratio.of(1, 2), true, true),
            actionId -> 1_000L,
            GovernanceEnactment.UNBOUNDED_TREASURY);

    RatifyLoop.Outcome out =
        GovernanceEnactment.enactForEpoch(gov, pparams(), GovRelation.ROOT, 100, inputs);
    assertTrue(out.enactedIds().isEmpty());
    assertEquals(10, Enact.protocolVersionOf(out.pparams()).major()); // unchanged
  }
}
