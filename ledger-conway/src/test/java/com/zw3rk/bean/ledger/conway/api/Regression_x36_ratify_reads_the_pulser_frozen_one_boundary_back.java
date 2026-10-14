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

import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.alwaysAbstain;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.bytes;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.credentialed;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.drepRegistration;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.drepUnregistration;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.drepVotes;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.ledgerAt;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.poolVotes;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.proposals;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.voteDelegation;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * X36: RATIFY at the boundary into {@code E + 1} reads every input of the DRep pulser frozen at the
 * boundary into {@code E}, not only its proposals and votes (T5): the DRep stake distribution, the
 * DRep expiries, the stake-pool distribution with each pool's default vote, and the committee's hot
 * keys and resignations. The accounting projection read all of these live at the boundary that
 * decides, so a DRep unregistered, a vote delegation moved, a hot key resigned or a reward account
 * re-delegated during {@code E} changed a verdict the chain had already frozen.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/
 * Conway/}: {@code setFreshDRepPulsingState} freezes, at the end of each boundary, {@code
 * dpAccounts}, {@code dpInstantStake}, {@code dpStakePoolDistr}, {@code dpDRepState = vsDReps},
 * {@code dpCurrentEpoch}, {@code dpCommitteeState = vsCommitteeState}, {@code dpEnactState}, {@code
 * dpProposals}, {@code dpProposalDeposits} and {@code dpStakePools} ({@code Governance.hs:497-514},
 * called from {@code Rules/Epoch.hs:376}); {@code finishDRepPulser} builds the next boundary's
 * {@code RatifyEnv} from those fields alone ({@code Governance/DRepPulser.hs:386-407}), and RATIFY
 * reads the DRep expiry ({@code Rules/Ratify.hs:264-267}), the committee's hot keys ({@code
 * :143-161}) and the pools' default votes ({@code :215-221}) from it. {@code
 * cardano-ledger-conway-1.22.1.0} has the same bodies ({@code Governance.hs:499-516}, {@code
 * Epoch.hs:379}; {@code DRepPulser.hs:394-415}; {@code Ratify.hs} same lines).
 *
 * <p>Each case tables one action in epoch 10 and votes on it in epoch 10: the boundary into 11
 * freezes it, a transaction of epoch 11 changes one input, and the boundary into 12 decides by the
 * frozen one. Thresholds are 1/2.
 */
final class Regression_x36_ratify_reads_the_pulser_frozen_one_boundary_back {

  private static final HexFormat HEX = HexFormat.of();
  private static final long CONWAY_EPOCH = 10L;
  private static final long DREP_ACTIVITY = 100L;

  private static final Credential YES_DREP = Credential.keyHash(bytes(28, 0xA1));
  private static final Credential NO_DREP = Credential.keyHash(bytes(28, 0xA2));
  private static final Credential STAKER_A = Credential.keyHash(bytes(28, 0xB1));
  private static final Credential STAKER_B = Credential.keyHash(bytes(28, 0xB2));

  /** The return account of every action: no stake, no delegation, so no deposit counts. */
  private static final Credential RETURN = Credential.keyHash(bytes(28, 0xB3));

  /** The reward account of the silent pool. */
  private static final Credential SILENT_ACCOUNT = Credential.keyHash(bytes(28, 0xB4));

  private static final byte[] POOL_1 = bytes(28, 0x51);
  private static final byte[] POOL_2 = bytes(28, 0x52);

  /** The fixture's one genesis committee member (term 1000) and the hot key it authorizes. */
  private static final Credential COLD = Credential.keyHash(bytes(28, 0x73));

  private static final Credential HOT = Credential.keyHash(bytes(28, 0x74));

  // ---- fail before the fix -------------------------------------------------------------------

  /**
   * The visible case. The Yes DRep holds 9 and the No DRep 8 when the motion is frozen; the Yes
   * DRep unregisters in epoch 11. Upstream counts its frozen 9 and its frozen Yes: 9/17. The
   * projection found it unregistered and expired at the boundary: 0/8.
   */
  @Test
  void aDRepUnregisteredAfterTheFreezeStillCountsWithItsFrozenStake() {
    ProjectionGovernanceChain chain = splitDReps();
    GovActionId motion = noConfidenceVotedYesByTheYesDRep(chain);
    assertEquals(List.of(), chain.boundary(CONWAY_EPOCH + 1, ledger(11L), 1, 2).enacted());

    chain.tx(CONWAY_EPOCH + 1, Governance.TxGovernance.EMPTY, drepUnregistration(YES_DREP));

    assertEquals(
        List.of(motion),
        chain.boundary(CONWAY_EPOCH + 2, ledger(12L), 1, 2).enacted(),
        "the pulser froze the Yes DRep registered, with 9 of 17");
  }

