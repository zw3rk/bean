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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.SpoStake;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LiveRatifyInputs;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.VoteTally;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.ActionTallyView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CommitteeMemberView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CommitteeView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.RationalView;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.CommitteeColdResigned;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.CommitteeHotAuthorized;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.CredentialDRep;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.DRepRegistered;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.DRepUnregistered;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Events;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.VoteDelegated;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.VoteDelegationCleared;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Immutable governance state owned by the accounting provider.
 *
 * <p>The public provider exposes only canonical value views; all Conway implementation types and
 * the deterministic checkpoint representation remain package-private here. A legacy provider-v2
 * checkpoint restores through {@link #unavailable} and therefore answers supplemental queries with
 * absence instead of fabricating an empty committee or zero voting power.
 *
 * <p><b>DRep expiry.</b> When each registered DRep stops counting is the {@link DRepActivity} of
 * {@link #govState}: the one implementation of upstream's expiry rules, shared with the node's
 * governance fold. {@link #apply} folds every transaction into it, {@link #enact} counts the
 * dormant epochs, and the embedded governance checkpoint persists both. An available state always
 * tracks it.
 */
final class LedgerAccountingGovernanceState {

  private static final String MAGIC = "bean-ledger-accounting-governance";

  /**
   * Version 3: field 12 is {@link #frozenProposals}, the proposals and votes the next boundary
   * ratifies, as an embedded governance checkpoint. Version 2 had no such field: the fold ratified
   * its live proposals, and the set the next boundary needs cannot be rebuilt from them, so it is
   * refused ({@link #decode}). Version 2 moved the DRep expiries into the {@link DRepActivity}
   * inside the embedded governance checkpoint; field 9 holds only the snapshot pulser's copy
   * ({@link #pulserDrepExpiry}). Version 1 kept one map there, written at registration and never
   * moved; it is refused too.
   */
  private static final int FORMAT_VERSION = 3;

  private static final int TOP_ARITY = 13;
  private static final HexFormat HEX = HexFormat.of();

  private static final Comparator<byte[]> UNSIGNED_BYTES = Arrays::compareUnsigned;
  private static final Comparator<Credential> CREDENTIAL_ORDER =
      Comparator.comparing(Credential::isScript).thenComparing(Credential::hash, UNSIGNED_BYTES);
  private static final Comparator<GovActionId> ACTION_ORDER =
      Comparator.comparing(GovActionId::txId, UNSIGNED_BYTES).thenComparingInt(GovActionId::index);
  private static final Comparator<DRep> DREP_ORDER =
      Comparator.comparingInt(LedgerAccountingGovernanceState::drepTag)
          .thenComparing(
              value ->
                  value instanceof DRep.Credentialed credentialed
                      ? credentialed.credential().hash()
                      : new byte[0],
              UNSIGNED_BYTES);

  private final GovState govState;
  private final VoteDelegationState voteDelegation;
  private final GovRelation relation;
  private final boolean supplementalAvailable;
  private final boolean committeePresent;
  private final Ratio committeeThreshold;
  private final Map<Credential, Member> committeeMembers;
  private final long currentEpoch;

  /**
   * {@code psDRepState} of the DRep pulser a snapshot seed came with: each DRep's expiry as frozen
   * at the boundary into the snapshot's epoch. Read only together with {@link
   * #seededDrepDistribution}, at the one boundary that tallies that pulser, and empty afterwards.
   * The expiries the fold moves are {@code govState.drepActivity()}.
   */
  private final Map<Credential, Long> pulserDrepExpiry;

  private final Map<GovActionId, Long> proposalExpiry;
  private final DRepStakeDistribution seededDrepDistribution;

  /**
   * T5: the proposals, with the votes each held, as they stood at the last boundary: the set the
   * next boundary ratifies. Upstream the pulser created at the end of each boundary freezes them
   * ({@code dpProposals = proposalsActions props}, cardano-ledger {@code a8202cd7f3} {@code
   * Conway/Governance.hs:510}, from {@code Conway/Rules/Epoch.hs:376}), and the next boundary takes
   * RATIFY's verdict from that pulser and applies it to the live proposals ({@code
   * Epoch.hs:300-319}). A proposal tabled, or a vote cast, since the last boundary is in {@link
   * #govState} only. A subset of {@link #govState}'s proposals; it tracks no DRep expiry.
   */
  private final GovState frozenProposals;

  private LedgerAccountingGovernanceState(
      GovState govState,
      VoteDelegationState voteDelegation,
      GovRelation relation,
      boolean supplementalAvailable,
      boolean committeePresent,
      Ratio committeeThreshold,
      Map<Credential, Member> committeeMembers,
      long currentEpoch,
      Map<Credential, Long> pulserDrepExpiry,
      Map<GovActionId, Long> proposalExpiry,
      DRepStakeDistribution seededDrepDistribution,
      GovState frozenProposals) {
    this.govState = Objects.requireNonNull(govState, "govState");
    this.voteDelegation = Objects.requireNonNull(voteDelegation, "voteDelegation");
    this.relation = Objects.requireNonNull(relation, "relation");
    this.supplementalAvailable = supplementalAvailable;
    this.committeePresent = committeePresent;
    this.committeeThreshold = Objects.requireNonNull(committeeThreshold, "committeeThreshold");
    this.committeeMembers = Map.copyOf(committeeMembers);
    this.currentEpoch = currentEpoch;
    this.pulserDrepExpiry = Map.copyOf(pulserDrepExpiry);
    this.proposalExpiry = Map.copyOf(proposalExpiry);
    this.seededDrepDistribution = seededDrepDistribution;
    this.frozenProposals =
        Objects.requireNonNull(frozenProposals, "frozenProposals")
            .withDRepActivity(DRepActivity.UNTRACKED);
    validate();
  }

  static LedgerAccountingGovernanceState unavailable(
      GovState govState, VoteDelegationState voteDelegation, GovRelation relation) {
    return new LedgerAccountingGovernanceState(
        govState,
        voteDelegation,
        relation,
        false,
        false,
        Ratio.ZERO,
        Map.of(),
        -1L,
        Map.of(),
        Map.of(),
        null,
        GovState.EMPTY);
  }

  /**
   * Build the exact Conway-genesis governance seed while keeping it invisible before the hard fork.
   *
   * <p>A pending seed deliberately reports supplemental state as unavailable. The provider
   * activates it atomically with the Babbage-to-Conway protocol translation, so Byron and every
   * pre-Conway era expose no fabricated committee.
   */
  static LedgerAccountingGovernanceState fromGenesis(String conwayJson) {
    LedgerAccountingGenesisSeed.ConwayGovernance genesis =
        LedgerAccountingGenesisSeed.conwayGovernance(conwayJson);
    Map<Credential, Member> members = new LinkedHashMap<>();
    genesis
        .committeeMembers()
        .forEach(
            (cold, termEpoch) -> members.put(cold, new Member(Optional.empty(), termEpoch, false)));
    return new LedgerAccountingGovernanceState(
        GovState.EMPTY,
        VoteDelegationState.EMPTY,
        GovRelation.ROOT,
        false,
        true,
        genesis.committeeThreshold(),
        members,
        -1L,
        Map.of(),
        Map.of(),
        null,
        GovState.EMPTY);
  }

  /** Activate a pending Conway-genesis seed at the exact entered epoch. */
  LedgerAccountingGovernanceState activateGenesis(long enteredEpoch) {
    if (!genesisPending()) {
      throw new IllegalStateException("Conway genesis governance is not pending");
    }
    if (enteredEpoch < 0L) {
      throw new IllegalArgumentException("enteredEpoch must be non-negative");
    }
    // The Conway translation starts with no DRep and no dormant epoch (cardano-ledger a8202cd7f3,
    // Conway/Translation.hs:156-163 builds the certificate state from `def`, and
    // Conway/State/VState.hs:75-76 is `VState def def (EpochNo 0)`).
    return new LedgerAccountingGovernanceState(
        govState.withDRepActivity(DRepActivity.EMPTY),
        voteDelegation,
        relation,
        true,
        true,
        committeeThreshold,
        committeeMembers,
        enteredEpoch,
        pulserDrepExpiry,
        proposalExpiry,
        seededDrepDistribution,
        frozenProposals);
  }

  /**
   * As {@link #fromSnapshot(SnapshotGovStateLoader.SnapshotGovState, VoteDelegationState, Map,
   * long, DRepActivity)} for a caller that holds the decoded governance state alone: the live
   * expiries are then the pulser's copy, with no dormant epoch counted. A seed from a whole ledger
   * snapshot passes the {@code VState}'s own.
   */
  static LedgerAccountingGovernanceState fromSnapshot(
      SnapshotGovStateLoader.SnapshotGovState snapshot,
      VoteDelegationState snapshotVoteDelegation,
      Map<Credential, Optional<Credential>> committeeAuthorizations,
      long currentEpoch) {
    Objects.requireNonNull(snapshot, "snapshot");
    return fromSnapshot(
        snapshot,
        snapshotVoteDelegation,
        committeeAuthorizations,
        currentEpoch,
        DRepActivity.of(snapshot.dRepExpiry(), 0L));
  }

  /**
   * As {@link #fromSnapshot(SnapshotGovStateLoader.SnapshotGovState, VoteDelegationState, Map,
   * long, DRepActivity, GovState)} for a caller with no pulser proposals: the snapshot's own
   * proposals and votes are taken as the set the next boundary ratifies, which is what they are for
   * a snapshot taken at a boundary. A seed from a whole ledger snapshot passes its pulser's {@code
   * psProposals}.
   */
  static LedgerAccountingGovernanceState fromSnapshot(
      SnapshotGovStateLoader.SnapshotGovState snapshot,
      VoteDelegationState snapshotVoteDelegation,
      Map<Credential, Optional<Credential>> committeeAuthorizations,
      long currentEpoch,
      DRepActivity drepActivity) {
    Objects.requireNonNull(snapshot, "snapshot");
    return fromSnapshot(
        snapshot,
        snapshotVoteDelegation,
        committeeAuthorizations,
        currentEpoch,
        drepActivity,
        snapshot.govState());
  }

  /**
   * @param snapshotVoteDelegation the vote delegations of the snapshot's accounts, and as its
   *     registered DReps the keys of the same {@code vsDReps} that {@code drepActivity} is read
   *     from: a DRep with an expiry and no registration has its delegators' stake dropped from
   *     every tally
   * @param drepActivity the DRep expiries and the dormant-epoch counter at the snapshot point
   *     ({@code vsDReps} and {@code vsNumDormantEpochs} of its {@code VState}), which the fold
   *     continues from. The pulser's copy in {@code snapshot} is one boundary older and serves only
   *     the boundary after the snapshot.
   * @param pulserProposals the proposals and votes of the snapshot's DRep pulser ({@code
   *     psProposals}, {@link SnapshotGovStateLoader#decodePulsingProposals}): frozen at the
   *     boundary into the snapshot's epoch, they are what the boundary after the snapshot ratifies.
   *     Each must be one of the snapshot's live proposals.
   */
  static LedgerAccountingGovernanceState fromSnapshot(
      SnapshotGovStateLoader.SnapshotGovState snapshot,
      VoteDelegationState snapshotVoteDelegation,
      Map<Credential, Optional<Credential>> committeeAuthorizations,
      long currentEpoch,
      DRepActivity drepActivity,
      GovState pulserProposals) {
    Objects.requireNonNull(snapshot, "snapshot");
    Objects.requireNonNull(snapshotVoteDelegation, "snapshotVoteDelegation");
    Objects.requireNonNull(committeeAuthorizations, "committeeAuthorizations");
    Objects.requireNonNull(drepActivity, "drepActivity");
    Objects.requireNonNull(pulserProposals, "pulserProposals");
    if (currentEpoch < 0) {
      throw new IllegalArgumentException("currentEpoch must be non-negative");
    }

    Map<Credential, Member> members = new LinkedHashMap<>();
    snapshot
        .committeeMembers()
        .forEach(
            (cold, termEpoch) -> {
              boolean authorized = committeeAuthorizations.containsKey(cold);
              Optional<Credential> hot =
                  committeeAuthorizations.getOrDefault(cold, Optional.empty());
              members.put(cold, new Member(hot, termEpoch, authorized && hot.isEmpty()));
            });
    return new LedgerAccountingGovernanceState(
        snapshot.govState().withDRepActivity(drepActivity),
        snapshotVoteDelegation,
        snapshot.govRelation(),
        true,
        // T20: elected is the snapshot committee's StrictMaybe tag (isElectedCommittee = isSJust
        // ensCommittee, cardano-ledger a8202cd7f3 Conway/Governance/Internal.hs:371, :502). An
        // elected committee with no member left used to come back unelected, so RATIFY picked the
        // no-confidence thresholds where the chain picks the normal ones.
        snapshot.committeeElected(),
        snapshot.committeeThreshold(),
        members,
        currentEpoch,
        snapshot.dRepExpiry(),
        snapshot.expiresAfter(),
        snapshot.dRepDistribution(),
        pulserProposals);
  }

  GovState govState() {
    return govState;
  }

  VoteDelegationState voteDelegation() {
    return voteDelegation;
  }

  GovRelation relation() {
    return relation;
  }

  boolean supplementalAvailable() {
    return supplementalAvailable;
  }

  /**
   * {@link #apply(byte[], Governance.TxGovernance, DelegationCerts.TxDelegations, Events, long,
   * long, long, int)} for a caller that names no protocol version: the rules after the Conway
   * bootstrap phase, as {@link VoteDelegationState#applyTx} folds the certificates.
   */
  LedgerAccountingGovernanceState apply(
      byte[] txId,
      Governance.TxGovernance governance,
      DelegationCerts.TxDelegations delegations,
      Events events,
      long currentEpoch,
      long drepActivity,
      long govActionLifetime) {
    return apply(
        txId,
        governance,
        delegations,
        events,
        currentEpoch,
        drepActivity,
        govActionLifetime,
        VoteDelegationState.POST_BOOTSTRAP_MAJOR);
  }

  /**
   * Fold one valid transaction applied in {@code currentEpoch}.
   *
   * @param drepActivity the {@code dRepActivity} parameter in force
   * @param govActionLifetime the {@code govActionLifetime} parameter in force
   * @param protocolMajor the protocol major in force; in 9, the Conway bootstrap phase, a {@code
   *     reg_drep} sets its expiry without the dormant-epoch counter ({@link DRepActivity})
   */
  LedgerAccountingGovernanceState apply(
      byte[] txId,
      Governance.TxGovernance governance,
      DelegationCerts.TxDelegations delegations,
      Events events,
      long currentEpoch,
      long drepActivity,
      long govActionLifetime,
      int protocolMajor) {
    Objects.requireNonNull(txId, "txId");
    Objects.requireNonNull(governance, "governance");
    Objects.requireNonNull(delegations, "delegations");
    Objects.requireNonNull(events, "events");
    if (txId.length != 32) {
      throw new IllegalArgumentException("transaction id must be 32 bytes");
    }
    if (currentEpoch < 0 || drepActivity < 0 || govActionLifetime < 0) {
      throw new IllegalArgumentException(
          "epoch, DRep activity, and governance-action lifetime must be non-negative");
    }

    // T8: a DRep the transaction unregisters takes its votes on every tabled action with it, a
    // vote of this transaction included, whatever the certificates after the unregistration do
    // (cardano-ledger a8202cd7f3, Conway/Rules/Gov.hs:610-625, cleanupProposalVotes). Left in
    // place, the vote counted again as soon as the DRep registered anew and had stake delegated.
    GovState nextGov =
        govState.applyTx(txId, governance).withoutDRepVotes(unregisteredDReps(delegations, events));
    // Q5: the certificates fold by the rules of the protocol version in force. In the bootstrap
    // phase a re-delegation adds the account to the new DRep's drepDelegs and leaves it in the old
    // one's (cardano-ledger a8202cd7f3, Conway/Rules/Deleg.hs:291, :335, :359-368), and unreg_drep
    // clears every account of its drepDelegs (Conway/Rules/GovCert.hs:245-254). This used to fold
    // every certificate as a version-10 move and then rebuild the sets one-to-one from the account
    // map, so the old DRep's unregistration left a re-delegated account delegated.
    //
    // Q19: the fold applies the transaction's certificates in certificate order, as CERTS does
    // (Conway/Rules/Certs.hs:251-255), so it has the last word on every staker one of them names.
    // The events are the same certificates in two lists with no order between a vote delegation
    // and a DRep unregistration: laid over the fold, a VoteDelegated put back the delegation that
    // the unreg_drep after it had cleared with the DRep's other delegators. They still speak for a
    // staker the fold did not see, which is a caller that hands in events alone: those are folded
    // as certificates of their own, after the transaction's, so the delegator sets follow them.
    Set<Credential> folded = stakersFoldedIn(delegations);
    List<DelegationCerts.VoteDelegation> unseenVotes = new ArrayList<>();
    List<Credential> unseenClears = new ArrayList<>();
    List<DelegationCerts.CertificateStep> unseen = new ArrayList<>();
    for (var vote : events.vote()) {
      if (vote instanceof VoteDelegated delegated) {
        Credential staker = internal(delegated.credential());
        if (!folded.contains(staker)) {
          DelegationCerts.VoteDelegation cast =
              new DelegationCerts.VoteDelegation(staker, internal(delegated.drep()));
          unseenVotes.add(cast);
          unseen.add(new DelegationCerts.CertificateStep.Delegate(cast));
        }
      } else if (vote instanceof VoteDelegationCleared cleared) {
        Credential staker = internal(cleared.credential());
        if (!folded.contains(staker)) {
          unseenClears.add(staker);
          unseen.add(new DelegationCerts.CertificateStep.DeregisterStake(staker));
        }
      }
    }
    // A DRep the events alone register or unregister changes the registered set and nothing else,
    // as it always did here: the last event of a credential decides.
    Map<Credential, Boolean> registeredByEvent = new LinkedHashMap<>();
    for (var drep : events.drep()) {
      if (drep instanceof DRepRegistered registeredEvent) {
        registeredByEvent.put(internal(registeredEvent.credential()), true);
      } else if (drep instanceof DRepUnregistered unregisteredEvent) {
        registeredByEvent.put(internal(unregisteredEvent.credential()), false);
      }
    }
    VoteDelegationState nextDelegation =
        voteDelegation
            .applyAll(List.of(delegations), protocolMajor)
            .applyAll(
                List.of(
                    new DelegationCerts.TxDelegations(
                        unseenVotes, List.of(), List.of(), List.of(), unseenClears, unseen)),
                protocolMajor)
            .withRestored(Map.of(), registeredByEvent, Map.of());

    if (!supplementalAvailable) {
      if (genesisPending()) {
        throw new IllegalStateException(
            "cannot apply Conway governance before the Conway hard-fork boundary");
      }
      return new LedgerAccountingGovernanceState(
          nextGov,
          nextDelegation,
          relation,
          false,
          false,
          Ratio.ZERO,
          Map.of(),
          -1L,
          Map.of(),
          Map.of(),
          null,
          GovState.EMPTY);
    }

    Map<Credential, Member> nextMembers = new LinkedHashMap<>(committeeMembers);
    for (var event : events.committee()) {
      if (event instanceof CommitteeHotAuthorized authorized) {
        Credential cold = internal(authorized.cold());
        Member existing = nextMembers.get(cold);
        if (existing != null) {
          nextMembers.put(
              cold,
              new Member(Optional.of(internal(authorized.hot())), existing.termEpoch(), false));
        }
      } else if (event instanceof CommitteeColdResigned resigned) {
        Credential cold = internal(resigned.cold());
        Member existing = nextMembers.get(cold);
        if (existing != null) {
          nextMembers.put(cold, new Member(Optional.empty(), existing.termEpoch(), true));
        }
      }
    }

    // P5: every expiry rule of the transaction, in upstream's order: the dormant bump of a
    // transaction that tables a proposal, then each DRep vote, then the DRep certificates. The
    // rules are DRepActivity's (cardano-ledger a8202cd7f3, Conway/Rules/Certs.hs:266-300 and
    // Conway/Rules/GovCert.hs:210-270). The expiry used to be written here at registration alone,
    // so a DRep that voted or sent update_drep afterwards was still dropped from the tally at
    // registration + dRepActivity, its No with it.
    nextGov =
        nextGov.withDRepActivity(
            govState
                .drepActivity()
                .applyTx(
                    drepActivityOf(governance, delegations, events),
                    currentEpoch,
                    drepActivity,
                    protocolMajor));

    Map<GovActionId, Long> nextProposalExpiry = new LinkedHashMap<>(proposalExpiry);
    long tabledExpiry = Math.addExact(currentEpoch, govActionLifetime);
    for (int index = 0; index < governance.proposals().size(); index++) {
      nextProposalExpiry.put(new GovActionId(txId, index), tabledExpiry);
    }
    return new LedgerAccountingGovernanceState(
        nextGov,
        nextDelegation,
        relation,
        true,
        committeePresent,
        committeeThreshold,
        nextMembers,
        currentEpoch,
        pulserDrepExpiry,
        nextProposalExpiry,
        seededDrepDistribution,
        frozenProposals);
  }

  /**
   * {@link #enact(LedgerState, byte[], long, boolean, long)} for a caller whose {@code ledger} has
   * not crossed the boundary yet: the treasury RATIFY is bounded by is then the ledger's own.
   */
  Boundary enact(LedgerState ledger, byte[] rawProtocol, long enteredEpoch, boolean install) {
    Objects.requireNonNull(ledger, "ledger");
    return enact(ledger, rawProtocol, enteredEpoch, install, treasuryOf(ledger));
  }

  /**
   * Ratify and enact at the boundary into {@code enteredEpoch}.
   *
   * @param ratifyTreasury the treasury held through the completed epoch: the bound of RATIFY's
   *     {@code withdrawalCanWithdraw}. Upstream that is {@code ensTreasury}, set from the epoch
   *     state when the pulser is created at the end of the previous boundary (cardano-ledger {@code
   *     a8202cd7f3}, {@code Conway/Governance.hs:505-509}; {@code Conway/Rules/Ratify.hs:292-295,
   *     :340}), so it holds neither this boundary's reward update ({@code
   *     Conway/Rules/NewEpoch.hs:168-175}) nor the donations of the completed epoch ({@code
   *     Conway/Rules/Epoch.hs:354}). The enacted withdrawals are still taken from the pot {@code
   *     ledger} holds now ({@code Epoch.hs:239}).
   */
  Boundary enact(
      LedgerState ledger,
      byte[] rawProtocol,
      long enteredEpoch,
      boolean install,
      long ratifyTreasury) {
    Objects.requireNonNull(ledger, "ledger");
    Objects.requireNonNull(rawProtocol, "rawProtocol");
    if (!supplementalAvailable) {
      return new Boundary(this, rawProtocol, List.of(), List.of());
    }
    if (enteredEpoch < 0) {
      throw new IllegalArgumentException("enteredEpoch must be non-negative");
    }
    if (ratifyTreasury < 0) {
      throw new IllegalArgumentException("ratifyTreasury must be non-negative");
    }
    Inputs inputs =
        ratifyInputs(ledger, rawProtocol, enteredEpoch, ratifyTreasury)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "cannot enact without the exact epoch stake distribution"));
    // T5: RATIFY tallies the proposals and votes frozen at the last boundary (upstream's pulser,
    // dpProposals, cardano-ledger a8202cd7f3 Conway/Governance.hs:510), and its verdict is then
    // applied to the live proposals below (Conway/Rules/Epoch.hs:300-319, the note above
    // proposalsApplyEnactment). This used to tally the live proposals, so an action tabled and
    // voted during the epoch just completed, or a vote cast during it, counted one boundary early.
    RatifyLoop.Outcome outcome =
        GovernanceEnactment.enactForEpoch(
            frozenProposals, rawProtocol, relation, enteredEpoch, inputs);

    // L-GOVPRUNE: the whole removal set upstream returns deposits for and drops from the tabled
    // set at this boundary — the enacted ids, the expired ids, and (for a chaining purpose) the
    // siblings and descendants each of them takes down with it (cardano-ledger a8202cd7f3,
    // Conway/Governance/Proposals.hs:465-504 proposalsRemoveWithDescendants /
    // proposalsApplyEnactment; Conway/Rules/Epoch.hs:318-333 returns allRemovedGovActions in one
    // pass). Computed once so removal and deposit return cannot disagree: this used to remove only
    // enactedIds ∪ expiredIds and return only the enacted deposits, leaving a sibling of an
    // enacted action or a descendant of an expired one tabled with its deposit returning late, at
    // its own (later) expiry.
    java.util.LinkedHashSet<GovActionId> removed =
        govState.idsRemovedByEnactment(outcome.enactedIds(), outcome.expiredIds());
    ledger.returnEnactedProposalDeposits(removed);
    // BEAN-AR-20260818-26: an enacted TreasuryWithdrawals actually moves ADA. Applied HERE, before
    // the proposals are removed below, because this is the last point at which the enacted ids can
    // still be resolved back to their actions.
    for (GovActionId id : outcome.enactedIds()) {
      Governance.ProposalProcedure proposal = frozenProposals.tabledProposals().get(id);
      if (proposal != null
          && proposal.action() instanceof Governance.GovAction.TreasuryWithdrawals w) {
        ledger.applyEnactedTreasuryWithdrawals(w.rewardAccounts(), w.coins());
      }
    }
    GovState nextGov = govState.removeProposals(removed);
    Map<GovActionId, Long> nextProposalExpiry = new LinkedHashMap<>(proposalExpiry);
    removed.forEach(nextProposalExpiry::remove);
    // T7: an epoch boundary that keeps no proposal to vote on counts one dormant epoch, and the
    // next transaction that tables a proposal adds the count to every DRep's expiry (cardano-ledger
    // a8202cd7f3, Conway/Rules/Epoch.hs:199-205, called at :345 on the proposals the boundary
    // keeps; the bump is DRepActivity.applyTx's). Nothing was counted here, so a DRep that was
    // silent through a quiet stretch was dropped from the tally that many epochs early.
    if (DRepActivity.boundaryIsDormant(enteredEpoch, nextProposalExpiry.values())) {
      nextGov = nextGov.withDRepActivity(nextGov.drepActivity().afterDormantEpoch());
    }

    // Q5: the boundary that enters protocol version 10 rebuilds the delegator sets and removes
    // every delegation to a DRep that is not registered (updateDRepDelegations, cardano-ledger
    // a8202cd7f3, Conway/Rules/HardFork.hs:75-76, :82-105; HARDFORK runs when the major rises,
    // Conway/Rules/Epoch.hs:371-375). This state never ran it, so a bootstrap delegation to an
    // unregistered credential counted for it as soon as it registered.
    VoteDelegationState nextDelegation = voteDelegation;
    if (outcome.pparams() != null
        && protocolMajorOf(outcome.pparams()) == VoteDelegationState.POST_BOOTSTRAP_MAJOR
        && protocolMajorOf(rawProtocol) < VoteDelegationState.POST_BOOTSTRAP_MAJOR) {
      nextDelegation =
          voteDelegation
              .migrateIntoProtocolVersion10()
              .withEnactedMajor(VoteDelegationState.POST_BOOTSTRAP_MAJOR);
    }

    CommitteeEvolution committee = evolveCommittee(outcome.enactedIds());
    LedgerAccountingGovernanceState next =
        new LedgerAccountingGovernanceState(
            nextGov,
            nextDelegation,
            outcome.enacted(),
            true,
            committee.present(),
            committee.threshold(),
            committee.members(),
            enteredEpoch,
            Map.of(), // the snapshot pulser's expiries were for this boundary alone
            nextProposalExpiry,
            null,
            // T5: the set the next boundary ratifies is the live one this boundary leaves, frozen
            // here as the pulser created at the end of the boundary freezes it (Epoch.hs:376).
            nextGov);
    // The provider owns rawProtocol. Monitor mode deliberately advances the real RATIFY state just
    // like enforce mode; install controls only whether the returned candidate replaces those bytes.
    if (install) {
      Objects.requireNonNull(outcome.pparams(), "candidate protocol");
    }
    return new Boundary(next, outcome.pparams(), outcome.enactedIds(), outcome.expiredIds());
  }

  Optional<CommitteeView> committee() {
    if (!supplementalAvailable) {
      return Optional.empty();
    }
    List<CommitteeMemberView> members =
        committeeMembers.entrySet().stream()
            .sorted(Map.Entry.comparingByKey(CREDENTIAL_ORDER))
            .map(
                entry ->
                    new CommitteeMemberView(
                        neutral(entry.getKey()),
                        entry.getValue().hot().map(LedgerAccountingGovernanceState::neutral),
                        entry.getValue().termEpoch(),
                        entry.getValue().resigned()))
            .toList();
    return Optional.of(
        new CommitteeView(
            committeePresent,
            currentEpoch < 0 ? OptionalLong.empty() : OptionalLong.of(currentEpoch),
            rational(committeeThreshold),
            members));
  }

  Optional<ActionTallyView> actionTally(
      LedgerGovernanceProjection.ActionId actionId, LedgerState ledger, byte[] rawProtocol) {
    Objects.requireNonNull(actionId, "actionId");
    Objects.requireNonNull(ledger, "ledger");
    if (!supplementalAvailable || rawProtocol == null || currentEpoch < 0) {
      return Optional.empty();
    }
    GovActionId internalId = internal(actionId);
    if (govState.proposal(internalId).isEmpty()) {
      return Optional.empty();
    }
    Optional<Inputs> inputs = inputs(ledger, rawProtocol, currentEpoch, treasuryOf(ledger));
    if (inputs.isEmpty()) {
      return Optional.empty();
    }
    return GovernanceEnactment.explain(govState, rawProtocol, relation, inputs.orElseThrow())
        .stream()
        .filter(diagnostic -> diagnostic.id().equals(internalId))
        .findFirst()
        .map(
            diagnostic ->
                new ActionTallyView(
                    actionId,
                    rational(diagnostic.dRepRatio()),
                    rational(diagnostic.spoRatio()),
                    committeePresent
                        ? Optional.of(rational(diagnostic.committeeRatio()))
                        : Optional.empty()));
  }

  OptionalLong drepVotingPower(
      LedgerStateEventProjection.Credential credential, LedgerState ledger) {
    Objects.requireNonNull(credential, "credential");
    Objects.requireNonNull(ledger, "ledger");
    if (!supplementalAvailable || currentEpoch < 0 || ledger.stakeSnapshots().isEmpty()) {
      return OptionalLong.empty();
    }
    Credential internal = internal(credential);
    OptionalLong expiry = govState.drepActivity().expiryOf(internal);
    if (!voteDelegation.isRegistered(internal)
        || expiry.isEmpty()
        || currentEpoch > expiry.getAsLong()) {
      return OptionalLong.empty();
    }
    long votingPower = 0L;
    DRep target = new DRep.Credentialed(internal);
    for (Map.Entry<Credential, DRep> delegation : voteDelegation.delegations().entrySet()) {
      if (target.equals(delegation.getValue())) {
        votingPower = Math.addExact(votingPower, ledger.setSnapshotStakeOf(delegation.getKey()));
      }
    }
    return OptionalLong.of(votingPower);
  }

  byte[] encode() {
    CborWriter writer = new CborWriter();
    writer
        .writeArrayHeader(TOP_ARITY)
        .writeText(MAGIC)
        .writeUInt(FORMAT_VERSION)
        .writeBool(supplementalAvailable)
        .writeBytes(GovStateCheckpointCodec.encode(govState, voteDelegation));
    writeRelation(writer, relation);
    writer.writeInt(currentEpoch).writeBool(committeePresent);
    writeRatio(writer, committeeThreshold);
    writeMembers(writer, committeeMembers);
    writeCredentialEpochs(writer, pulserDrepExpiry);
    writeActionEpochs(writer, proposalExpiry);
    writeOptionalDistribution(writer, seededDrepDistribution);
    writer.writeBytes(GovStateCheckpointCodec.encode(frozenProposals, VoteDelegationState.EMPTY));
    return writer.toByteArray();
  }

  static LedgerAccountingGovernanceState decode(byte[] bytes) {
    Objects.requireNonNull(bytes, "bytes");
    CborReader reader = new CborReader(MemorySegment.ofArray(bytes));
    long arity = reader.readArrayHeader();
    String magic = reader.readTextString();
    if (!MAGIC.equals(magic)) {
      throw new IllegalStateException("unsupported accounting governance magic: " + magic);
    }
    long version = reader.readUInt();
    if (version == 1L) {
      // Its expiries are the registration epoch plus dRepActivity, whatever the DRep did since. A
      // fold resumed from them drops DReps from the tally that the chain still counts.
      throw new IllegalStateException(
          "accounting governance checkpoint format 1 is not resumed from: its DRep expiries were"
              + " never moved by a vote, an update_drep or a dormant epoch; seed the provider"
              + " again from a ledger snapshot or from genesis");
    }
    if (version == 2L) {
      // T5: written by a fold that ratified its live proposals at every boundary. It holds no set
      // frozen at its last boundary, and that set cannot be rebuilt from the live one, which has
      // every proposal and vote since mixed in; the fold behind it may also have enacted an action
      // one boundary early already.
      throw new IllegalStateException(
          "accounting governance checkpoint format 2 is not resumed from: it holds no proposal"
              + " set frozen at its last boundary, which the next boundary ratifies, and the fold"
              + " that wrote it ratified its live proposals; a refold follows: seed the provider"
              + " again from a ledger snapshot or from genesis and fold the blocks since");
    }
    if (version != FORMAT_VERSION) {
      throw new IllegalStateException("unsupported accounting governance version: " + version);
    }
    if (arity != TOP_ARITY) {
      throw new IllegalStateException(
          "accounting governance state expected " + TOP_ARITY + " items, got " + arity);
    }
    boolean available = reader.readBool();
    GovStateCheckpointCodec.GovStateCheckpoint checkpoint =
        GovStateCheckpointCodec.decode(readBytes(reader));
    GovRelation relation = readRelation(reader);
    long currentEpoch = reader.readInt();
    boolean committeePresent = reader.readBool();
    Ratio threshold = readRatio(reader);
    Map<Credential, Member> members = readMembers(reader);
    Map<Credential, Long> pulserDrepExpiry = readCredentialEpochs(reader);
    Map<GovActionId, Long> proposalExpiry = readActionEpochs(reader);
    DRepStakeDistribution distribution = readOptionalDistribution(reader);
    GovState frozen = GovStateCheckpointCodec.decode(readBytes(reader)).gov();
    requireConsumed(reader);
    LedgerAccountingGovernanceState decoded =
        new LedgerAccountingGovernanceState(
            checkpoint.gov(),
            checkpoint.voteDelegation(),
            relation,
            available,
            committeePresent,
            threshold,
            members,
            currentEpoch,
            pulserDrepExpiry,
            proposalExpiry,
            distribution,
            frozen);
    if (!Arrays.equals(bytes, decoded.encode())) {
      throw new IllegalStateException(
          "accounting governance checkpoint is not canonically encoded");
    }
    return decoded;
  }

  /**
   * L-RAT: the treasury of {@code ledger}, or 0 when it has no pots seeded yet. The bound RATIFY
   * enforces (withdrawalCanWithdraw) is only as good as the pot handed to it, so this fails CLOSED:
   * a 0 treasury stalls a withdrawal (recoverable, it is re-ratified next boundary), while the
   * Long.MAX_VALUE this used to inherit enacted every withdrawal that cleared its thresholds — an
   * over-draw the network does not make, which is a consensus divergence.
   */
  private static long treasuryOf(LedgerState ledger) {
    return ledger.pots().map(Pots::treasury).orElse(0L);
  }

  /**
   * X22: the inputs the boundary into {@code epoch} ratifies by, assembled by the node's own code:
   * {@link LiveRatifyInputs#assemble(VoteDelegationState, java.util.function.ToLongFunction, Map,
   * LiveRatifyInputs.PulserLedger, java.util.function.Predicate, CommitteeState,
   * java.util.function.ToLongFunction, long)} with a pulser ledger, the call the node's RATIFY
   * monitor makes. So the deposits of the proposals the pulser froze ({@link #frozenProposals}) are
   * voting stake, of the return account's DRep and of the pool it delegates to, and a pool that did
   * not vote counts by the same default-vote rule.
   *
   * <p>Upstream the pulser freezes {@code dpProposalDeposits = proposalsDeposits props} with its
   * proposals (cardano-ledger {@code a8202cd7f3} {@code Conway/Governance.hs:511}; {@code
   * Conway/Governance/Proposals.hs:566-577}), and {@code computeDRepDistr} adds them to the DRep's
   * and the pool's stake ({@code Conway/Governance/DRepPulser.hs:215-232}). The projection used to
   * build its inputs with an overload that counts no deposit, so the coin a proposer locked stopped
   * voting while its proposal was tabled.
   *
   * <p>A snapshot seed's first boundary keeps the pulser's own DRep distribution, which upstream
   * computed with the deposits already.
   */
  private Optional<Inputs> ratifyInputs(
      LedgerState ledger, byte[] rawProtocol, long epoch, long treasury) {
    long ratifyEpoch = epoch - 1;
    var poolDistribution = ledger.poolDistributionForEpoch(epoch);
    if (poolDistribution.isEmpty()) {
      return Optional.empty();
    }
    Map<Credential, Long> poolStakes = new LinkedHashMap<>();
    poolDistribution
        .orElseThrow()
        .pools()
        .forEach(pool -> poolStakes.put(Credential.keyHash(pool.poolId()), pool.totalStake()));
    CommitteeState committee = committeeState(ratifyEpoch, committeeMinSize(rawProtocol));
    ensureProposalExpiries();
    DRepActivity activity = govState.drepActivity();
    Inputs assembled =
        LiveRatifyInputs.assemble(
            voteDelegation,
            ledger::setSnapshotStakeOf,
            poolStakes,
            pulserLedger(ledger, proposalDeposits(frozenProposals)),
            seededDrepDistribution == null
                ? credential -> activity.expiredAt(credential, ratifyEpoch)
                : credential -> pulserDRepExpired(credential, ratifyEpoch),
            committee,
            action -> proposalExpiry.get(action),
            treasury);
    if (seededDrepDistribution == null) {
      return Optional.of(assembled);
    }
    return Optional.of(
        new Inputs(
            seededDrepDistribution,
            assembled.dRepExpired(),
            assembled.spoStakes(),
            assembled.totalActiveStake(),
            committee,
            assembled.expiresAfter(),
            treasury));
  }

  /**
   * The ledger as the node's RATIFY monitor reads it beside the stake ({@code
   * GovernanceBoot.pulserLedger} over the same {@link LedgerState} methods): an account's pool is
   * its stake delegation, a pool's reward account that of its current registration.
   *
   * @param deposits the deposits the pulser counts, per return credential
   */
  private static LiveRatifyInputs.PulserLedger pulserLedger(
      LedgerState ledger, Map<Credential, Long> deposits) {
    Map<Credential, Long> frozenDeposits = Map.copyOf(deposits);
    return new LiveRatifyInputs.PulserLedger() {
      @Override
      public Map<Credential, Long> proposalDeposits() {
        return frozenDeposits;
      }

      @Override
      public Optional<Credential> stakePoolOf(Credential account) {
        return ledger.delegatedPool(account).map(hex -> Credential.keyHash(HEX.parseHex(hex)));
      }

      @Override
      public Optional<Credential> rewardAccountOf(Credential pool) {
        return ledger
            .currentPoolParametersOf(HEX.formatHex(pool.hash()))
            .map(PoolParameters::rewardAccount);
      }
    };
  }

  /**
   * Upstream {@code proposalsDeposits} (cardano-ledger {@code a8202cd7f3} {@code
   * Conway/Governance/Proposals.hs:566-577}): the deposit of every proposal of {@code gov}, summed
   * per return credential.
   */
  private static Map<Credential, Long> proposalDeposits(GovState gov) {
    Map<Credential, Long> deposits = new LinkedHashMap<>();
    for (Governance.ProposalProcedure proposal : gov.tabledProposals().values()) {
      Credential returned = Addresses.rewardAccountCredential(proposal.rewardAccount());
      if (returned != null) {
        deposits.merge(returned, proposal.deposit(), Math::addExact);
      }
    }
    return deposits;
  }

  /**
   * The ratios {@link #actionTally} shows: the live state at {@code epoch}, without the pulser's
   * deposits. A view, not a decision; the boundary ratifies by {@link #ratifyInputs}.
   */
  private Optional<Inputs> inputs(
      LedgerState ledger, byte[] rawProtocol, long epoch, long treasury) {
    // BEAN-AR2-20260818-10: `epoch` is the epoch being ENTERED, and it serves two different jobs
    // here. The stake snapshot is keyed by the entering epoch and stays as-is. The RATIFY rules
    // below — committee term and DRep expiry — are upstream `reCurrentEpoch` comparisons, and
    // `reCurrentEpoch` is the epoch that just COMPLETED (the pulser is created at the boundary into
    // eNo and consumed one boundary later; Conway/Rules/Epoch.hs:372, DRepPulser.hs:404). Mixing
    // the
    // two is what made bean expire governance state one boundary early.
    long ratifyEpoch = epoch - 1;
    var poolDistribution = ledger.poolDistributionForEpoch(epoch);
    if (poolDistribution.isEmpty()) {
      return Optional.empty();
    }
    Map<Credential, Long> poolStakes = new LinkedHashMap<>();
    poolDistribution
        .orElseThrow()
        .pools()
        .forEach(pool -> poolStakes.put(Credential.keyHash(pool.poolId()), pool.totalStake()));
    CommitteeState committee = committeeState(ratifyEpoch, committeeMinSize(rawProtocol));
    ensureProposalExpiries();
    if (seededDrepDistribution == null) {
      DRepActivity activity = govState.drepActivity();
      return Optional.of(
          LiveRatifyInputs.assemble(
              voteDelegation,
              ledger::setSnapshotStakeOf,
              poolStakes,
              pool -> defaultVoteOf(pool, ledger),
              credential -> activity.expiredAt(credential, ratifyEpoch),
              committee,
              action -> proposalExpiry.get(action),
              treasury));
    }

    List<SpoStake> pools = new ArrayList<>(poolStakes.size());
    long totalActiveStake = 0L;
    for (Map.Entry<Credential, Long> pool : poolStakes.entrySet()) {
      pools.add(new SpoStake(pool.getKey(), pool.getValue(), defaultVoteOf(pool.getKey(), ledger)));
      totalActiveStake = Math.addExact(totalActiveStake, pool.getValue());
    }
    return Optional.of(
        new Inputs(
            seededDrepDistribution,
            credential -> pulserDRepExpired(credential, ratifyEpoch),
            pools,
            totalActiveStake,
            committee,
            action -> proposalExpiry.get(action),
            treasury));
  }

  /**
   * P28: how {@code pool} counts when it did not vote, from what the reward account of its current
   * registration delegates its vote to: always-abstain takes its stake out of the denominator,
   * always-no-confidence is a Yes on a motion of no confidence, anything else is a No. The mapping
   * is the one the node's tally uses ({@link LiveRatifyInputs#defaultVote}, upstream {@code
   * defaultStakePoolVote}, cardano-ledger a8202cd7f3 {@code Conway/Governance.hs:560-577}; applied
   * at {@code Conway/Rules/Ratify.hs:217-221}). Every pool used to be a No here, which kept the
   * abstaining pools' stake in the denominator and understated the ratio.
   */
  private VoteTally.DefaultVote defaultVoteOf(Credential pool, LedgerState ledger) {
    return LiveRatifyInputs.defaultVote(
        ledger
            .currentPoolParametersOf(HEX.formatHex(pool.hash()))
            .map(PoolParameters::rewardAccount)
            .flatMap(voteDelegation::delegationOf));
  }

  private CommitteeState committeeState(long epoch, long minimumSize) {
    List<CommitteeMember> members = new ArrayList<>(committeeMembers.size());
    long active = 0L;
    for (Member member : committeeMembers.values()) {
      boolean counts =
          committeePresent
              && !member.resigned()
              && member.hot().isPresent()
              && epoch <= member.termEpoch();
      if (counts) {
        active++;
      }
      members.add(new CommitteeMember(member.hot(), counts));
    }
    return new CommitteeState(
        List.copyOf(members),
        committeeThreshold,
        committeePresent,
        committeePresent && active >= minimumSize);
  }

  private CommitteeEvolution evolveCommittee(List<GovActionId> enacted) {
    boolean present = committeePresent;
    Ratio threshold = committeeThreshold;
    Map<Credential, Member> members = new LinkedHashMap<>(committeeMembers);
    for (GovActionId id : enacted) {
      GovAction action = frozenProposals.proposal(id).orElseThrow().action();
      if (action instanceof GovAction.NoConfidence) {
        present = false;
        threshold = Ratio.ZERO;
        members.clear();
      } else if (action instanceof GovAction.UpdateCommittee update) {
        present = true;
        update.removed().forEach(members::remove);
        // Q18: ENACT changes only the term of a member it adds (Map.union membersToAdd, cardano-
        // ledger a8202cd7f3 Conway/Rules/Enact.hs:108-111, :118-131). The hot key or resignation
        // of a member already seated is the VState's, kept for every member of the new committee
        // (Map.intersection, Conway/Rules/Epoch.hs:347, :423-427). It used to be dropped here, so
        // the member's later votes no longer counted.
        for (Governance.CommitteeMember added : update.added()) {
          Member seated = members.get(added.coldCredential());
          members.put(
              added.coldCredential(),
              seated == null
                  ? new Member(Optional.empty(), added.epoch(), false)
                  : new Member(seated.hot(), added.epoch(), seated.resigned()));
        }
        threshold = new Ratio(update.quorum().numerator(), update.quorum().denominator());
      }
    }
    return new CommitteeEvolution(present, threshold, members);
  }

  /**
   * The stakers whose vote delegation the certificate fold of {@code delegations} decides: every
   * one that a vote delegation or a stake deregistration of the transaction names.
   */
  private static Set<Credential> stakersFoldedIn(DelegationCerts.TxDelegations delegations) {
    Set<Credential> stakers = new LinkedHashSet<>();
    for (DelegationCerts.CertificateStep step : delegations.certificateOrder()) {
      switch (step) {
        case DelegationCerts.CertificateStep.Delegate vote ->
            stakers.add(vote.delegation().staker());
        case DelegationCerts.CertificateStep.DeregisterStake drop -> stakers.add(drop.staker());
        case DelegationCerts.CertificateStep.RegisterDRep ignored -> {}
        case DelegationCerts.CertificateStep.UnregisterDRep ignored -> {}
      }
    }
    return stakers;
  }

  /**
   * Every DRep a certificate of the transaction unregisters, from both descriptions of it this
   * state is handed: the certificate fold's and the events'.
   */
  private static Set<Credential> unregisteredDReps(
      DelegationCerts.TxDelegations delegations, Events events) {
    Set<Credential> dreps = new LinkedHashSet<>(delegations.dRepUnregistrations());
    for (var event : events.drep()) {
      if (event instanceof DRepUnregistered unregistered) {
        dreps.add(internal(unregistered.credential()));
      }
    }
    return dreps;
  }

  /**
   * The DRep steps of one transaction for {@link DRepActivity#applyTx}: its DRep voters and its
   * DRep certificates in certificate order, from the certificate fold. A registration or an
   * unregistration that only the events name (a caller that hands in events alone) follows them.
   */
  private static DRepActivity.TxActivity drepActivityOf(
      Governance.TxGovernance governance,
      DelegationCerts.TxDelegations delegations,
      Events events) {
    DRepActivity.TxActivity folded = DRepActivity.TxActivity.of(governance, delegations);
    Set<Credential> stepped = new LinkedHashSet<>();
    folded.steps().forEach(step -> stepped.add(step.dRep()));
    List<DRepActivity.Step> steps = new ArrayList<>(folded.steps());
    for (var event : events.drep()) {
      if (event instanceof DRepRegistered registered) {
        Credential drep = internal(registered.credential());
        if (!stepped.contains(drep)) {
          steps.add(new DRepActivity.Step.Register(drep));
        }
      } else if (event instanceof DRepUnregistered unregistered) {
        Credential drep = internal(unregistered.credential());
        if (!stepped.contains(drep)) {
          steps.add(new DRepActivity.Step.Unregister(drep));
        }
      }
    }
    return steps.size() == folded.steps().size()
        ? folded
        : new DRepActivity.TxActivity(folded.tablesProposal(), folded.dRepVoters(), steps);
  }

  /** Whether the snapshot pulser's copy leaves {@code credential} out at {@code epoch}. */
  private boolean pulserDRepExpired(Credential credential, long epoch) {
    Long expiry = pulserDrepExpiry.get(credential);
    return expiry == null || epoch > expiry;
  }

  private void ensureProposalExpiries() {
    for (GovActionId id : govState.tabledProposals().keySet()) {
      if (!proposalExpiry.containsKey(id)) {
        throw new IllegalStateException("missing expiry for tabled governance action " + id);
      }
    }
  }

  private void validate() {
    if (currentEpoch < -1) {
      throw new IllegalArgumentException("currentEpoch must be -1 or non-negative");
    }
    if (committeeThreshold.numerator().signum() < 0
        || committeeThreshold.compareTo(Ratio.ONE) > 0) {
      throw new IllegalArgumentException("committee threshold must be within [0,1]");
    }
    committeeMembers.forEach(
        (credential, member) -> {
          Objects.requireNonNull(credential, "committee credential");
          Objects.requireNonNull(member, "committee member");
          if (member.termEpoch() < 0) {
            throw new IllegalArgumentException("committee term must be non-negative");
          }
          if (member.resigned() && member.hot().isPresent()) {
            throw new IllegalArgumentException(
                "a resigned committee member cannot retain a hot key");
          }
        });
    validateEpochs(pulserDrepExpiry, "pulser DRep expiry");
    validateEpochs(proposalExpiry, "proposal expiry");
    if (seededDrepDistribution == null && !pulserDrepExpiry.isEmpty()) {
      throw new IllegalArgumentException(
          "pulser DRep expiries without the pulser's DRep distribution");
    }
    if (supplementalAvailable) {
      if (currentEpoch < 0) {
        throw new IllegalArgumentException("available supplemental state requires a current epoch");
      }
      if (!govState.drepActivity().tracked()) {
        throw new IllegalArgumentException("available supplemental state must track DRep expiries");
      }
      if (!proposalExpiry.keySet().equals(govState.tabledProposals().keySet())) {
        throw new IllegalArgumentException(
            "proposal expiry keys must exactly match the tabled governance actions");
      }
      if (!committeePresent && !committeeMembers.isEmpty()) {
        throw new IllegalArgumentException("an absent committee cannot carry committee members");
      }
      // Upstream the pulser's proposals are a subset of the live ones: a proposal leaves the live
      // set only at a boundary, and the pulser is frozen after that boundary's removals.
      if (!govState
          .tabledProposals()
          .keySet()
          .containsAll(frozenProposals.tabledProposals().keySet())) {
        throw new IllegalArgumentException(
            "the frozen proposals must be tabled governance actions");
      }
    } else if (frozenProposals.tabledCount() != 0) {
      throw new IllegalArgumentException(
          "unavailable supplemental state must not carry frozen proposals");
    }
    if (!supplementalAvailable) {
      if (genesisPending()) {
        if (currentEpoch != -1
            || !govState.tabledProposals().isEmpty()
            || !govState.votes().isEmpty()
            || !voteDelegation.delegations().isEmpty()
            || !voteDelegation.registeredDReps().isEmpty()
            || !relation.equals(GovRelation.ROOT)
            || !pulserDrepExpiry.isEmpty()
            || !proposalExpiry.isEmpty()
            || seededDrepDistribution != null) {
          throw new IllegalArgumentException(
              "pending Conway genesis state may carry only its constitutional committee");
        }
      } else if (currentEpoch != -1
          || !committeeThreshold.equals(Ratio.ZERO)
          || !committeeMembers.isEmpty()
          || !pulserDrepExpiry.isEmpty()
          || !proposalExpiry.isEmpty()
          || seededDrepDistribution != null) {
        throw new IllegalArgumentException(
            "unavailable supplemental state must not carry supplemental values");
      }
    }
  }

  private boolean genesisPending() {
    return !supplementalAvailable && committeePresent;
  }

  private static void validateEpochs(Map<?, Long> values, String label) {
    values.forEach(
        (key, epoch) -> {
          Objects.requireNonNull(key, label + " key");
          if (epoch == null || epoch < 0) {
            throw new IllegalArgumentException(label + " must be non-negative");
          }
        });
  }

  /** The protocol major of a Conway parameter array: the first item of field 12. */
  private static long protocolMajorOf(byte[] rawProtocol) {
    CborReader reader = new CborReader(MemorySegment.ofArray(rawProtocol));
    long arity = reader.readArrayHeader();
    if (arity >= 0 && arity <= 12) {
      throw new IllegalArgumentException("protocol parameters do not contain a protocol version");
    }
    for (int index = 0; index < 12; index++) {
      reader.skipValue();
    }
    requireArray(reader, 2, "protocol version");
    return reader.readUInt();
  }

  private static long committeeMinSize(byte[] rawProtocol) {
    CborReader reader = new CborReader(MemorySegment.ofArray(rawProtocol));
    long arity = reader.readArrayHeader();
    if (arity >= 0 && arity <= 24) {
      throw new IllegalArgumentException(
          "protocol parameters do not contain committee minimum size");
    }
    for (int index = 0; index < 24; index++) {
      reader.skipValue();
    }
    return reader.readUInt();
  }

  private static Credential internal(LedgerStateEventProjection.Credential credential) {
    return new Credential(credential.script(), credential.hash());
  }

  private static LedgerStateEventProjection.Credential neutral(Credential credential) {
    return new LedgerStateEventProjection.Credential(credential.isScript(), credential.hash());
  }

  private static DRep internal(LedgerStateEventProjection.DRep drep) {
    if (drep instanceof CredentialDRep credentialed) {
      return new DRep.Credentialed(internal(credentialed.credential()));
    }
    if (drep instanceof LedgerStateEventProjection.AlwaysAbstain) {
      return new DRep.Abstain();
    }
    if (drep instanceof LedgerStateEventProjection.AlwaysNoConfidence) {
      return new DRep.NoConfidence();
    }
    throw new IllegalStateException("unsupported DRep value " + drep.getClass());
  }

  private static GovActionId internal(LedgerGovernanceProjection.ActionId actionId) {
    return new GovActionId(actionId.txId(), actionId.index());
  }

  private static RationalView rational(Ratio ratio) {
    return new RationalView(ratio.numerator(), ratio.denominator());
  }

  private static void writeRelation(CborWriter writer, GovRelation relation) {
    writer.writeArrayHeader(4);
    writeOptionalAction(writer, relation.committee());
    writeOptionalAction(writer, relation.constitution());
    writeOptionalAction(writer, relation.hardFork());
    writeOptionalAction(writer, relation.pparams());
  }

  private static GovRelation readRelation(CborReader reader) {
    requireArray(reader, 4, "governance relation");
    return new GovRelation(
        readOptionalAction(reader),
        readOptionalAction(reader),
        readOptionalAction(reader),
        readOptionalAction(reader));
  }

  private static void writeOptionalAction(CborWriter writer, Optional<GovActionId> actionId) {
    writer.writeArrayHeader(actionId.isPresent() ? 1 : 0);
    actionId.ifPresent(value -> writeAction(writer, value));
  }

  private static Optional<GovActionId> readOptionalAction(CborReader reader) {
    long arity = reader.readArrayHeader();
    if (arity == 0) {
      return Optional.empty();
    }
    if (arity != 1) {
      throw new IllegalStateException("optional action id expected zero or one item");
    }
    return Optional.of(readAction(reader));
  }

  private static void writeRatio(CborWriter writer, Ratio ratio) {
    writer.writeArrayHeader(2).writeInteger(ratio.numerator()).writeInteger(ratio.denominator());
  }

  private static Ratio readRatio(CborReader reader) {
    requireArray(reader, 2, "ratio");
    return new Ratio(reader.readBigInteger(), reader.readBigInteger());
  }

  private static void writeMembers(CborWriter writer, Map<Credential, Member> members) {
    List<Credential> credentials = new ArrayList<>(members.keySet());
    credentials.sort(CREDENTIAL_ORDER);
    writer.writeArrayHeader(credentials.size());
    for (Credential credential : credentials) {
      writer.writeArrayHeader(4);
      writeCredential(writer, credential);
      writeOptionalCredential(writer, members.get(credential).hot());
      writer.writeUInt(members.get(credential).termEpoch());
      writer.writeBool(members.get(credential).resigned());
    }
  }

  private static Map<Credential, Member> readMembers(CborReader reader) {
    long count = requireDefiniteArray(reader, "committee members");
    Map<Credential, Member> members = new HashMap<>(capacity(count));
    for (long index = 0; index < count; index++) {
      requireArray(reader, 4, "committee member");
      Credential cold = readCredential(reader);
      Member member =
          new Member(readOptionalCredential(reader), reader.readUInt(), reader.readBool());
      if (members.putIfAbsent(cold, member) != null) {
        throw new IllegalStateException("duplicate committee credential");
      }
    }
    return members;
  }

  private static void writeCredentialEpochs(CborWriter writer, Map<Credential, Long> values) {
    List<Credential> credentials = new ArrayList<>(values.keySet());
    credentials.sort(CREDENTIAL_ORDER);
    writer.writeMapHeader(credentials.size());
    for (Credential credential : credentials) {
      writeCredential(writer, credential);
      writer.writeUInt(values.get(credential));
    }
  }

  private static Map<Credential, Long> readCredentialEpochs(CborReader reader) {
    long count = requireDefiniteMap(reader, "credential epochs");
    Map<Credential, Long> values = new HashMap<>(capacity(count));
    for (long index = 0; index < count; index++) {
      Credential credential = readCredential(reader);
      if (values.putIfAbsent(credential, reader.readUInt()) != null) {
        throw new IllegalStateException("duplicate credential epoch");
      }
    }
    return values;
  }

  private static void writeActionEpochs(CborWriter writer, Map<GovActionId, Long> values) {
    List<GovActionId> actions = new ArrayList<>(values.keySet());
    actions.sort(ACTION_ORDER);
    writer.writeMapHeader(actions.size());
    for (GovActionId action : actions) {
      writeAction(writer, action);
      writer.writeUInt(values.get(action));
    }
  }

  private static Map<GovActionId, Long> readActionEpochs(CborReader reader) {
    long count = requireDefiniteMap(reader, "action epochs");
    Map<GovActionId, Long> values = new HashMap<>(capacity(count));
    for (long index = 0; index < count; index++) {
      GovActionId action = readAction(reader);
      if (values.putIfAbsent(action, reader.readUInt()) != null) {
        throw new IllegalStateException("duplicate governance action expiry");
      }
    }
    return values;
  }

  private static void writeOptionalDistribution(
      CborWriter writer, DRepStakeDistribution distribution) {
    writer.writeArrayHeader(distribution == null ? 0 : 1);
    if (distribution == null) {
      return;
    }
    List<DRep> dreps = new ArrayList<>(distribution.perDRep().keySet());
    dreps.sort(DREP_ORDER);
    writer.writeMapHeader(dreps.size());
    for (DRep drep : dreps) {
      writeDrep(writer, drep);
      writer.writeUInt(distribution.perDRep().get(drep));
    }
  }

  private static DRepStakeDistribution readOptionalDistribution(CborReader reader) {
    long present = reader.readArrayHeader();
    if (present == 0) {
      return null;
    }
    if (present != 1) {
      throw new IllegalStateException("optional DRep distribution expected zero or one item");
    }
    long count = requireDefiniteMap(reader, "DRep distribution");
    Map<DRep, Long> values = new HashMap<>(capacity(count));
    for (long index = 0; index < count; index++) {
      DRep drep = readDrep(reader);
      long amount = reader.readUInt();
      if (amount < 0 || values.putIfAbsent(drep, amount) != null) {
        throw new IllegalStateException("invalid or duplicate DRep distribution entry");
      }
    }
    return new DRepStakeDistribution(values);
  }

  private static void writeCredential(CborWriter writer, Credential credential) {
    writer.writeArrayHeader(2).writeBool(credential.isScript()).writeBytes(credential.hash());
  }

  private static Credential readCredential(CborReader reader) {
    requireArray(reader, 2, "credential");
    return new Credential(reader.readBool(), readBytes(reader));
  }

  private static void writeOptionalCredential(CborWriter writer, Optional<Credential> credential) {
    writer.writeArrayHeader(credential.isPresent() ? 1 : 0);
    credential.ifPresent(value -> writeCredential(writer, value));
  }

  private static Optional<Credential> readOptionalCredential(CborReader reader) {
    long present = reader.readArrayHeader();
    if (present == 0) {
      return Optional.empty();
    }
    if (present != 1) {
      throw new IllegalStateException("optional credential expected zero or one item");
    }
    return Optional.of(readCredential(reader));
  }

  private static void writeAction(CborWriter writer, GovActionId action) {
    writer.writeArrayHeader(2).writeBytes(action.txId()).writeUInt(action.index());
  }

  private static GovActionId readAction(CborReader reader) {
    requireArray(reader, 2, "governance action id");
    return new GovActionId(readBytes(reader), Math.toIntExact(reader.readUInt()));
  }

  private static void writeDrep(CborWriter writer, DRep drep) {
    int tag = drepTag(drep);
    writer.writeArrayHeader(drep instanceof DRep.Credentialed ? 2 : 1).writeUInt(tag);
    if (drep instanceof DRep.Credentialed credentialed) {
      writer.writeBytes(credentialed.credential().hash());
    }
  }

  private static DRep readDrep(CborReader reader) {
    long arity = reader.readArrayHeader();
    int tag = Math.toIntExact(reader.readUInt());
    return switch (tag) {
      case 0 -> {
        if (arity != 2) {
          throw new IllegalStateException("key DRep must contain a hash");
        }
        yield new DRep.Credentialed(Credential.keyHash(readBytes(reader)));
      }
      case 1 -> {
        if (arity != 2) {
          throw new IllegalStateException("script DRep must contain a hash");
        }
        yield new DRep.Credentialed(Credential.scriptHash(readBytes(reader)));
      }
      case 2 -> {
        if (arity != 1) {
          throw new IllegalStateException("always-abstain DRep has no payload");
        }
        yield new DRep.Abstain();
      }
      case 3 -> {
        if (arity != 1) {
          throw new IllegalStateException("always-no-confidence DRep has no payload");
        }
        yield new DRep.NoConfidence();
      }
      default -> throw new IllegalStateException("unsupported DRep tag " + tag);
    };
  }

  private static int drepTag(DRep drep) {
    if (drep instanceof DRep.Credentialed credentialed) {
      return credentialed.credential().isScript() ? 1 : 0;
    }
    if (drep instanceof DRep.Abstain) {
      return 2;
    }
    if (drep instanceof DRep.NoConfidence) {
      return 3;
    }
    throw new IllegalStateException("unsupported DRep " + drep.getClass());
  }

  private static byte[] readBytes(CborReader reader) {
    return CborSegments.bytes(reader.readByteString());
  }

  private static void requireArray(CborReader reader, long expected, String label) {
    long actual = reader.readArrayHeader();
    if (actual != expected) {
      throw new IllegalStateException(label + " expected " + expected + " items, got " + actual);
    }
  }

  private static long requireDefiniteArray(CborReader reader, String label) {
    long count = reader.readArrayHeader();
    if (count < 0) {
      throw new IllegalStateException(label + " must be a definite-length array");
    }
    return count;
  }

  private static long requireDefiniteMap(CborReader reader, String label) {
    long count = reader.readMapHeader();
    if (count < 0) {
      throw new IllegalStateException(label + " must be a definite-length map");
    }
    return count;
  }

  private static int capacity(long count) {
    if (count > Integer.MAX_VALUE / 2L) {
      throw new IllegalStateException("checkpoint collection is too large");
    }
    return Math.max(16, Math.toIntExact(count * 2L));
  }

  private static void requireConsumed(CborReader reader) {
    if (reader.hasRemaining()) {
      throw new IllegalStateException("accounting governance checkpoint has trailing bytes");
    }
  }

  private record Member(Optional<Credential> hot, long termEpoch, boolean resigned) {
    private Member {
      hot = hot == null ? Optional.empty() : hot;
    }
  }

  private record CommitteeEvolution(
      boolean present, Ratio threshold, Map<Credential, Member> members) {
    private CommitteeEvolution {
      members = Map.copyOf(members);
    }
  }

  record Boundary(
      LedgerAccountingGovernanceState state,
      byte[] candidateProtocol,
      List<GovActionId> enacted,
      List<GovActionId> expired) {

    Boundary {
      Objects.requireNonNull(state, "state");
      candidateProtocol = Objects.requireNonNull(candidateProtocol, "candidateProtocol").clone();
      enacted = List.copyOf(enacted);
      expired = List.copyOf(expired);
    }

    @Override
    public byte[] candidateProtocol() {
      return candidateProtocol.clone();
    }
  }
}
