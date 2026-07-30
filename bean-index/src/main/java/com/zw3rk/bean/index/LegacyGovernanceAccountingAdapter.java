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
package com.zw3rk.bean.index;

import com.zw3rk.bean.index.http.scan.ScanGovApi;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovVotes;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.SpoStake;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteTally;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Proposal;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Voter;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;

/**
 * Temporary root-owned bridge from the legacy Conway accounting implementation to the neutral
 * Kalxas governance query boundary.
 *
 * <p>Raw governance/accounting types are deliberately confined to this package-private adapter. The
 * HTTP surface and its callers exchange only owner-neutral projection values; this class can
 * disappear when the deferred accounting implementation moves to its final owner.
 */
final class LegacyGovernanceAccountingAdapter implements ScanGovApi.GovernanceQueryService {

  private final LedgerProjection ledger;
  private final GovernanceStateTracker governance;
  private final ToLongFunction<Credential> stakeOf;
  private final LongSupplier currentEpoch;
  private final LedgerAccountingProjection accounting;
  private final CommitteeStateTracker committee;

  static ScanGovApi.GovernanceQueryService create(
      LedgerProjection ledger,
      GovernanceStateTracker governance,
      LedgerAccountingProjection accounting,
      CommitteeStateTracker committee) {
    if (ledger == null) {
      return ScanGovApi.GovernanceQueryService.EMPTY;
    }
    return new LegacyGovernanceAccountingAdapter(
        ledger,
        governance,
        accounting == null ? null : accounting.ledger()::setSnapshotStakeOf,
        committee,
        accounting == null ? null : accounting::currentEpoch,
        accounting);
  }

  static ScanGovApi.GovernanceQueryService createForTesting(
      LedgerProjection ledger,
      GovernanceStateTracker governance,
      ToLongFunction<Credential> stakeOf,
      CommitteeStateTracker committee,
      LongSupplier currentEpoch,
      LedgerAccountingProjection accounting) {
    return new LegacyGovernanceAccountingAdapter(
        ledger, governance, stakeOf, committee, currentEpoch, accounting);
  }

  static RatifyEnactment createRatifyEnactment(
      LedgerProjection ledger,
      GovRelation initialRelation,
      GovernanceStateTracker governance,
      LedgerAccountingProjection accounting,
      Set<Credential> registeredDReps,
      Predicate<Credential> drepExpired,
      CommitteeState committee,
      boolean enforce) {
    return RatifyEnactment.fromIndexState(
        () -> rawGovernance(ledger.governance()),
        initialRelation,
        governance,
        accounting,
        registeredDReps,
        drepExpired,
        committee,
        ignored -> Long.MAX_VALUE,
        enforce);
  }

  private LegacyGovernanceAccountingAdapter(
      LedgerProjection ledger,
      GovernanceStateTracker governance,
      ToLongFunction<Credential> stakeOf,
      CommitteeStateTracker committee,
      LongSupplier currentEpoch,
      LedgerAccountingProjection accounting) {
    this.ledger = java.util.Objects.requireNonNull(ledger, "ledger");
    this.governance = governance;
    this.stakeOf = stakeOf;
    this.committee = committee;
    this.currentEpoch = currentEpoch;
    this.accounting = accounting;
  }

  @Override
  public OptionalLong drepVotingPower(LedgerStateEventProjection.Credential drep) {
    if (governance == null || stakeOf == null) {
      return OptionalLong.empty();
    }
    return OptionalLong.of(governance.votingPowerOfCredential(rawCredential(drep), stakeOf));
  }

