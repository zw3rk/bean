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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.SpoStake;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.VoteTally;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>BEAN-AR2-22</b> — bean ratified tabled governance actions in <em>tabling</em>
 * order; upstream stable-sorts them by action priority first, and the sort changes the enacted
 * <em>set</em>, not just its order.
 *
 * <p>Upstream (cardano-ledger {@code 9edd1c664054803348e5f9edfa13529e4e844284}):
 *
 * <pre>{@code
 * -- eras/conway/impl/src/Cardano/Ledger/Conway/Governance/DRepPulser.hs:370-374
 * runConwayRatify globals ratifyEnv ratifyState (RatifySignal ratifySig) =
 *   let ratifyResult =
 *         runReader
 *           ( applySTS @(RATIFY era) $
 *               TRC (ratifyEnv, ratifyState, RatifySignal $ reorderActions ratifySig)
 *           )
 *           globals
 *
 * -- eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:534-544
 * actionPriority :: GovAction era -> Int
 * actionPriority NoConfidence {} = 0
 * actionPriority UpdateCommittee {} = 1
 * actionPriority NewConstitution {} = 2
 * actionPriority HardForkInitiation {} = 3
 * actionPriority ParameterChange {} = 4
 * actionPriority TreasuryWithdrawals {} = 5
 * actionPriority InfoAction {} = 6
 *
 * reorderActions :: SS.StrictSeq (GovActionState era) -> SS.StrictSeq (GovActionState era)
 * reorderActions = SS.fromList . sortOn (actionPriority . gasAction) . toList
 * }</pre>
 *
 * <p>and {@code ratifyTransition} sets {@code rsDelayed} from {@code delayingAction govAction}
 * ({@code Conway/Rules/Ratify.hs:339, 350}), which blocks every <em>later</em> action in the same
 * boundary. Table a {@code ParameterChange} (priority 4) before a {@code HardForkInitiation}
 * (priority 3, delaying) and the two orders disagree on the enacted set: upstream enacts the hard
 * fork alone and carries the parameter change to the next epoch; bean enacted both.
 *
 * <p>{@code sortOn} is a <em>stable</em> sort, so equal-priority actions keep tabling order — the
 * invariant BEAN-AR-20260818-24 pinned. That is asserted below too.
 */
final class Regression_ar2_22_ratify_reorders_by_action_priority {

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

  /** A protocol_param_update setting {@code key} to {@code value}. */
  private static byte[] ppuSetKey(int key, int value) {
    return new CborWriter().writeMapHeader(1).writeUInt(key).writeUInt(value).toByteArray();
  }

  private static final byte[] DREP = f28(0xD1);
  private static final byte[] POOL = f28(0xB1);
  private static final byte[] CC_HOT = f28(0xC1);

  /** Everyone votes Yes on every listed action; no expiry pressure. */
  private static Inputs unanimousInputs() {
    return new Inputs(
        new DRepStakeDistribution(Map.of(new DRep.Credentialed(Credential.keyHash(DREP)), 1_000L)),
        c -> false,
        List.of(new SpoStake(Credential.keyHash(POOL), 1_000L, VoteTally.DefaultVote.NO)),
        1_000L,
        new CommitteeState(
            List.of(new CommitteeMember(Optional.of(Credential.keyHash(CC_HOT)), true)),
            Ratio.of(1, 2),
            true,
            true),
        actionId -> 1_000L,
            GovernanceEnactment.UNBOUNDED_TREASURY);
  }

  private static Map<Voter, Map<GovActionId, Vote>> yesFrom(List<GovActionId> ids) {
    Map<GovActionId, Vote> all = new LinkedHashMap<>();
    ids.forEach(id -> all.put(id, Vote.YES));
    Map<Voter, Map<GovActionId, Vote>> votes = new LinkedHashMap<>();
    votes.put(new Voter(Role.DREP_KEY, DREP), all);
    votes.put(new Voter(Role.POOL_KEY, POOL), all);
    votes.put(new Voter(Role.CC_HOT_KEY, CC_HOT), all);
    return votes;
  }

