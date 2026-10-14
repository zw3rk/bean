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

import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.GOV_ACTION_LIFETIME;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.alwaysAbstain;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.bytes;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.credentialed;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.drepRegistration;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.drepUnregistration;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.drepVotes;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.ledgerAt;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.poolVotes;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.proposals;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.protocol;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.voteDelegation;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LiveRatifyInputs;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CommitteeMemberView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CommitteeView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * X22, the shared tally: on the same frozen inputs the accounting projection decides a boundary
 * exactly as the node's RATIFY monitor does. The node freezes a boundary with {@code
 * LiveRatifyInputs.assemble} over sigma's ledger (UTxO stake plus reward balance, the mark pool
 * distribution, the pulser ledger {@code GovernanceBoot.pulserLedger} reads: tracked proposal
 * deposits, stake delegations, current pool registrations), takes the DRep expiries of the
 * governance state it captured, and tallies that freeze one boundary later with {@code
 * GovernanceEnactment.enactForEpoch} ({@code RatifyMonitor.assemble} and {@code
 * candidateForEpoch}). This test makes those calls itself, from the ledger and the state the
 * projection's boundary into 11 leaves, and compares their verdict for the boundary into 12 with
 * the projection's own, after an epoch that changes every input the freeze holds.
 *
 * <p>The rule both follow, cardano-ledger {@code a8202cd7f3}: RATIFY is a function of the pulser
 * {@code setFreshDRepPulsingState} created at the previous boundary ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Governance.hs:469-514}, from {@code
 * Rules/Epoch.hs:376}; {@code Governance/DRepPulser.hs:386-407}); {@code
 * cardano-ledger-conway-1.22.1.0} has the same bodies ({@code Governance.hs:471-516}, {@code
 * Epoch.hs:379}, {@code DRepPulser.hs:394-415}).
 *
 * <p>The proposals are hand-built transaction bodies of four kinds, read by the provider's own
 * decoders ({@link ProjectionGovernanceChain}).
 */
final class Regression_x22_projection_decides_as_the_node_tally_on_the_same_freeze {

  private static final HexFormat HEX = HexFormat.of();
  private static final long EPOCH = 10L;

  private static final Credential DREP_1 = Credential.keyHash(bytes(28, 0xA1));
  private static final Credential DREP_2 = Credential.keyHash(bytes(28, 0xA2));
  private static final Credential STAKER_A = Credential.keyHash(bytes(28, 0xB1));
  private static final Credential STAKER_B = Credential.keyHash(bytes(28, 0xB2));
  private static final Credential STAKER_C = Credential.keyHash(bytes(28, 0xB3));
  private static final Credential RETURN = Credential.keyHash(bytes(28, 0xB4));
  private static final Credential SILENT_ACCOUNT = Credential.keyHash(bytes(28, 0xB5));
  private static final byte[] POOL_1 = bytes(28, 0x51);
  private static final byte[] POOL_2 = bytes(28, 0x52);
  private static final Credential COLD = Credential.keyHash(bytes(28, 0x73));
  private static final Credential HOT = Credential.keyHash(bytes(28, 0x74));