  @Override
  public Optional<ScanGovApi.ActionVotingPower> actionVotingPower(ActionId actionId) {
    if (governance == null || accounting == null) {
      return Optional.empty();
    }
    Optional<Proposal> proposal = ledger.governance().proposal(actionId);
    if (proposal.isEmpty()) {
      return Optional.empty();
    }
    CommitteeState committeeState =
        committee == null || currentEpoch == null
            ? null
            : BeanRatifyInputs.committeeStateFrom(committee, currentEpoch.getAsLong());
    Inputs inputs =
        BeanRatifyInputs.assemble(
            governance,
            accounting,
            rawDReps(),
            ignored -> false,
            committeeState,
            ignored -> Long.MAX_VALUE);
    GovVotes votes = GovVotes.project(rawVotes(ledger.governance().votesFor(actionId)));
    LedgerGovernanceProjection.GovernanceAction action = proposal.orElseThrow().action();
    Ratio drep =
        VoteTally.dRepAcceptedRatio(
            inputs.dRepDistribution(),
            votes.dRepVotes(),
            action instanceof LedgerGovernanceProjection.NoConfidence,
            inputs.dRepExpired());
    Ratio spo =
        VoteTally.spoAcceptedRatio(
            poolVotes(inputs.spoStakes(), votes.poolVotes()),
            inputs.totalActiveStake(),
            action instanceof LedgerGovernanceProjection.HardForkInitiation,
            action instanceof LedgerGovernanceProjection.NoConfidence,
            bootstrapPhase());
    Optional<LedgerGovernanceProjection.Rational> committeeRatio =
        committeeState == null
            ? Optional.empty()
            : Optional.of(
                rational(
                    VoteTally.committeeAcceptedRatio(
                        GovernanceEnactment.committeeVotes(
                            committeeState, votes.committeeVotes()))));
    return Optional.of(
        new ScanGovApi.ActionVotingPower(rational(drep), rational(spo), committeeRatio));
  }

  @Override
  public Optional<ScanGovApi.CommitteeSnapshot> committeeState() {
    if (committee == null) {
      return Optional.empty();
    }
    OptionalLong epoch =
        currentEpoch == null ? OptionalLong.empty() : OptionalLong.of(currentEpoch.getAsLong());
    List<ScanGovApi.CommitteeMemberSnapshot> members = new ArrayList<>();
    committee
        .members()
        .forEach(
            (cold, member) ->
                members.add(
                    new ScanGovApi.CommitteeMemberSnapshot(
                        neutralCredential(cold),
                        member
                            .hotCredential()
                            .map(LegacyGovernanceAccountingAdapter::neutralCredential),
                        member.termEpoch(),
                        member.resigned())));
    return Optional.of(
        new ScanGovApi.CommitteeSnapshot(
            committee.hasCommittee(), epoch, rational(committee.threshold()), members));
  }

  private Set<Credential> rawDReps() {
    return ledger.dreps().stream()
        .map(LegacyGovernanceAccountingAdapter::rawCredential)
        .collect(Collectors.toUnmodifiableSet());
  }

  private static GovState rawGovernance(LedgerProjection.GovernanceState governance) {
    Map<Governance.GovActionId, Governance.ProposalProcedure> tabled = new LinkedHashMap<>();
    governance
        .tabledProposals()
        .forEach(
            (id, proposal) ->
                tabled.put(
                    rawActionId(id),
                    new Governance.ProposalProcedure(
                        proposal.deposit(),
                        proposal.rewardAccount(),
                        rawAction(proposal.action()),
                        proposal.anchor().map(LegacyGovernanceAccountingAdapter::rawAnchor))));
    Map<Governance.GovActionId, Map<Governance.Voter, Governance.Vote>> votes =
        new LinkedHashMap<>();
    governance.votes().forEach((id, byVoter) -> votes.put(rawActionId(id), rawVotes(byVoter)));
    return GovState.seeded(tabled, votes);
  }