  @Test
  void aDelayingHardForkTabledSecondStillRatifiesFirstAndDefersTheParameterChange() {
    byte[] pcTx = f32(0x01);
    byte[] hfTx = f32(0x02);
    GovActionId pcId = new GovActionId(pcTx, 0);
    GovActionId hfId = new GovActionId(hfTx, 0);

    // Tabled in the order [ParameterChange (priority 4), HardForkInitiation (priority 3)]. Both are
    // supported unanimously, so ratification order alone decides the enacted set.
    GovAction pc =
        new GovAction.ParameterChange(Optional.empty(), ppuSetKey(16, 600), Optional.empty());
    GovAction hf =
        new GovAction.HardForkInitiation(Optional.empty(), new ProtocolVersion(11, 0));

    GovState gov =
        GovState.EMPTY
            .applyTx(pcTx, new TxGovernance(List.of(new ProposalProcedure(0L, f28(0xE0), pc)), Map.of()))
            .applyTx(hfTx, new TxGovernance(List.of(new ProposalProcedure(0L, f28(0xE0), hf)), Map.of()))
            .applyTx(f32(0x03), new TxGovernance(List.of(), yesFrom(List.of(pcId, hfId))));

    assertEquals(
        List.of(pcId, hfId),
        List.copyOf(gov.tabledProposals().keySet()),
        "precondition: the ParameterChange is tabled BEFORE the delaying HardForkInitiation");

    RatifyLoop.Outcome out =
        GovernanceEnactment.enactForEpoch(gov, pparams(), GovRelation.ROOT, 100, unanimousInputs());

    // Upstream: reorderActions puts the hard fork (3) ahead of the parameter change (4); the hard
    // fork is a delaying action, so rsDelayed blocks the parameter change for this boundary.
    assertEquals(
        List.of(hfId),
        out.enactedIds(),
        "the delaying HardForkInitiation ratifies alone; the ParameterChange carries forward");
    assertEquals(11, Enact.protocolVersionOf(out.pparams()).major(), "PV bumped by the hard fork");
    assertTrue(out.expiredIds().isEmpty(), "the deferred ParameterChange is kept, not expired");
  }

  @Test
  void theUpstreamPriorityTableIsReproducedExactly() {
    assertEquals(
        0, GovernanceEnactment.actionPriority(new GovAction.NoConfidence(Optional.empty())));
    assertEquals(
        1,
        GovernanceEnactment.actionPriority(
            new GovAction.UpdateCommittee(
                Optional.empty(), List.of(), List.of(), new Governance.UnitInterval(
                    java.math.BigInteger.ONE, java.math.BigInteger.TWO))));
    assertEquals(
        2,
        GovernanceEnactment.actionPriority(
            new GovAction.NewConstitution(
                Optional.empty(), Optional.of(f28(0x11)), Optional.empty())));
    assertEquals(
        3,
        GovernanceEnactment.actionPriority(
            new GovAction.HardForkInitiation(Optional.empty(), new ProtocolVersion(11, 0))));
    assertEquals(
        4,
        GovernanceEnactment.actionPriority(
            new GovAction.ParameterChange(Optional.empty(), ppuSetKey(16, 1), Optional.empty())));
    assertEquals(
        5,
        GovernanceEnactment.actionPriority(
            new GovAction.TreasuryWithdrawals(
                List.of(), List.of(), java.math.BigInteger.ZERO, Optional.empty())));
    assertEquals(6, GovernanceEnactment.actionPriority(new GovAction.InfoAction()));
  }

  @Test
  void equalPriorityActionsKeepTablingOrder() {
    // sortOn is stable: two ParameterChanges (both priority 4) must ratify in tabling order, which
    // is what BEAN-AR-20260818-24 pinned. The first sets update key 0; the second sets key 16.
    byte[] firstTx = f32(0x21);
    byte[] secondTx = f32(0x22);
    GovActionId firstId = new GovActionId(firstTx, 0);
    GovActionId secondId = new GovActionId(secondTx, 0);

    GovAction first =
        new GovAction.ParameterChange(Optional.empty(), ppuSetKey(0, 900), Optional.empty());
    GovAction second =
        new GovAction.ParameterChange(Optional.of(firstId), ppuSetKey(16, 600), Optional.empty());

    GovState gov =
        GovState.EMPTY
            .applyTx(
                firstTx,
                new TxGovernance(List.of(new ProposalProcedure(0L, f28(0xE0), first)), Map.of()))
            .applyTx(
                secondTx,
                new TxGovernance(List.of(new ProposalProcedure(0L, f28(0xE0), second)), Map.of()))
            .applyTx(f32(0x23), new TxGovernance(List.of(), yesFrom(List.of(firstId, secondId))));

    RatifyLoop.Outcome out =
        GovernanceEnactment.enactForEpoch(gov, pparams(), GovRelation.ROOT, 100, unanimousInputs());

    // The second's prev-action chain names the first, so it can only enact if the first enacted
    // BEFORE it — i.e. only if the stable sort preserved the tabling order.
    assertEquals(List.of(firstId, secondId), out.enactedIds(), "equal priority keeps tabling order");
  }
}