  /** As above, with the state taken through a checkpoint between the freeze and the tally. */
  @Test
  void theFrozenPulserSurvivesACheckpoint() {
    ProjectionGovernanceChain chain = splitDReps();
    GovActionId motion = noConfidenceVotedYesByTheYesDRep(chain);
    chain.boundary(CONWAY_EPOCH + 1, ledger(11L), 1, 2);
    chain.tx(CONWAY_EPOCH + 1, Governance.TxGovernance.EMPTY, drepUnregistration(YES_DREP));

    chain.state(LedgerAccountingGovernanceState.decode(chain.state().encode()));

    assertEquals(List.of(motion), chain.boundary(CONWAY_EPOCH + 2, ledger(12L), 1, 2).enacted());
  }

  /**
   * Staker A (9) delegates to the Yes DRep when the motion is frozen and moves to the No DRep in
   * epoch 11. Upstream: 9/17 from the frozen accounts. The projection: 0/17 from the live ones.
   */
  @Test
  void aVoteDelegationMovedAfterTheFreezeCountsOnlyFromTheNextFreeze() {
    ProjectionGovernanceChain chain = splitDReps();
    GovActionId motion = noConfidenceVotedYesByTheYesDRep(chain);
    assertEquals(List.of(), chain.boundary(CONWAY_EPOCH + 1, ledger(11L), 1, 2).enacted());

    chain.tx(
        CONWAY_EPOCH + 1,
        Governance.TxGovernance.EMPTY,
        voteDelegation(STAKER_A, credentialed(NO_DREP)));

    assertEquals(
        List.of(motion),
        chain.boundary(CONWAY_EPOCH + 2, ledger(12L), 1, 2).enacted(),
        "the frozen accounts delegate staker A to the Yes DRep");
  }

  /**
   * The committee member authorizes its hot key and votes Yes on a new constitution in epoch 10,
   * and resigns in epoch 11. Upstream reads the frozen committee state: the hot key's Yes, 1/1, and
   * one active member. The projection read the resignation: no active member, so no constitution
   * could pass.
   */
  @Test
  void aCommitteeMemberResignedAfterTheFreezeStillVotesWithItsFrozenHotKey() {
    ProjectionGovernanceChain chain =
        ProjectionGovernanceChain.conwayFrom(CONWAY_EPOCH, DREP_ACTIVITY);
    chain.tx(
        CONWAY_EPOCH,
        Governance.TxGovernance.EMPTY,
        drepRegistration(YES_DREP),
        voteDelegation(STAKER_A, credentialed(YES_DREP)),
        voteDelegation(STAKER_B, credentialed(YES_DREP)),
        authorizeHot(COLD, HOT));
    GovActionId constitution =
        new GovActionId(
            chain.tx(
                CONWAY_EPOCH, proposals(new GovAction.NewConstitution(Optional.empty()), RETURN)),
            0);
    chain.tx(CONWAY_EPOCH, drepVotes(constitution, Map.of(YES_DREP, Vote.YES)));
    chain.tx(CONWAY_EPOCH, committeeVotes(constitution, Map.of(HOT, Vote.YES)));
    assertEquals(List.of(), chain.boundary(CONWAY_EPOCH + 1, ledger(11L), 1, 2).enacted());

    chain.tx(CONWAY_EPOCH + 1, Governance.TxGovernance.EMPTY, resignCold(COLD));

    assertEquals(
        List.of(constitution),
        chain.boundary(CONWAY_EPOCH + 2, ledger(12L), 1, 2).enacted(),
        "the frozen committee state holds the member's hot key");
  }

