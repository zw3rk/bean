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
import com.zw3rk.bean.ledger.conway.PoolDistribution;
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
import java.util.function.Function;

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
   * Version 4 (X36): the rest of the DRep pulser frozen at the last boundary ({@link #pulser}):
   * field 9 its DRep expiries, field 11 its DRep stake distribution, field 13 its stake pools with
   * their default votes, field 14 its committee with the hot keys and resignations of that moment.
   * Version 3 held only the snapshot pulser's expiries and distribution there, and nothing frozen
   * at a later boundary: the fold read them live, and what the pulser froze cannot be rebuilt from
   * the live state, so it is refused ({@link #decode}). Version 3 added field 12, {@link
   * #frozenProposals}, the proposals and votes the next boundary ratifies; version 2, without it,
   * is refused. Version 2 moved the DRep expiries into the {@link DRepActivity} inside the embedded
   * governance checkpoint; version 1 kept one map, written at registration and never moved, and is
   * refused too.
   */
  private static final int FORMAT_VERSION = 4;

  private static final int TOP_ARITY = 15;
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

  /**
   * LED12-1: the snapshot's completed {@code RatifyState} ({@code DRComplete}), decoded from {@code
   * ConwayGovState[6]} at seed time. The first post-snapshot boundary adopts its verdict instead of
   * re-tallying the pulser with the snapshot point's live committee authorizations and pool reward
   * accounts ({@code DRepPulser.hs:468-516}). One-shot: {@code null} on every non-snapshot state
   * and on every state past its first boundary.
   */
  private final SnapshotGovStateLoader.DecodedRatifyState snapshotRatify;

  private final boolean supplementalAvailable;
  private final boolean committeePresent;
  private final Ratio committeeThreshold;
  private final Map<Credential, Member> committeeMembers;

  /**
   * DEBUG-EPOCHSTATE gate 2: the verbatim resignation-anchor item bytes for every cold credential
   * whose upstream overlay entry is {@code CommitteeMemberResigned anchor} (cardano-ledger
   * a8202cd7f3, {@code Conway/Rules/GovCert.hs:273-277}: the resign transition overwrites the
   * cold's entry in place, and resignation is terminal — authorising afterwards fails closed).
   * Keyed by cold credential, seated or pending, exactly like the overlay. A resigned member with
   * a {@code null} anchor ({@code SNothing}) has no entry; absent key encodes {@code SNothing}.
   */
  private final Map<Credential, byte[]> committeeResignationAnchors;

  /**
   * LED8-1: hot-key authorizations ({@code Optional.of(hot)}) and cold-key resignations ({@code
   * Optional.empty()}) for cold credentials that are NOT currently seated in {@link
   * #committeeMembers} — authorized or resigned ahead of the {@code UpdateCommittee} that seats
   * them. Upstream keeps such an authorization in the VState only until the next boundary, which
   * intersects the VState with the members of the committee as it then stands (cardano-ledger
   * {@code Epoch.hs:341-348, :423-427}): one the boundary seats lives on in the member, any other
   * is dropped (ZD37). Empty in every pre-existing state.
   */
  private final Map<Credential, Optional<Credential>> pendingAuthorizations;

  private final long currentEpoch;
  private final Map<GovActionId, Long> proposalExpiry;

  /**
   * X36: the rest of what the DRep pulser froze at the last boundary, beside {@link
   * #frozenProposals}: what the next boundary ratifies by. Upstream {@code
   * setFreshDRepPulsingState} freezes the accounts, the instant stake, the mark pool distribution,
   * the DRep states, the committee state, the proposal deposits and the pool parameters (cardano-
   * ledger {@code a8202cd7f3} {@code Conway/Governance.hs:497-514}, from {@code
   * Conway/Rules/Epoch.hs:376}), and {@code finishDRepPulser} builds the next RATIFY environment
   * from those alone ({@code Conway/Governance/DRepPulser.hs:386-407}). The fold read them live at
   * the boundary that decides, so a DRep unregistered, a delegation moved, a hot key resigned or a
   * reward account re-delegated during the epoch changed a verdict the chain had frozen.
   */
  private final Pulser pulser;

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

  /**
   * Whether a construction validates the carried pulser's DRep expiry map. {@link #FULL} rescans
   * it, for every untrusted entry point. {@link #TRUSTED} skips only that one rescan, for the
   * per-transaction {@link #apply} path, which carries the identical already-validated {@link
   * #pulser} reference forward: {@link Pulser} is immutable, so its expiry map is unchanged and
   * still valid, while every other check runs unchanged and in order.
   */
  private enum Trust {
    FULL,
    TRUSTED
  }

  private LedgerAccountingGovernanceState(
      GovState govState,
      VoteDelegationState voteDelegation,
      GovRelation relation,
      boolean supplementalAvailable,
      boolean committeePresent,
      Ratio committeeThreshold,
      Map<Credential, Member> committeeMembers,
      Map<Credential, byte[]> committeeResignationAnchors,
      Map<Credential, Optional<Credential>> pendingAuthorizations,
      long currentEpoch,
      Map<GovActionId, Long> proposalExpiry,
      GovState frozenProposals,
      Pulser pulser) {
    this(
        govState,
        voteDelegation,
        relation,
        null,
        supplementalAvailable,
        committeePresent,
        committeeThreshold,
        committeeMembers,
        committeeResignationAnchors,
        pendingAuthorizations,
        currentEpoch,
        proposalExpiry,
        frozenProposals,
        pulser);
  }

  private LedgerAccountingGovernanceState(
      GovState govState,
      VoteDelegationState voteDelegation,
      GovRelation relation,
      SnapshotGovStateLoader.DecodedRatifyState snapshotRatify,
      boolean supplementalAvailable,
      boolean committeePresent,
      Ratio committeeThreshold,
      Map<Credential, Member> committeeMembers,
      Map<Credential, byte[]> committeeResignationAnchors,
      Map<Credential, Optional<Credential>> pendingAuthorizations,
      long currentEpoch,
      Map<GovActionId, Long> proposalExpiry,
      GovState frozenProposals,
      Pulser pulser) {
    this(
        govState,
        voteDelegation,
        relation,
        snapshotRatify,
        supplementalAvailable,
        committeePresent,
        committeeThreshold,
        committeeMembers,
        committeeResignationAnchors,
        pendingAuthorizations,
        currentEpoch,
        proposalExpiry,
        frozenProposals,
        pulser,
        Trust.FULL);
  }

  private LedgerAccountingGovernanceState(
      GovState govState,
      VoteDelegationState voteDelegation,
      GovRelation relation,
      SnapshotGovStateLoader.DecodedRatifyState snapshotRatify,
      boolean supplementalAvailable,
      boolean committeePresent,
      Ratio committeeThreshold,
      Map<Credential, Member> committeeMembers,
      Map<Credential, byte[]> committeeResignationAnchors,
      Map<Credential, Optional<Credential>> pendingAuthorizations,
      long currentEpoch,
      Map<GovActionId, Long> proposalExpiry,
      GovState frozenProposals,
      Pulser pulser,
      Trust trust) {
    this.govState = Objects.requireNonNull(govState, "govState");
    this.voteDelegation = Objects.requireNonNull(voteDelegation, "voteDelegation");
    this.relation = Objects.requireNonNull(relation, "relation");
    this.snapshotRatify = snapshotRatify;
    this.supplementalAvailable = supplementalAvailable;
    this.committeePresent = committeePresent;
    this.committeeThreshold = Objects.requireNonNull(committeeThreshold, "committeeThreshold");
    this.committeeMembers = Map.copyOf(committeeMembers);
    this.committeeResignationAnchors = Map.copyOf(committeeResignationAnchors);
    this.pendingAuthorizations =
        Map.copyOf(Objects.requireNonNull(pendingAuthorizations, "pendingAuthorizations"));
    this.currentEpoch = currentEpoch;
    this.proposalExpiry = Map.copyOf(proposalExpiry);
    this.frozenProposals =
        Objects.requireNonNull(frozenProposals, "frozenProposals")
            .withDRepActivity(DRepActivity.UNTRACKED);
    this.pulser = Objects.requireNonNull(pulser, "pulser");
    validateHead();
    if (trust == Trust.FULL) {
      validateEpochs(this.pulser.drepExpiry(), "pulser DRep expiry");
    }
    validateTail();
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
        Map.of(),
        Map.of(),
        -1L,
        Map.of(),
        GovState.EMPTY,
        Pulser.NONE);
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
        Map.of(),
        Map.of(),
        -1L,
        Map.of(),
        GovState.EMPTY,
        Pulser.NONE);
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
        committeeResignationAnchors,
        pendingAuthorizations,
        enteredEpoch,
        proposalExpiry,
        frozenProposals,
        // The translation's pulser is complete and empty (cardano-ledger a8202cd7f3,
        // Conway/Translation.hs:69-83): the boundary into the first Conway epoch ratifies nothing.
        Pulser.NONE);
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
    return fromSnapshot(
        snapshot,
        snapshotVoteDelegation,
        committeeAuthorizations,
        currentEpoch,
        drepActivity,
        pulserProposals,
        pool -> Optional.empty());
  }

  /**
   * X36: the boundary after the snapshot ratifies by the snapshot's DRep pulser: its proposals, its
   * DRep stake distribution ({@code psDRepDistr}), its DRep expiries ({@code psDRepState}) and its
   * pool distribution ({@code psPoolDistr}), all frozen at the boundary into the snapshot's epoch,
   * the proposal deposits already in both distributions ({@code finishDRepPulser}, cardano-ledger
   * {@code a8202cd7f3} {@code Conway/Governance/DRepPulser.hs:386-414}). The snapshot does not
   * carry the pulser's accounts, pool parameters or committee state: a silent pool's default vote
   * and the committee's hot keys are taken as they stand at the snapshot point.
   *
   * @param poolRewardAccount the reward account of each pool's current registration at the snapshot
   *     point, for its default vote
   */
  static LedgerAccountingGovernanceState fromSnapshot(
      SnapshotGovStateLoader.SnapshotGovState snapshot,
      VoteDelegationState snapshotVoteDelegation,
      Map<Credential, Optional<Credential>> committeeAuthorizations,
      long currentEpoch,
      DRepActivity drepActivity,
      GovState pulserProposals,
      Function<Credential, Optional<Credential>> poolRewardAccount) {
    return fromSnapshot(
        snapshot,
        snapshotVoteDelegation,
        committeeAuthorizations,
        Map.of(),
        currentEpoch,
        drepActivity,
        pulserProposals,
        poolRewardAccount,
        null);
  }

  /**
   * As the 7-arg {@link #fromSnapshot}, additionally adopting the snapshot's completed {@code
   * RatifyState} ({@code DRComplete}, {@code null} when the snapshot carries none decodable, e.g. a
   * synthetic hand-built fixture): the first post-snapshot boundary enacts exactly its {@code
   * enacted}/{@code expired} verdict instead of re-tallying.
   *
   * @param snapshotRatify the decoded {@code RatifyState} to adopt at the first boundary, or {@code
   *     null} to re-tally the pulser as before
   * @param committeeResignationAnchors the verbatim resignation-anchor item bytes for every cold
   *     credential whose snapshot overlay entry is {@code CommitteeMemberResigned anchor} (absent
   *     key = {@code SNothing}), which the seed decoded from the same {@code VState} as {@code
   *     committeeAuthorizations}
   */
  static LedgerAccountingGovernanceState fromSnapshot(
      SnapshotGovStateLoader.SnapshotGovState snapshot,
      VoteDelegationState snapshotVoteDelegation,
      Map<Credential, Optional<Credential>> committeeAuthorizations,
      Map<Credential, byte[]> committeeResignationAnchors,
      long currentEpoch,
      DRepActivity drepActivity,
      GovState pulserProposals,
      Function<Credential, Optional<Credential>> poolRewardAccount,
      SnapshotGovStateLoader.DecodedRatifyState snapshotRatify) {
    Objects.requireNonNull(snapshot, "snapshot");
    Objects.requireNonNull(snapshotVoteDelegation, "snapshotVoteDelegation");
    Objects.requireNonNull(committeeAuthorizations, "committeeAuthorizations");
    Objects.requireNonNull(committeeResignationAnchors, "committeeResignationAnchors");
    Objects.requireNonNull(drepActivity, "drepActivity");
    Objects.requireNonNull(pulserProposals, "pulserProposals");
    Objects.requireNonNull(poolRewardAccount, "poolRewardAccount");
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
    // LED8-1: authorizations the snapshot carries for colds its committee does not seat stay
    // pending: the next UpdateCommittee that adds such a cold applies its hot key
    // (Epoch.hs:423-427).
    Map<Credential, Optional<Credential>> pending = new LinkedHashMap<>();
    committeeAuthorizations.forEach(
        (cold, hot) -> {
          if (!members.containsKey(cold)) {
            pending.put(cold, hot);
          }
        });
    return new LedgerAccountingGovernanceState(
        snapshot.govState().withDRepActivity(drepActivity),
        snapshotVoteDelegation,
        snapshot.govRelation(),
        snapshotRatify,
        true,
        // T20: elected is the snapshot committee's StrictMaybe tag (isElectedCommittee = isSJust
        // ensCommittee, cardano-ledger a8202cd7f3 Conway/Governance/Internal.hs:371, :502). An
        // elected committee with no member left used to come back unelected, so RATIFY picked the
        // no-confidence thresholds where the chain picks the normal ones.
        snapshot.committeeElected(),
        snapshot.committeeThreshold(),
        members,
        committeeResignationAnchors,
        pending,
        currentEpoch,
        snapshot.expiresAfter(),
        pulserProposals,
        new Pulser(
            snapshot.dRepExpiry(),
            snapshot.dRepDistribution(),
            LiveRatifyInputs.assemble(
                    snapshotVoteDelegation,
                    staker -> 0L,
                    snapshot.poolStakes(),
                    pulserLedger(Map.of(), account -> Optional.empty(), poolRewardAccount),
                    credential -> true,
                    NO_COMMITTEE,
                    action -> 0L,
                    0L)
                .spoStakes(),
            members));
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
          Map.of(),
          Map.of(),
          -1L,
          Map.of(),
          GovState.EMPTY,
          Pulser.NONE);
    }

    Map<Credential, Member> nextMembers = new LinkedHashMap<>(committeeMembers);
    Map<Credential, byte[]> nextAnchors = new LinkedHashMap<>(committeeResignationAnchors);
    Map<Credential, Optional<Credential>> nextPending = new LinkedHashMap<>(pendingAuthorizations);
    for (var event : events.committee()) {
      if (event instanceof CommitteeHotAuthorized authorized) {
        Credential cold = internal(authorized.cold());
        Member existing = nextMembers.get(cold);
        // Gate 2: an authorization overwrites the cold's overlay entry (GovCert.hs
        // checkAndOverwriteCommitteeMemberState), so a stored resignation anchor goes with it.
        nextAnchors.remove(cold);
        if (existing != null) {
          nextMembers.put(
              cold,
              new Member(Optional.of(internal(authorized.hot())), existing.termEpoch(), false));
          nextPending.remove(cold);
        } else if (isProposedInUpdateCommittee(nextGov, cold) || nextPending.containsKey(cold)) {
          // LED8-1: authorized ahead of the UpdateCommittee that seats this cold key (or one
          // already pending): hold the hot key pending so the seating boundary applies it
          // (Epoch.hs:423-427).
          nextPending.put(cold, Optional.of(internal(authorized.hot())));
        }
      } else if (event instanceof CommitteeColdResigned resigned) {
        Credential cold = internal(resigned.cold());
        Member existing = nextMembers.get(cold);
        // Gate 2: the resign transition writes CommitteeMemberResigned anchor over the cold's
        // overlay entry (GovCert.hs:276); an empty anchor stores no entry (SNothing at encode).
        if (resigned.anchorCbor().isPresent()) {
          nextAnchors.put(cold, resigned.anchorCbor().get().clone());
        } else {
          nextAnchors.remove(cold);
        }
        if (existing != null) {
          nextMembers.put(cold, new Member(Optional.empty(), existing.termEpoch(), true));
          nextPending.remove(cold);
        } else if (isProposedInUpdateCommittee(nextGov, cold) || nextPending.containsKey(cold)) {
          nextPending.put(cold, Optional.empty());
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
        // ZD5 / LED12-1: the one-shot snapshot verdict is consumed by the first boundary, not by a
        // transaction folded before it; dropping it here re-tallied that boundary with live inputs.
        snapshotRatify,
        true,
        committeePresent,
        committeeThreshold,
        nextMembers,
        nextAnchors,
        nextPending,
        currentEpoch,
        nextProposalExpiry,
        frozenProposals,
        // The pulser is carried forward by reference from this already-validated state, so only
        // its re-scan is skipped; the added members and proposal expiries above are still fully
        // validated by the trusted construction.
        pulser,
        Trust.TRUSTED);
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
    BoundaryPlan plan = plan(rawProtocol, enteredEpoch, ratifyTreasury);
    // Conway's order: the returns and the withdrawals land after the tick that already froze SNAP.
    plan.applyTo(ledger);
    return complete(plan, ledger, install);
  }

  /**
   * What RATIFY decided at the boundary into {@code enteredEpoch}, before any ledger effect: the
   * outcome, the whole removal set whose deposits return, and the enacted treasury withdrawals in
   * enactment order. Reads only this state's frozen pulser inputs, never a {@link LedgerState}, so
   * a Dijkstra boundary can hand it to the tick (M8: Dijkstra's EPOCH applies the withdrawals and
   * returns the deposits before SNAP, {@code Dijkstra/Rules/Epoch.hs:176-177,191-214}).
   *
   * @param skipped {@code true} when this state has no supplemental governance: nothing is ratified
   *     and the other fields are empty
   */
  record BoundaryPlan(
      boolean skipped,
      byte[] rawProtocol,
      long enteredEpoch,
      RatifyLoop.Outcome outcome,
      java.util.LinkedHashSet<GovActionId> removed,
      List<Governance.GovAction.TreasuryWithdrawals> withdrawals) {

    /** The deposits to return: every enacted, expired or enactment-removed action. */
    java.util.Collection<GovActionId> removedIds() {
      return removed;
    }

    /**
     * The enacted withdrawals summed per reward-account credential (network id stripped, {@code
     * Enact.hs:97-103}), in enactment order: the form {@code LedgerState.tickEpoch} takes.
     */
    Map<Credential, Long> withdrawalsByCredential() {
      Map<Credential, Long> sums = new LinkedHashMap<>();
      for (Governance.GovAction.TreasuryWithdrawals w : withdrawals) {
        // fail closed: a wrapped sum would credit the wrong amount
        LedgerState.mergeEnactedWithdrawals(sums, w.rewardAccounts(), w.coins());
      }
      return sums;
    }

    /** Conway's order: return the deposits and pay the withdrawals on a ledger already ticked. */
    void applyTo(LedgerState ledger) {
      if (skipped) {
        return;
      }
      ledger.returnEnactedProposalDeposits(removed);
      // BEAN-AR-20260818-26: an enacted TreasuryWithdrawals actually moves ADA. HC42: through the
      // one EPOCH rule the Dijkstra order also takes (Conway/Rules/Epoch.hs:213-246), over the
      // per-credential union of every action enacted at this boundary (ensWithdrawals).
      ledger.applyEnactedWithdrawals(withdrawalsByCredential());
    }
  }

  /** RATIFY at the boundary into {@code enteredEpoch}; see {@link BoundaryPlan}. */
  BoundaryPlan plan(byte[] rawProtocol, long enteredEpoch, long ratifyTreasury) {
    Objects.requireNonNull(rawProtocol, "rawProtocol");
    if (!supplementalAvailable) {
      return new BoundaryPlan(
          true, rawProtocol, enteredEpoch, null, new java.util.LinkedHashSet<>(), List.of());
    }
    if (enteredEpoch < 0) {
      throw new IllegalArgumentException("enteredEpoch must be non-negative");
    }
    if (ratifyTreasury < 0) {
      throw new IllegalArgumentException("ratifyTreasury must be non-negative");
    }
    // LED12-1: a snapshot-seeded state adopts the completed RatifyState the snapshot carries
    // (DRComplete) at its first boundary instead of re-tallying: the chain already ran RATIFY at
    // the boundary into the snapshot's epoch, and re-running it against the snapshot point's live
    // VState committee authorizations and PState pool reward accounts can flip its verdict.
    RatifyLoop.Outcome outcome;
    if (snapshotRatify != null) {
      outcome =
          new RatifyLoop.Outcome(
              snapshotRatify.curPParams(),
              snapshotRatify.prevGovActionIds(),
              snapshotRatify.enacted(),
              snapshotRatify.expired());
    } else {
      Inputs inputs = pulserInputs(rawProtocol, enteredEpoch - 1, ratifyTreasury);
      // T5: RATIFY tallies the proposals and votes frozen at the last boundary (upstream's pulser,
      // dpProposals, cardano-ledger a8202cd7f3 Conway/Governance.hs:510), and its verdict is then
      // applied to the live proposals below (Conway/Rules/Epoch.hs:300-319, the note above
      // proposalsApplyEnactment). This used to tally the live proposals, so an action tabled and
      // voted during the epoch just completed, or a vote cast during it, counted one boundary
      // early.
      outcome =
          GovernanceEnactment.enactForEpoch(
              frozenProposals, rawProtocol, relation, enteredEpoch, inputs);
    }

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
    List<Governance.GovAction.TreasuryWithdrawals> withdrawals = new ArrayList<>();
    // BEAN-AR-20260818-26: an enacted TreasuryWithdrawals actually moves ADA. Resolved HERE,
    // before the proposals are removed, because this is the last point at which the enacted ids
    // can still be resolved back to their actions.
    for (GovActionId id : outcome.enactedIds()) {
      // LED12-1: an adopted snapshot verdict resolves even when a test populates govState with the
      // snapshot's ratified set while frozenProposals holds the pulser's subset.
      Optional<Governance.ProposalProcedure> proposal =
          frozenProposals.proposal(id).or(() -> govState.proposal(id));
      if (proposal.isPresent()
          && proposal.orElseThrow().action()
              instanceof Governance.GovAction.TreasuryWithdrawals w) {
        withdrawals.add(w);
      }
    }
    return new BoundaryPlan(false, rawProtocol, enteredEpoch, outcome, removed, withdrawals);
  }

  /**
   * Evolve the state across the boundary {@code plan} decided. The ledger must already carry the
   * plan's deposit returns and withdrawals ({@link BoundaryPlan#applyTo}, or a Dijkstra tick that
   * took them): the pulser frozen here reads the ledger as the boundary leaves it.
   */
  Boundary complete(BoundaryPlan plan, LedgerState ledger, boolean install) {
    Objects.requireNonNull(ledger, "ledger");
    if (plan.skipped()) {
      return new Boundary(this, plan.rawProtocol(), List.of(), List.of());
    }
    byte[] rawProtocol = plan.rawProtocol();
    long enteredEpoch = plan.enteredEpoch();
    RatifyLoop.Outcome outcome = plan.outcome();
    java.util.LinkedHashSet<GovActionId> removed = plan.removed();
    GovState nextGov = govState.removeProposals(removed);
    // #6379 (W51A): Dijkstra POOLREAP drops the retiring pools' stake-pool votes from every
    // proposal (gasStakePoolVotes without the retiring ids). The ledger's tick this boundary ran
    // recorded the pools it reaped in lastReapedPoolIds; a pool reaped under the Conway rule
    // records nothing, matching upstream's Dijkstra-only PoolReap instance.
    if (ledger.leiosPrototype().atLeast(com.zw3rk.bean.ledger.conway.LeiosPrototype.W51A)) {
      java.util.Set<String> reaped = ledger.lastReapedPoolIds();
      if (!reaped.isEmpty()) {
        java.util.List<byte[]> reapedIds = new java.util.ArrayList<>(reaped.size());
        for (String hex : reaped) {
          reapedIds.add(java.util.HexFormat.of().parseHex(hex));
        }
        nextGov = nextGov.withoutStakePoolVotes(reapedIds);
      }
    }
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
    if (install) {
      // The ledger's certificate index must move delegators under the enacted version too.
      // Otherwise unregistering an old DRep can clear an account that already moved away.
      byte[] enactedProtocol = Objects.requireNonNull(outcome.pparams(), "candidate protocol");
      ledger.setDRepDelegationProtocolMajor(
          Math.toIntExact(protocolMajorOf(enactedProtocol)), nextDelegation.registeredDReps());
    }

    CommitteeEvolution committee = evolveCommittee(outcome.enactedIds());
    // LED8-1 / ZD37: no pending authorization outlives a boundary. One whose cold this boundary
    // seated is consumed (its hot key, or resignation, now lives in the member); one whose cold it
    // did not seat is dropped, even if an UpdateCommittee proposing it is still tabled. Upstream
    // intersects the VState committee state with the members of the committee as enacted, at every
    // boundary: `vsCommitteeStateL %~ updateCommitteeState (govState1 ^. cgsCommitteeL)` with
    // `updateCommitteeState c (CommitteeState creds) = CommitteeState $ Map.intersection creds
    // members` (Conway/Rules/Epoch.hs:341-348, :423-427 at 9df9f98c). A postponed UpdateCommittee
    // therefore seats its member with no hot key, and the member authorizes again.
    Map<Credential, Optional<Credential>> nextPending = Map.of();
    // Gate 2: the boundary intersects the VState committee state with the seated members
    // (updateCommitteeState, Conway/Rules/Epoch.hs:341-348) — the resignation anchors ride the
    // overlay, so only seated colds keep theirs.
    Map<Credential, byte[]> nextAnchors = new LinkedHashMap<>();
    committee
        .members()
        .keySet()
        .forEach(
            cold -> {
              byte[] anchor = committeeResignationAnchors.get(cold);
              if (anchor != null) {
                nextAnchors.put(cold, anchor);
              }
            });
    LedgerAccountingGovernanceState next =
        new LedgerAccountingGovernanceState(
            nextGov,
            nextDelegation,
            outcome.enacted(),
            // LED12-1: the one-shot is consumed — subsequent boundaries tally the fresh pulser.
            null,
            true,
            committee.present(),
            committee.threshold(),
            committee.members(),
            nextAnchors,
            nextPending,
            enteredEpoch,
            nextProposalExpiry,
            // T5: the set the next boundary ratifies is the live one this boundary leaves, frozen
            // here as the pulser created at the end of the boundary freezes it (Epoch.hs:376).
            nextGov,
            // X36: and with it everything else that pulser reads, from the state this boundary
            // leaves: after its deposit returns, withdrawals, delegation migration and committee
            // change (setFreshDRepPulsingState runs on epochState2, Epoch.hs:371-376).
            freeze(ledger, nextGov, nextDelegation, committee.members()));
    // Every action removed at this boundary (enacted, expired, and the siblings and descendants
    // they take down), the set whose deposits return: what Koios/db-sync call "dropped".
    return new Boundary(
        next, outcome.pparams(), outcome.enactedIds(), outcome.expiredIds(), List.copyOf(removed));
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

  /**
   * DEBUG-EPOCHSTATE gate 2: the verbatim resignation-anchor item bytes by resigned cold
   * credential (absent key = {@code SNothing}). The encoder fuses these with {@link #committee()}
   * to emit {@code CommitteeMemberResigned anchor}.
   */
  Map<Credential, byte[]> committeeResignationAnchors() {
    return committeeResignationAnchors;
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
    // LED8-1: while no authorization pends, the checkpoint keeps the exact 15-element
    // FORMAT_VERSION = 4 array, byte-identical to every pre-existing encoding. Otherwise a 16th
    // element carries the pending authorizations. LED12-1: while no snapshot verdict is held, the
    // same holds; otherwise a 17th element carries it (with the 16th always present so the
    // positions stay fixed). Gate 2: while no resignation anchor is held, all of that is
    // unchanged; otherwise an 18th element carries them (with the 16th always present and the
    // 17th a null when no snapshot verdict is held, so the positions stay fixed).
    boolean anchors = !committeeResignationAnchors.isEmpty();
    writer
        .writeArrayHeader(
            snapshotRatify != null
                ? anchors ? TOP_ARITY + 3 : TOP_ARITY + 2
                : anchors
                    ? TOP_ARITY + 3
                    : pendingAuthorizations.isEmpty() ? TOP_ARITY : TOP_ARITY + 1)
        .writeText(MAGIC)
        .writeUInt(FORMAT_VERSION)
        .writeBool(supplementalAvailable)
        .writeBytes(GovStateCheckpointCodec.encode(govState, voteDelegation));
    writeRelation(writer, relation);
    writer.writeInt(currentEpoch).writeBool(committeePresent);
    writeRatio(writer, committeeThreshold);
    writeMembers(writer, committeeMembers);
    writeCredentialEpochs(writer, pulser.drepExpiry());
    writeActionEpochs(writer, proposalExpiry);
    writeOptionalDistribution(writer, pulser.drepDistribution());
    writer.writeBytes(GovStateCheckpointCodec.encode(frozenProposals, VoteDelegationState.EMPTY));
    writeOptionalPools(writer, pulser.pools());
    writeMembers(writer, pulser.committee());
    if (!pendingAuthorizations.isEmpty() || snapshotRatify != null || anchors) {
      writePendingAuthorizations(writer, pendingAuthorizations);
    }
    if (snapshotRatify != null) {
      writeSnapshotRatify(writer, snapshotRatify);
    } else if (anchors) {
      writer.writeNull();
    }
    if (anchors) {
      writeResignationAnchors(writer, committeeResignationAnchors);
    }
    return writer.toByteArray();
  }

  /**
   * LED12-1: the adopted snapshot verdict: {@code [curPParams, treasury, prevGovActionIds, enacted,
   * expired, delayed]}.
   */
  private static void writeSnapshotRatify(
      CborWriter writer, SnapshotGovStateLoader.DecodedRatifyState ratify) {
    writer.writeArrayHeader(6);
    writer.writeBytes(ratify.curPParams());
    writer.writeUInt(ratify.treasury());
    writeRelation(writer, ratify.prevGovActionIds());
    List<GovActionId> enacted = new ArrayList<>(ratify.enacted());
    enacted.sort(ACTION_ORDER);
    writer.writeArrayHeader(enacted.size());
    for (GovActionId id : enacted) {
      writeAction(writer, id);
    }
    List<GovActionId> expired = new ArrayList<>(ratify.expired());
    expired.sort(ACTION_ORDER);
    writer.writeArrayHeader(expired.size());
    for (GovActionId id : expired) {
      writeAction(writer, id);
    }
    writer.writeBool(ratify.delayed());
  }

  /** LED12-1: read back {@link #writeSnapshotRatify}. */
  private static SnapshotGovStateLoader.DecodedRatifyState readSnapshotRatify(CborReader reader) {
    requireArray(reader, 6, "snapshot ratify state");
    byte[] curPParams = readBytes(reader);
    long treasury = reader.readUInt();
    GovRelation relation = readRelation(reader);
    long enactedCount = requireDefiniteArray(reader, "snapshot enacted actions");
    List<GovActionId> enacted = new ArrayList<>(capacity(enactedCount));
    for (long index = 0; index < enactedCount; index++) {
      enacted.add(readAction(reader));
    }
    long expiredCount = requireDefiniteArray(reader, "snapshot expired actions");
    List<GovActionId> expired = new ArrayList<>(capacity(expiredCount));
    for (long index = 0; index < expiredCount; index++) {
      expired.add(readAction(reader));
    }
    boolean delayed = reader.readBool();
    return new SnapshotGovStateLoader.DecodedRatifyState(
        curPParams, treasury, relation, enacted, expired, delayed);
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
    if (version == 3L) {
      // X36: written by a fold that froze only the proposals and votes at each boundary and read
      // the DRep stake, the DRep expiries, the pools' default votes and the committee's hot keys
      // live at the next. What the pulser froze cannot be rebuilt from the live state, which has
      // the epoch's changes mixed in, and the fold behind it may already have decided a boundary
      // from them.
      throw new IllegalStateException(
          "accounting governance checkpoint format 3 is not resumed from: it holds the proposals"
              + " frozen at its last boundary but not the DRep stake, the DRep expiries, the pool"
              + " default votes and the committee hot keys frozen with them, which the next"
              + " boundary ratifies by; a refold follows: seed the provider again from a ledger"
              + " snapshot or from genesis and fold the blocks since");
    }
    if (version != FORMAT_VERSION) {
      throw new IllegalStateException("unsupported accounting governance version: " + version);
    }
    // LED8-1: arity 15 carries no pending authorizations (every pre-existing checkpoint);
    // arity 16 appends them as the 16th element. LED12-1: arity 17 appends the adopted snapshot
    // verdict as the 17th element (with the 16th always present). Gate 2: arity 18 appends the
    // resignation anchors as the 18th element (with the 16th always present and the 17th a null
    // when no snapshot verdict is held).
    if (arity != TOP_ARITY
        && arity != TOP_ARITY + 1
        && arity != TOP_ARITY + 2
        && arity != TOP_ARITY + 3) {
      throw new IllegalStateException(
          "accounting governance state expected "
              + TOP_ARITY
              + ", "
              + (TOP_ARITY + 1)
              + ", "
              + (TOP_ARITY + 2)
              + " or "
              + (TOP_ARITY + 3)
              + " items, got "
              + arity);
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
    List<SpoStake> pools = readOptionalPools(reader);
    Map<Credential, Member> pulserCommittee = readMembers(reader);
    Map<Credential, Optional<Credential>> pending =
        arity >= TOP_ARITY + 1 ? readPendingAuthorizations(reader) : Map.of();
    // Gate 2: at arity 18 the 17th element is either the snapshot verdict or the null the
    // encoder writes when no verdict is held (major type 7); anything else was never written.
    SnapshotGovStateLoader.DecodedRatifyState ratify;
    if (arity == TOP_ARITY + 2 || (arity == TOP_ARITY + 3 && reader.peekMajorType() != 7)) {
      ratify = readSnapshotRatify(reader);
    } else {
      if (arity == TOP_ARITY + 3) {
        reader.readNull();
      }
      ratify = null;
    }
    Map<Credential, byte[]> anchors =
        arity == TOP_ARITY + 3 ? readResignationAnchors(reader) : Map.of();
    requireConsumed(reader);
    LedgerAccountingGovernanceState decoded =
        new LedgerAccountingGovernanceState(
            checkpoint.gov(),
            checkpoint.voteDelegation(),
            relation,
            ratify,
            available,
            committeePresent,
            threshold,
            members,
            anchors,
            pending,
            currentEpoch,
            proposalExpiry,
            frozen,
            new Pulser(pulserDrepExpiry, distribution, pools, pulserCommittee));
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
   * The RATIFY inputs of the boundary whose completed epoch is {@code ratifyEpoch}: the pulser the
   * boundary before it froze ({@link #pulser}), as the node's monitor hands its frozen {@code
   * Inputs} to {@link GovernanceEnactment#enactForEpoch}. The DRep expiries are judged at {@code
   * ratifyEpoch}, the epoch the pulser was frozen entering ({@code reCurrentEpoch =
   * dpCurrentEpoch}, cardano-ledger {@code a8202cd7f3} {@code Conway/Governance/DRepPulser.hs:404};
   * {@code Conway/Rules/Ratify.hs:264-267}), and so are the committee's terms ({@code :143-151}).
   *
   * @throws IllegalStateException when the pulser froze no stake and has proposals to decide
   */
  private Inputs pulserInputs(byte[] rawProtocol, long ratifyEpoch, long treasury) {
    ensureProposalExpiries();
    CommitteeState committee =
        committeeState(pulser.committee(), ratifyEpoch, committeeMinSize(rawProtocol));
    if (!pulser.holdsStake()) {
      if (frozenProposals.tabledCount() != 0) {
        throw new IllegalStateException("cannot enact without the exact epoch stake distribution");
      }
      return new Inputs(
          new DRepStakeDistribution(Map.of()),
          credential -> true,
          List.of(),
          0L,
          committee,
          action -> proposalExpiry.get(action),
          treasury);
    }
    DRepActivity expiries = DRepActivity.of(pulser.drepExpiry(), 0L);
    long totalActiveStake = 0L;
    for (SpoStake pool : pulser.pools()) {
      totalActiveStake = Math.addExact(totalActiveStake, pool.stake());
    }
    // GOV36-1: frozen per-pool stakes include the proposal deposits merged at freeze, so the
    // base pool total is the recomputed sum minus the frozen deposits (frozenProposals is the
    // gov the pulser froze beside: exactly what freeze() merged).
    long proposalDepositsSum = 0L;
    for (long deposit : proposalDeposits(frozenProposals).values()) {
      proposalDepositsSum = Math.addExact(proposalDepositsSum, deposit);
    }
    totalActiveStake = totalSpoStakeWithMinimumBase(totalActiveStake, proposalDepositsSum);
    return new Inputs(
        pulser.drepDistribution(),
        credential -> expiries.expiredAt(credential, ratifyEpoch),
        pulser.pools(),
        totalActiveStake,
        committee,
        action -> proposalExpiry.get(action),
        treasury);
  }

  /**
   * X36: the pulser a boundary leaves for the next, taken from the state it leaves, as upstream's
   * {@code setFreshDRepPulsingState} takes it (cardano-ledger {@code a8202cd7f3} {@code
   * Conway/Governance.hs:469-514}, from {@code Conway/Rules/Epoch.hs:376}): {@code gov}'s DRep
   * expiries ({@code dpDRepState = vsDReps}), the committee's hot keys and resignations ({@code
   * dpCommitteeState}), and the DRep and pool stake with each pool's default vote.
   *
   * <p>X22: the stake is assembled by the node's own code, the call its RATIFY monitor makes when
   * it freezes a boundary ({@link LiveRatifyInputs#assemble(VoteDelegationState,
   * java.util.function.ToLongFunction, Map, LiveRatifyInputs.PulserLedger,
   * java.util.function.Predicate, CommitteeState, java.util.function.ToLongFunction, long)}): an
   * account's stake is its UTxO stake plus its reward balance ({@code dpInstantStake} and the
   * account balance, {@code Conway/Governance/DRepPulser.hs:209-217, :228-232}), the pools are the
   * mark the boundary took ({@code dpStakePoolDistr}, {@code Epoch.hs:297}), and the deposits of
   * {@code gov}'s proposals ({@code dpProposalDeposits}, {@code Governance.hs:511}) are stake of
   * the return account's DRep and pool ({@code DRepPulser.hs:215-227}). The projection used to
   * build its inputs with an overload that counts no deposit, from the set snapshot at the boundary
   * that decides.
   *
   * <p>No stake is frozen when {@code ledger} holds no pool distribution for the next epoch or this
   * one; a boundary that then has proposals to decide refuses ({@link #pulserInputs}).
   */
  private static Pulser freeze(
      LedgerState ledger,
      GovState gov,
      VoteDelegationState delegation,
      Map<Credential, Member> committee) {
    long current = ledger.currentEpoch();
    Optional<PoolDistribution> mark = ledger.poolDistributionForEpoch(current + 1);
    Optional<PoolDistribution> distribution =
        mark.isPresent() ? mark : ledger.poolDistributionForEpoch(current);
    Map<Credential, Long> expiries = gov.drepActivity().expiries();
    if (distribution.isEmpty()) {
      return new Pulser(expiries, null, null, committee);
    }
    Map<Credential, Long> poolStakes = new LinkedHashMap<>();
    distribution
        .orElseThrow()
        .pools()
        .forEach(pool -> poolStakes.put(Credential.keyHash(pool.poolId()), pool.totalStake()));
    Inputs assembled =
        LiveRatifyInputs.assemble(
            delegation,
            staker -> Math.addExact(ledger.utxoStakeOf(staker), ledger.rewardBalanceOf(staker)),
            poolStakes,
            pulserLedger(
                proposalDeposits(gov),
                account ->
                    ledger.delegatedPool(account).map(hex -> Credential.keyHash(HEX.parseHex(hex))),
                pool ->
                    ledger
                        .currentPoolParametersOf(HEX.formatHex(pool.hash()))
                        .map(PoolParameters::rewardAccount)),
            credential -> true,
            NO_COMMITTEE,
            action -> 0L,
            0L);
    return new Pulser(expiries, assembled.dRepDistribution(), assembled.spoStakes(), committee);
  }

  /** The committee {@link #freeze} hands the assembly, which reads only the stake. */
  private static final CommitteeState NO_COMMITTEE =
      new CommitteeState(List.of(), Ratio.ZERO, false, false);

  /**
   * The ledger as the DRep pulser reads it beside the stake ({@link LiveRatifyInputs.PulserLedger};
   * the node's is {@code GovernanceBoot.pulserLedger} over the same {@link LedgerState} methods
   * {@link #freeze} passes).
   *
   * @param deposits the deposits the pulser counts, per return credential
   * @param stakePoolOf the pool an account delegates its stake to
   * @param rewardAccountOf the reward account of a pool's current registration
   */
  private static LiveRatifyInputs.PulserLedger pulserLedger(
      Map<Credential, Long> deposits,
      Function<Credential, Optional<Credential>> stakePoolOf,
      Function<Credential, Optional<Credential>> rewardAccountOf) {
    Map<Credential, Long> frozenDeposits = Map.copyOf(deposits);
    return new LiveRatifyInputs.PulserLedger() {
      @Override
      public Map<Credential, Long> proposalDeposits() {
        return frozenDeposits;
      }

      @Override
      public Optional<Credential> stakePoolOf(Credential account) {
        return stakePoolOf.apply(account);
      }

      @Override
      public Optional<Credential> rewardAccountOf(Credential pool) {
        return rewardAccountOf.apply(pool);
      }
    };
  }

  /**
   * GOV36-1: the SPO total over deposit-inclusive pool stakes. The base pool total carries the
   * snapshot minimum of 1 lovelace ({@link
   * com.zw3rk.bean.ledger.conway.StakeSnapshots#totalActiveStake}): base 0 with D &gt; 0 of
   * deposits ratifies over D + 1, not D. Package-visible for the unit test.
   */
  static long totalSpoStakeWithMinimumBase(long mergedPoolTotal, long proposalDepositsSum) {
    if (mergedPoolTotal - proposalDepositsSum == 0L && proposalDepositsSum > 0L) {
      return Math.addExact(mergedPoolTotal, 1L);
    }
    return mergedPoolTotal;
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
   * The ratios {@link #actionTally} shows: the live state at {@code epoch}, over the set snapshot's
   * stake and without proposal deposits. A view, not a decision: a boundary ratifies by the pulser
   * the boundary before it froze ({@link #pulserInputs}).
   */
  private Optional<Inputs> inputs(
      LedgerState ledger, byte[] rawProtocol, long epoch, long treasury) {
    // BEAN-AR2-20260818-10: `epoch` is the epoch being ENTERED, and it serves two different jobs
    // here. The stake snapshot is keyed by the entering epoch and stays as-is. The RATIFY rules
    // below — committee term and DRep expiry — are upstream `reCurrentEpoch` comparisons, and
    // `reCurrentEpoch` is the epoch that just COMPLETED (the pulser is created at the boundary into
    // eNo and consumed one boundary later; Conway/Rules/Epoch.hs:372, DRepPulser.hs:404). Mixing
    // the two is what made bean expire governance state one boundary early.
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
    CommitteeState committee =
        committeeState(committeeMembers, ratifyEpoch, committeeMinSize(rawProtocol));
    ensureProposalExpiries();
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

  /**
   * Whether a committee member's term still runs in {@code epoch}: {@code epoch <= termEpoch}
   * with both read as the {@code EpochNo} {@code Word64}s they are upstream, so a term at or above
   * 2^63 (a negative {@code long} here) still counts instead of silently never counting.
   */
  static boolean termRunning(long epoch, long termEpoch) {
    return Long.compareUnsigned(epoch, termEpoch) <= 0;
  }

  CommitteeState committeeState(Map<Credential, Member> seats, long epoch, long minimumSize) {
    List<CommitteeMember> members = new ArrayList<>(seats.size());
    long active = 0L;
    // L5: the seats are an immutable hash map (Map.copyOf), whose iteration order differs from one
    // JVM run to the next. They are listed in the ledger's Map Credential order (a script before a
    // key hash, then the hash bytes), so the committee a RATIFY tally sees is the same list on
    // every
    // run and on every insertion order.
    for (Member member :
        seats.entrySet().stream()
            .sorted(Map.Entry.comparingByKey(Credential.LEDGER_ORDER))
            .map(Map.Entry::getValue)
            .toList()) {
      boolean counts =
          committeePresent
              && !member.resigned()
              && member.hot().isPresent()
              && termRunning(epoch, member.termEpoch());
      if (counts) {
        active++;
      }
      members.add(new CommitteeMember(member.hot(), counts));
    }
    // P32: the minimum is a Word16 compared as a natural number (cardano-ledger a8202cd7f3
    // Conway/PParams.hs:696, Conway/Governance/Internal.hs:466-471). minimumSize holds the raw 64
    // bits of the array's uint, so one at or above 2^63 is negative here and a signed >= found
    // every committee healthy. Unsigned, it is met by no member count, as RatifyLoop compares it.
    return new CommitteeState(
        List.copyOf(members),
        committeeThreshold,
        committeePresent,
        committeePresent && Long.compareUnsigned(active, minimumSize) >= 0);
  }

  private CommitteeEvolution evolveCommittee(List<GovActionId> enacted) {
    boolean present = committeePresent;
    Ratio threshold = committeeThreshold;
    Map<Credential, Member> members = new LinkedHashMap<>(committeeMembers);
    for (GovActionId id : enacted) {
      // LED12-1: resolve an adopted snapshot verdict against the live proposals too.
      GovAction action =
          frozenProposals.proposal(id).or(() -> govState.proposal(id)).orElseThrow().action();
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
          if (seated == null) {
            // LED8-1: a cold seated now applies the authorization that pended for it (a hot key
            // or a pre-seating resignation), instead of starting unauthorized (Epoch.hs:423-427).
            Optional<Credential> pendingHot = pendingAuthorizations.get(added.coldCredential());
            members.put(
                added.coldCredential(),
                pendingHot == null
                    ? new Member(Optional.empty(), added.epoch(), false)
                    : new Member(pendingHot, added.epoch(), pendingHot.isEmpty()));
          } else {
            members.put(
                added.coldCredential(), new Member(seated.hot(), added.epoch(), seated.resigned()));
          }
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

  private void ensureProposalExpiries() {
    for (GovActionId id : govState.tabledProposals().keySet()) {
      if (!proposalExpiry.containsKey(id)) {
        throw new IllegalStateException("missing expiry for tabled governance action " + id);
      }
    }
  }

  /**
   * The head of the construction checks, in the same order: everything up to the pulser DRep
   * expiry scan.
   */
  private void validateHead() {
    if (currentEpoch < -1) {
      throw new IllegalArgumentException("currentEpoch must be -1 or non-negative");
    }
    if (committeeThreshold.numerator().signum() < 0
        || committeeThreshold.compareTo(Ratio.ONE) > 0) {
      throw new IllegalArgumentException("committee threshold must be within [0,1]");
    }
    validateMembers(committeeMembers);
    validateMembers(pulser.committee());
  }

  /** The tail of the construction checks, in the same order: the proposal expiries and below. */
  private void validateTail() {
    validateEpochs(proposalExpiry, "proposal expiry");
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
            || !pulser.equals(Pulser.NONE)
            || !proposalExpiry.isEmpty()) {
          throw new IllegalArgumentException(
              "pending Conway genesis state may carry only its constitutional committee");
        }
      } else if (currentEpoch != -1
          || !committeeThreshold.equals(Ratio.ZERO)
          || !committeeMembers.isEmpty()
          || !pulser.equals(Pulser.NONE)
          || !proposalExpiry.isEmpty()) {
        throw new IllegalArgumentException(
            "unavailable supplemental state must not carry supplemental values");
      }
    }
  }

  private boolean genesisPending() {
    return !supplementalAvailable && committeePresent;
  }

  private static void validateMembers(Map<Credential, Member> members) {
    members.forEach(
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

  /**
   * {@code committeeMinSize}, index 24: the raw 64 bits of the uint, past 2^63 negative. Compare it
   * unsigned ({@link #committeeState}).
   */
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

  /**
   * LED8-1: whether any still-tabled {@code UpdateCommittee} proposal of {@code gov} seats {@code
   * cold}. Only such a cold can still be seated, so only its authorization is held pending.
   */
  private static boolean isProposedInUpdateCommittee(GovState gov, Credential cold) {
    for (Governance.ProposalProcedure proposal : gov.tabledProposals().values()) {
      if (proposal.action() instanceof GovAction.UpdateCommittee update) {
        for (Governance.CommitteeMember added : update.added()) {
          if (added.coldCredential().equals(cold)) {
            return true;
          }
        }
      }
    }
    return false;
  }

  /** LED8-1: pending authorizations in credential order: {@code [[cold, [hot?]]*]}. */
  private static void writePendingAuthorizations(
      CborWriter writer, Map<Credential, Optional<Credential>> pending) {
    List<Credential> colds = new ArrayList<>(pending.keySet());
    colds.sort(CREDENTIAL_ORDER);
    writer.writeArrayHeader(colds.size());
    for (Credential cold : colds) {
      writer.writeArrayHeader(2);
      writeCredential(writer, cold);
      writeOptionalCredential(writer, pending.get(cold));
    }
  }

  /** LED8-1: read back {@link #writePendingAuthorizations}. */
  private static Map<Credential, Optional<Credential>> readPendingAuthorizations(
      CborReader reader) {
    long count = requireDefiniteArray(reader, "pending committee authorizations");
    Map<Credential, Optional<Credential>> pending = new HashMap<>(capacity(count));
    for (long index = 0; index < count; index++) {
      requireArray(reader, 2, "pending committee authorization");
      Credential cold = readCredential(reader);
      Optional<Credential> hot = readOptionalCredential(reader);
      if (pending.putIfAbsent(cold, hot) != null) {
        throw new IllegalStateException("duplicate pending committee authorization");
      }
    }
    return pending;
  }

  /** Gate 2: resignation anchors in credential order: {@code [[cold, anchorBytes]*]}. */
  private static void writeResignationAnchors(CborWriter writer, Map<Credential, byte[]> anchors) {
    List<Credential> colds = new ArrayList<>(anchors.keySet());
    colds.sort(CREDENTIAL_ORDER);
    writer.writeArrayHeader(colds.size());
    for (Credential cold : colds) {
      writer.writeArrayHeader(2);
      writeCredential(writer, cold);
      writer.writeBytes(anchors.get(cold));
    }
  }

  /** Gate 2: read back {@link #writeResignationAnchors}. */
  private static Map<Credential, byte[]> readResignationAnchors(CborReader reader) {
    long count = requireDefiniteArray(reader, "committee resignation anchors");
    Map<Credential, byte[]> anchors = new HashMap<>(capacity(count));
    for (long index = 0; index < count; index++) {
      requireArray(reader, 2, "committee resignation anchor");
      Credential cold = readCredential(reader);
      if (anchors.putIfAbsent(cold, readBytes(reader)) != null) {
        throw new IllegalStateException("duplicate committee resignation anchor");
      }
    }
    return anchors;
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

  /**
   * {@code [] / [[ [pool key hash, stake, default vote], ... ]]}, the pools in key-hash order; the
   * default vote is 0 for No, 1 for Abstain, 2 for No confidence.
   */
  private static void writeOptionalPools(CborWriter writer, List<SpoStake> pools) {
    writer.writeArrayHeader(pools == null ? 0 : 1);
    if (pools == null) {
      return;
    }
    List<SpoStake> sorted = new ArrayList<>(pools);
    sorted.sort(Comparator.comparing(pool -> pool.poolId().hash(), UNSIGNED_BYTES));
    writer.writeArrayHeader(sorted.size());
    for (SpoStake pool : sorted) {
      if (pool.poolId().isScript()) {
        throw new IllegalStateException("a stake pool is identified by a key hash");
      }
      writer
          .writeArrayHeader(3)
          .writeBytes(pool.poolId().hash())
          .writeUInt(pool.stake())
          .writeUInt(defaultVoteTag(pool.defaultVote()));
    }
  }

  private static List<SpoStake> readOptionalPools(CborReader reader) {
    long present = reader.readArrayHeader();
    if (present == 0) {
      return null;
    }
    if (present != 1) {
      throw new IllegalStateException("optional frozen pools expected zero or one item");
    }
    long count = requireDefiniteArray(reader, "frozen pools");
    List<SpoStake> pools = new ArrayList<>(Math.toIntExact(Math.min(count, 1L << 16)));
    for (long index = 0; index < count; index++) {
      requireArray(reader, 3, "frozen pool");
      Credential pool = Credential.keyHash(readBytes(reader));
      long stake = reader.readUInt();
      if (stake < 0) {
        throw new IllegalStateException("frozen pool stake exceeds signed coin");
      }
      pools.add(new SpoStake(pool, stake, defaultVoteOfTag(reader.readUInt())));
    }
    return pools;
  }

  private static int defaultVoteTag(VoteTally.DefaultVote vote) {
    return switch (vote) {
      case NO -> 0;
      case ABSTAIN -> 1;
      case NO_CONFIDENCE -> 2;
    };
  }

  private static VoteTally.DefaultVote defaultVoteOfTag(long tag) {
    if (tag == 0L) {
      return VoteTally.DefaultVote.NO;
    }
    if (tag == 1L) {
      return VoteTally.DefaultVote.ABSTAIN;
    }
    if (tag == 2L) {
      return VoteTally.DefaultVote.NO_CONFIDENCE;
    }
    throw new IllegalStateException("unsupported pool default vote " + tag);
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
    return (int) Math.max(16L, Math.min(count, 32_768L) * 2L); // ZD136: never size from the wire
  }

  private static void requireConsumed(CborReader reader) {
    if (reader.hasRemaining()) {
      throw new IllegalStateException("accounting governance checkpoint has trailing bytes");
    }
  }

  record Member(Optional<Credential> hot, long termEpoch, boolean resigned) {
    Member {
      hot = hot == null ? Optional.empty() : hot;
    }
  }

  /**
   * X36: what a DRep pulser froze beside its proposals ({@link #pulser}).
   *
   * @param drepExpiry each registered DRep's expiry ({@code dpDRepState})
   * @param drepDistribution the DRep stake distribution, the deposits included; {@code null} when
   *     no stake was frozen
   * @param pools each pool of the distribution with its stake, the deposits included, and its
   *     default vote; {@code null} exactly when {@code drepDistribution} is
   * @param committee the committee with the hot keys and resignations of the freeze ({@code
   *     dpCommitteeState} over {@code ensCommittee})
   */
  private record Pulser(
      Map<Credential, Long> drepExpiry,
      DRepStakeDistribution drepDistribution,
      List<SpoStake> pools,
      Map<Credential, Member> committee) {

    /** Nothing frozen: the state before the Conway entry, or one without supplemental values. */
    static final Pulser NONE = new Pulser(Map.of(), null, null, Map.of());

    private Pulser {
      drepExpiry = Map.copyOf(drepExpiry);
      pools = pools == null ? null : List.copyOf(pools);
      committee = Map.copyOf(committee);
      if ((drepDistribution == null) != (pools == null)) {
        throw new IllegalArgumentException(
            "a pulser freezes its DRep and its pool stake together or neither");
      }
      if (pools != null) {
        Set<Credential> seen = new LinkedHashSet<>();
        for (SpoStake pool : pools) {
          Objects.requireNonNull(pool.defaultVote(), "pool default vote");
          if (pool.stake() < 0 || !seen.add(pool.poolId())) {
            throw new IllegalArgumentException("invalid or duplicate frozen pool " + pool.poolId());
          }
        }
      }
    }

    boolean holdsStake() {
      return drepDistribution != null;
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
      List<GovActionId> expired,
      List<GovActionId> removed) {

    Boundary {
      Objects.requireNonNull(state, "state");
      candidateProtocol = Objects.requireNonNull(candidateProtocol, "candidateProtocol").clone();
      enacted = List.copyOf(enacted);
      expired = List.copyOf(expired);
      removed = List.copyOf(removed);
    }

    /** Without a removal set (nothing was removed). */
    Boundary(
        LedgerAccountingGovernanceState state,
        byte[] candidateProtocol,
        List<GovActionId> enacted,
        List<GovActionId> expired) {
      this(state, candidateProtocol, enacted, expired, List.of());
    }

    @Override
    public byte[] candidateProtocol() {
      return candidateProtocol.clone();
    }
  }
}