  private static Governance.GovAction rawAction(
      LedgerGovernanceProjection.GovernanceAction action) {
    return switch (action) {
      case LedgerGovernanceProjection.ParameterChange parameter ->
          new Governance.GovAction.ParameterChange(
              parameter.previousActionId().map(LegacyGovernanceAccountingAdapter::rawActionId),
              parameter.protocolParameterUpdate(),
              parameter.guardrailScriptHash());
      case LedgerGovernanceProjection.HardForkInitiation hardFork ->
          new Governance.GovAction.HardForkInitiation(
              hardFork.previousActionId().map(LegacyGovernanceAccountingAdapter::rawActionId),
              new Governance.ProtocolVersion(
                  hardFork.protocolVersion().major(), hardFork.protocolVersion().minor()));
      case LedgerGovernanceProjection.TreasuryWithdrawals treasury ->
          new Governance.GovAction.TreasuryWithdrawals(
              treasury.withdrawals().stream()
                  .map(LedgerGovernanceProjection.Withdrawal::rewardAccount)
                  .toList(),
              treasury.withdrawals().stream()
                  .map(LedgerGovernanceProjection.Withdrawal::coin)
                  .toList(),
              treasury.withdrawals().stream()
                  .mapToLong(LedgerGovernanceProjection.Withdrawal::coin)
                  .reduce(0L, Math::addExact),
              treasury.guardrailScriptHash());
      case LedgerGovernanceProjection.NoConfidence noConfidence ->
          new Governance.GovAction.NoConfidence(
              noConfidence.previousActionId().map(LegacyGovernanceAccountingAdapter::rawActionId));
      case LedgerGovernanceProjection.UpdateCommittee committee ->
          new Governance.GovAction.UpdateCommittee(
              committee.previousActionId().map(LegacyGovernanceAccountingAdapter::rawActionId),
              committee.removed().stream()
                  .map(LegacyGovernanceAccountingAdapter::rawCredential)
                  .toList(),
              committee.added().stream()
                  .map(
                      member ->
                          new Governance.CommitteeMember(
                              rawCredential(member.coldCredential()), member.epoch()))
                  .toList(),
              new Governance.UnitInterval(
                  committee.quorum().numerator(), committee.quorum().denominator()));
      case LedgerGovernanceProjection.NewConstitution constitution ->
          new Governance.GovAction.NewConstitution(
              constitution.previousActionId().map(LegacyGovernanceAccountingAdapter::rawActionId),
              constitution.guardrailScriptHash(),
              constitution.anchor().map(LegacyGovernanceAccountingAdapter::rawAnchor));
      case LedgerGovernanceProjection.InfoAction ignored -> new Governance.GovAction.InfoAction();
    };
  }

  private static Map<Governance.Voter, Governance.Vote> rawVotes(
      Map<Voter, LedgerGovernanceProjection.Vote> votes) {
    Map<Governance.Voter, Governance.Vote> result = new LinkedHashMap<>();
    votes.forEach(
        (voter, vote) ->
            result.put(
                new Governance.Voter(
                    switch (voter.role()) {
                      case CC_HOT_KEY -> Governance.Role.CC_HOT_KEY;
                      case CC_HOT_SCRIPT -> Governance.Role.CC_HOT_SCRIPT;
                      case DREP_KEY -> Governance.Role.DREP_KEY;
                      case DREP_SCRIPT -> Governance.Role.DREP_SCRIPT;
                      case POOL_KEY -> Governance.Role.POOL_KEY;
                    },
                    voter.hash()),
                switch (vote) {
                  case NO -> Governance.Vote.NO;
                  case YES -> Governance.Vote.YES;
                  case ABSTAIN -> Governance.Vote.ABSTAIN;
                }));
    return result;
  }

  private static List<VoteTally.PoolVote> poolVotes(
      List<SpoStake> pools, Map<Credential, Governance.Vote> votes) {
    List<VoteTally.PoolVote> result = new ArrayList<>(pools.size());
    for (SpoStake pool : pools) {
      result.add(
          new VoteTally.PoolVote(pool.stake(), votes.get(pool.poolId()), pool.defaultVote()));
    }
    return result;
  }

  private boolean bootstrapPhase() {
    return accounting
        .rawProtocolParams()
        .map(
            params -> {
              try {
                return Enact.protocolVersionOf(params).major() == 9;
              } catch (RuntimeException ignored) {
                return false;
              }
            })
        .orElse(false);
  }

  private static LedgerGovernanceProjection.Rational rational(Ratio ratio) {
    return new LedgerGovernanceProjection.Rational(ratio.numerator(), ratio.denominator());
  }

  private static Credential rawCredential(LedgerStateEventProjection.Credential credential) {
    return new Credential(credential.script(), credential.hash());
  }

  private static Governance.GovActionId rawActionId(ActionId actionId) {
    return new Governance.GovActionId(actionId.txId(), actionId.index());
  }

  private static Cert.Anchor rawAnchor(LedgerStateEventProjection.Anchor anchor) {
    return new Cert.Anchor(anchor.url(), anchor.hash());
  }

  private static LedgerStateEventProjection.Credential neutralCredential(Credential credential) {
    return new LedgerStateEventProjection.Credential(credential.isScript(), credential.hash());
  }
}