  /**
   * Pool 1 (5) votes Yes; pool 2 (8) is silent and its reward account delegates to always-abstain
   * when the motion is frozen, so its stake leaves the denominator: 5/5. In epoch 11 the account
   * re-delegates to a credentialed DRep. Upstream keeps the frozen default; the projection read the
   * live one, a No: 5/13.
   */
  @Test
  void aSilentPoolCountsByTheDefaultVoteFrozenWithThePulser() {
    ProjectionGovernanceChain chain =
        ProjectionGovernanceChain.conwayFrom(CONWAY_EPOCH, DREP_ACTIVITY);
    chain.tx(
        CONWAY_EPOCH,
        Governance.TxGovernance.EMPTY,
        drepRegistration(YES_DREP),
        voteDelegation(STAKER_A, credentialed(YES_DREP)),
        voteDelegation(STAKER_B, credentialed(YES_DREP)),
        voteDelegation(SILENT_ACCOUNT, alwaysAbstain()));
    GovActionId motion =
        new GovActionId(
            chain.tx(CONWAY_EPOCH, proposals(new GovAction.NoConfidence(Optional.empty()), RETURN)),
            0);
    chain.tx(CONWAY_EPOCH, drepVotes(motion, Map.of(YES_DREP, Vote.YES)));
    chain.tx(CONWAY_EPOCH, poolVotes(motion, Map.of(POOL_1, Vote.YES)));
    Map<Credential, byte[]> pools = Map.of(STAKER_A, POOL_1, STAKER_B, POOL_2);
    assertEquals(
        List.of(), chain.boundary(CONWAY_EPOCH + 1, registered(11L, pools), 1, 2).enacted());

    chain.tx(
        CONWAY_EPOCH + 1,
        Governance.TxGovernance.EMPTY,
        voteDelegation(SILENT_ACCOUNT, credentialed(YES_DREP)));

    assertEquals(
        List.of(motion),
        chain.boundary(CONWAY_EPOCH + 2, registered(12L, pools), 1, 2).enacted(),
        "the frozen default vote of the silent pool is abstain: 5/5");
  }

  /**
   * The format that holds no frozen pulser beside its proposals (3) is refused, with the refold
   * T5's refusal of format 2 names.
   */
  @Test
  void aCheckpointOfTheFormatWithoutTheFrozenPulserIsRefused() {
    ProjectionGovernanceChain chain = splitDReps();
    noConfidenceVotedYesByTheYesDRep(chain);
    chain.boundary(CONWAY_EPOCH + 1, ledger(11L), 1, 2);
    byte[] formatThree = asFormatThree(chain.state().encode());

    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class, () -> LedgerAccountingGovernanceState.decode(formatThree));
    assertTrue(refused.getMessage().contains("format 3"), refused.getMessage());
    assertTrue(refused.getMessage().contains("refold"), refused.getMessage());
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /**
   * A delegation moved before the freeze counts: staker A starts with the No DRep and moves to the
   * Yes DRep in epoch 10, before the boundary into 11 freezes the accounts. 9/17 entering 12.
   */
  @Test
  void aVoteDelegationMovedBeforeTheFreezeCounts() {
    ProjectionGovernanceChain chain =
        ProjectionGovernanceChain.conwayFrom(CONWAY_EPOCH, DREP_ACTIVITY);
    chain.tx(
        CONWAY_EPOCH,
        Governance.TxGovernance.EMPTY,
        drepRegistration(YES_DREP),
        drepRegistration(NO_DREP),
        voteDelegation(STAKER_A, credentialed(NO_DREP)),
        voteDelegation(STAKER_B, credentialed(NO_DREP)));
    GovActionId motion = noConfidenceVotedYesByTheYesDRep(chain);
    chain.tx(
        CONWAY_EPOCH,
        Governance.TxGovernance.EMPTY,
        voteDelegation(STAKER_A, credentialed(YES_DREP)));

    assertEquals(List.of(), chain.boundary(CONWAY_EPOCH + 1, ledger(11L), 1, 2).enacted());
    assertEquals(List.of(motion), chain.boundary(CONWAY_EPOCH + 2, ledger(12L), 1, 2).enacted());
  }

  // ---- fixture -------------------------------------------------------------------------------

  /** Both DReps registered in epoch 10, staker A (9) behind the Yes DRep, staker B (8) the No. */
  private static ProjectionGovernanceChain splitDReps() {
    ProjectionGovernanceChain chain =
        ProjectionGovernanceChain.conwayFrom(CONWAY_EPOCH, DREP_ACTIVITY);
    chain.tx(
        CONWAY_EPOCH,
        Governance.TxGovernance.EMPTY,
        drepRegistration(YES_DREP),
        drepRegistration(NO_DREP),
        voteDelegation(STAKER_A, credentialed(YES_DREP)),
        voteDelegation(STAKER_B, credentialed(NO_DREP)));
    return chain;
  }