  @Test
  void theProjectionEnactsWhatTheNodeTallyEnactsFromTheSameFreeze() {
    ProjectionGovernanceChain chain = ProjectionGovernanceChain.conwayFrom(EPOCH, 100L);
    chain.tx(
        EPOCH,
        Governance.TxGovernance.EMPTY,
        drepRegistration(DREP_1),
        drepRegistration(DREP_2),
        voteDelegation(STAKER_A, credentialed(DREP_1)),
        voteDelegation(STAKER_B, credentialed(DREP_2)),
        voteDelegation(STAKER_C, credentialed(DREP_1)),
        voteDelegation(RETURN, credentialed(DREP_1)),
        voteDelegation(SILENT_ACCOUNT, alwaysAbstain()),
        authorizeHot(COLD, HOT));
    GovActionId motion = tabled(chain, new GovAction.NoConfidence(Optional.empty()));
    GovActionId constitution = tabled(chain, new GovAction.NewConstitution(Optional.empty()));
    GovActionId info = tabled(chain, new GovAction.InfoAction());
    GovActionId change =
        tabled(
            chain,
            new GovAction.ParameterChange(
                Optional.empty(),
                new CborWriter().writeMapHeader(1).writeUInt(17L).writeUInt(4310L).toByteArray(),
                Optional.empty()));
    for (GovActionId action : List.of(motion, constitution, info, change)) {
      chain.tx(EPOCH, drepVotes(action, ordered(DREP_1, Vote.YES, DREP_2, Vote.NO)));
    }
    chain.tx(EPOCH, poolVotes(motion, Map.of(POOL_1, Vote.YES)));
    chain.tx(EPOCH, committeeVotes(constitution, HOT, Vote.YES));
    chain.tx(EPOCH, committeeVotes(change, HOT, Vote.YES));

    LedgerState atFreeze = ledger(EPOCH + 1, chain.state().govState());
    assertEquals(
        List.of(), chain.boundary(EPOCH + 1, atFreeze, 1L, 2L).enacted(), "frozen, not decided");
    LedgerAccountingGovernanceState frozen = chain.state();
    NodeFreeze node = nodeFreeze(frozen, atFreeze, EPOCH + 1);

    // Every input the freeze holds changes during epoch 11.
    chain.tx(EPOCH + 1, Governance.TxGovernance.EMPTY, drepUnregistration(DREP_1));
    chain.tx(
        EPOCH + 1,
        Governance.TxGovernance.EMPTY,
        voteDelegation(STAKER_B, credentialed(DREP_2)),
        voteDelegation(STAKER_C, credentialed(DREP_2)),
        voteDelegation(SILENT_ACCOUNT, credentialed(DREP_2)),
        resignCold(COLD));
    chain.tx(EPOCH + 1, poolVotes(motion, Map.of(POOL_2, Vote.NO)));
    tabled(chain, EPOCH + 1, new GovAction.InfoAction());

    LedgerAccountingGovernanceState.Boundary decided =
        chain.boundary(EPOCH + 2, ledger(EPOCH + 2, chain.state().govState()), 1L, 2L);
    RatifyLoop.Outcome tallied =
        GovernanceEnactment.enactForEpoch(
            node.gov(), node.pparams(), node.relation(), EPOCH + 2, node.inputs());

    assertEquals(tallied.enactedIds(), decided.enacted(), "the same actions enacted");
    assertEquals(tallied.expiredIds(), decided.expired(), "the same actions expired");
    assertArrayEquals(tallied.pparams(), decided.candidateProtocol(), "the same parameters");
    assertEquals(tallied.enacted(), decided.state().relation(), "the same enacted roots");
    // Not a vacuous agreement: the motion is enacted (DReps 29/37 and pools 29/29 with the four
    // deposits of 4 behind the Yes side and the silent pool abstaining, all as frozen), and it
    // delays the constitution and the parameter change.
    assertEquals(List.of(motion), decided.enacted());
    assertFalse(decided.state().committee().orElseThrow().present());
    assertTrue(decided.state().govState().proposal(constitution).isPresent());
  }

  // ---- the node's freeze, made with the node's calls -----------------------------------------

  private record NodeFreeze(GovState gov, byte[] pparams, GovRelation relation, Inputs inputs) {}

  /**
   * What {@code RatifyMonitor.assemble} stores entering {@code entered}: the captured governance
   * state, its relation and parameters, and {@code LiveRatifyInputs.assemble} over sigma's ledger
   * with the expiries of that governance state ({@code activity.expiredAt(cred, enteringEpoch)}).
   * The committee is the node's best-effort one: the members as they stand at the freeze.
   */
  private static NodeFreeze nodeFreeze(
      LedgerAccountingGovernanceState state, LedgerState sigma, long entered) {
    GovState gov = state.govState();
    VoteDelegationState delegation = state.voteDelegation();
    byte[] pparams = protocol(1L, 2L);
    Inputs live =
        LiveRatifyInputs.assemble(
            delegation,
            staker -> sigma.utxoStakeOf(staker) + sigma.rewardBalanceOf(staker),
            spoVotingPoolStakes(sigma),
            pulserLedger(sigma),
            credential -> false,
            committeeAt(state.committee().orElseThrow(), entered),
            action -> EPOCH + GOV_ACTION_LIFETIME,
            0L);
    var activity = gov.drepActivity();
    Inputs inputs =
        new Inputs(
            live.dRepDistribution(),
            credential -> activity.expiredAt(credential, entered),
            live.spoStakes(),
            live.totalActiveStake(),
            live.committee(),
            live.expiresAfter(),
            live.treasury(),
            GovernanceEnactment.DRepYesProof.ALWAYS);
    return new NodeFreeze(gov, pparams, state.relation(), inputs);
  }

  /** {@code FullNodeMain.spoVotingPoolStakes}: the mark of sigma's epoch, else its set. */
  private static Map<Credential, Long> spoVotingPoolStakes(LedgerState sigma) {
    long current = sigma.currentEpoch();
    Optional<PoolDistribution> mark = sigma.poolDistributionForEpoch(current + 1);
    Optional<PoolDistribution> distribution =
        mark.isPresent() ? mark : sigma.poolDistributionForEpoch(current);
    Map<Credential, Long> stakes = new HashMap<>();
    for (PoolDistribution.PoolStake pool : distribution.orElseThrow().pools()) {
      stakes.put(Credential.keyHash(pool.poolId()), pool.totalStake());
    }
    return stakes;
  }

  /** {@code GovernanceBoot.pulserLedger}, over a ledger instead of sigma's tracker. */
  private static LiveRatifyInputs.PulserLedger pulserLedger(LedgerState sigma) {
    return new LiveRatifyInputs.PulserLedger() {
      @Override
      public Map<Credential, Long> proposalDeposits() {
        return sigma.proposalDepositsByReturnCredential();
      }

      @Override
      public Optional<Credential> stakePoolOf(Credential account) {
        return sigma.delegatedPool(account).map(hex -> Credential.keyHash(HEX.parseHex(hex)));
      }

      @Override
      public Optional<Credential> rewardAccountOf(Credential pool) {
        return sigma
            .currentPoolParametersOf(HEX.formatHex(pool.hash()))
            .map(PoolParameters::rewardAccount);
      }
    };
  }

  /**
   * The committee as RATIFY reads it one boundary later, judged at the epoch the freeze enters: a
   * member counts with a hot key, not resigned, within its term; healthy with at least the
   * fixture's minimum size of one.
   */
  private static CommitteeState committeeAt(CommitteeView view, long reCurrentEpoch) {
    List<CommitteeMember> members = new ArrayList<>();
    long active = 0L;
    for (CommitteeMemberView member : view.members()) {
      boolean counts =
          view.present()
              && !member.resigned()
              && member.hot().isPresent()
              && reCurrentEpoch <= member.termEpoch();
      if (counts) {
        active++;
      }
      members.add(
          new CommitteeMember(
              member.hot().map(hot -> new Credential(hot.script(), hot.hash())), counts));
    }
    return new CommitteeState(
        members,
        new Ratio(view.threshold().numerator(), view.threshold().denominator()),
        view.present(),
        view.present() && active >= 1L);
  }

  // ---- fixture -------------------------------------------------------------------------------

  private static GovActionId tabled(ProjectionGovernanceChain chain, GovAction action) {
    return tabled(chain, EPOCH, action);
  }

  private static GovActionId tabled(ProjectionGovernanceChain chain, long epoch, GovAction action) {
    return new GovActionId(chain.tx(epoch, proposals(action, RETURN)), 0);
  }

  /**
   * A ledger at {@code epoch}: stakers A (9) and C (4) and the return account (0) with pool 1,
   * staker B (8) with pool 2, as snapshot and as live stake; pool 1's reward account is staker A,
   * pool 2's the silent account; the deposits of {@code gov}'s proposals tracked as sigma tracks
   * them.
   */
  private static LedgerState ledger(long epoch, GovState gov) {
    Map<Credential, Long> stakes = new LinkedHashMap<>();
    stakes.put(STAKER_A, 9L);
    stakes.put(STAKER_B, 8L);
    stakes.put(STAKER_C, 4L);
    stakes.put(RETURN, 0L);
    Map<Credential, byte[]> pools = new LinkedHashMap<>();
    pools.put(STAKER_A, POOL_1);
    pools.put(STAKER_B, POOL_2);
    pools.put(STAKER_C, POOL_1);
    pools.put(RETURN, POOL_1);
    LedgerState ledger = ledgerAt(epoch, stakes, pools);
    ledger.seedRewards(stakes);
    Map<String, PoolParameters> registrations = new LinkedHashMap<>();
    registrations.put(HEX.formatHex(POOL_1), registration(STAKER_A));
    registrations.put(HEX.formatHex(POOL_2), registration(SILENT_ACCOUNT));
    ledger.seedCurrentPoolParams(registrations);
    Map<GovActionId, Long> expiries = new LinkedHashMap<>();
    gov.tabledProposals().keySet().forEach(id -> expiries.put(id, EPOCH + GOV_ACTION_LIFETIME));
    ledger.seedProposalDeposits(gov.tabledProposals(), expiries);
    return ledger;
  }

  private static PoolParameters registration(Credential rewardAccount) {
    return new PoolParameters(0L, 0L, Ratio.of(0, 1), rewardAccount, List.of());
  }

  private static Governance.TxGovernance committeeVotes(
      GovActionId action, Credential hot, Vote vote) {
    return new Governance.TxGovernance(
        List.of(), Map.of(new Voter(Role.CC_HOT_KEY, hot.hash()), Map.of(action, vote)));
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

  private static <K> Map<K, Vote> ordered(K first, Vote firstVote, K second, Vote secondVote) {
    Map<K, Vote> votes = new LinkedHashMap<>();
    votes.put(first, firstVote);
    votes.put(second, secondVote);
    return votes;
  }
}