  /**
   * A motion of no confidence tabled in epoch 10; the Yes DRep votes Yes, the No DRep No, and pool
   * 1, which holds all stake, Yes.
   */
  private static GovActionId noConfidenceVotedYesByTheYesDRep(ProjectionGovernanceChain chain) {
    GovActionId motion =
        new GovActionId(
            chain.tx(CONWAY_EPOCH, proposals(new GovAction.NoConfidence(Optional.empty()), RETURN)),
            0);
    Map<Credential, Vote> votes = new LinkedHashMap<>();
    votes.put(YES_DREP, Vote.YES);
    votes.put(NO_DREP, Vote.NO);
    chain.tx(CONWAY_EPOCH, drepVotes(motion, votes));
    chain.tx(CONWAY_EPOCH, poolVotes(motion, Map.of(POOL_1, Vote.YES)));
    return motion;
  }

  /** A ledger at {@code epoch}: staker A holds 9 and staker B 8, both with pool 1. */
  private static LedgerState ledger(long epoch) {
    return withStake(epoch, Map.of(STAKER_A, POOL_1, STAKER_B, POOL_1));
  }

  /**
   * Staker A holds 9 and staker B 8, each with the pool {@code pools} names, both as snapshot stake
   * and as live stake (reward balance).
   */
  private static LedgerState withStake(long epoch, Map<Credential, byte[]> pools) {
    Map<Credential, Long> stakes = new LinkedHashMap<>();
    stakes.put(STAKER_A, 9L);
    stakes.put(STAKER_B, 8L);
    LedgerState ledger = ledgerAt(epoch, stakes, pools);
    ledger.seedRewards(stakes);
    return ledger;
  }

  /**
   * {@link #withStake} with each pool's current registration: pool 1's reward account is staker A,
   * pool 2's the silent account. Staker A holds 5 here.
   */
  private static LedgerState registered(long epoch, Map<Credential, byte[]> pools) {
    Map<Credential, Long> stakes = new LinkedHashMap<>();
    stakes.put(STAKER_A, 5L);
    stakes.put(STAKER_B, 8L);
    LedgerState ledger = ledgerAt(epoch, stakes, pools);
    ledger.seedRewards(stakes);
    Map<String, PoolParameters> registrations = new LinkedHashMap<>();
    registrations.put(HEX.formatHex(POOL_1), registration(STAKER_A));
    registrations.put(HEX.formatHex(POOL_2), registration(SILENT_ACCOUNT));
    ledger.seedCurrentPoolParams(registrations);
    return ledger;
  }

  private static PoolParameters registration(Credential rewardAccount) {
    return new PoolParameters(0L, 0L, Ratio.of(0, 1), rewardAccount, List.of());
  }

  /** Each committee hot key's vote on {@code action}. */
  private static Governance.TxGovernance committeeVotes(
      GovActionId action, Map<Credential, Vote> cast) {
    Map<Voter, Map<GovActionId, Vote>> perVoter = new LinkedHashMap<>();
    cast.forEach(
        (hot, vote) -> perVoter.put(new Voter(Role.CC_HOT_KEY, hot.hash()), Map.of(action, vote)));
    return new Governance.TxGovernance(List.of(), perVoter);
  }

  /**
   * {@code auth_committee_hot_cert = (14, committee_cold_credential, committee_hot_credential)}.
   */
  private static byte[] authorizeHot(Credential cold, Credential hot) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(14)
        .writeEncoded(credentialed(cold))
        .writeEncoded(credentialed(hot))
        .toByteArray();
  }

  /** {@code resign_committee_cold_cert = (15, committee_cold_credential, anchor / nil)}. */
  private static byte[] resignCold(Credential cold) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(15)
        .writeEncoded(credentialed(cold))
        .writeNull()
        .toByteArray();
  }

  /**
   * The first thirteen fields of {@code encoded} under version 3: the layout of format 3, which
   * ends with the frozen proposals.
   */
  private static byte[] asFormatThree(byte[] encoded) {
    CborReader reader = new CborReader(MemorySegment.ofArray(encoded));
    long arity = reader.readArrayHeader();
    CborWriter writer = new CborWriter().writeArrayHeader(13);
    for (long index = 0; index < arity; index++) {
      byte[] field = reader.readRawItem().toArray(ValueLayout.JAVA_BYTE);
      if (index == 1) {
        writer.writeUInt(3L);
      } else if (index < 13) {
        writer.writeEncoded(field);
      }
    }
    return writer.toByteArray();
  }
}
