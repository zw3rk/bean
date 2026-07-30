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

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.DelegationCerts.TxDelegations;
import com.zw3rk.bean.ledger.conway.DelegationCerts.VoteDelegation;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LiveRatifyInputs;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

/**
 * The bean-index adapter that assembles the per-epoch RATIFY/ENACT {@link Inputs} the Conway
 * governance engine ({@link GovernanceEnactment#enactForEpoch}) needs from bean-index's own folded
 * state — the index-side counterpart to {@code node-app}'s {@link LiveRatifyInputs} (which sources
 * the same inputs from the validating node's live tracker). This is the shared plumbing the
 * recurring-RATIFY (#70) and parameter-change enactment (#71) work packages both consume, so its
 * method surface is the stable seam those depend on.
 *
 * <p><b>Where each input comes from</b> (bean-index folds the same blocks the index does):
 *
 * <ul>
 *   <li>the <b>DRep stake distribution</b> — the {@link GovernanceStateTracker} vote-delegation
 *       graph (staker → {@link LedgerStateEventProjection.DRep}) bridged to a ledger-conway {@link
 *       VoteDelegationState} (see {@link #voteDelegationState}) and weighted by the ratification
 *       {@code set}-snapshot stake ({@code
 *       LedgerAccountingProjection.ledger().setSnapshotStakeOf}); {@link
 *       com.zw3rk.bean.ledger.conway.DRepStakeDistribution#from} then drops stake behind
 *       unregistered DRep credentials (the upstream {@code computeDRepDistr} rule);
 *   <li>the <b>SPO stake</b> — the per-pool {@code set}-snapshot stake ({@link
 *       #poolSetStakeByCredential} over {@code
 *       LedgerAccountingProjection.poolDistributionForEpoch}) keyed by pool id; total active stake
 *       is its sum, each pool defaulting to {@code NO} (conservative, matching {@link
 *       LiveRatifyInputs}).
 * </ul>
 *
 * <p><b>Best-effort inputs supplied by the caller</b> (the honest-scope gaps, exactly as {@link
 * LiveRatifyInputs} frames them): the DRep <em>registry</em> (which credentialed DReps currently
 * count — the tracker owns delegation state, not DRep-lifecycle state, so the registered set is
 * passed in), the DRep-expiry predicate, the {@link CommitteeState} (supplied by #69 later; a
 * {@code null} committee is treated as {@link #emptyCommittee()}), and the per-action expiry.
 *
 * <p><b>The projection-DRep ↔ ledger-DRep mismatch:</b> the bean-index tracker types its graph with
 * the owner-neutral {@link LedgerStateEventProjection.DRep}, whereas the ledger-conway {@link
 * VoteDelegationState}/{@code DRepStakeDistribution} use {@link DelegationCerts.DRep}. {@link
 * #voteDelegationState} applies the value-exact bridge across the whole graph.
 *
 * <p>Pure and unit-testable; the recurring boundary trigger + candidate-vs-oracle comparison live
 * in the callers (#70/#71).
 */
public final class BeanRatifyInputs {

  private BeanRatifyInputs() {}

  // ---- DRep type bridge (resolving the Cert.DRep ↔ DelegationCerts.DRep mismatch) --------------

  /**
   * Map the bean-index {@link Cert.DRep} (the tracker's graph type) to the ledger-conway {@link
   * DelegationCerts.DRep} (the {@link VoteDelegationState}/{@code DRepStakeDistribution} type),
   * value-for-value: {@code Cred → Credentialed}, {@code AlwaysAbstain → Abstain}, {@code
   * AlwaysNoConfidence → NoConfidence}.
   */
  public static DelegationCerts.DRep toLedgerDRep(Cert.DRep drep) {
    return switch (drep) {
      case Cert.DRep.Cred c -> new DelegationCerts.DRep.Credentialed(c.credential());
      case Cert.DRep.AlwaysAbstain a -> new DelegationCerts.DRep.Abstain();
      case Cert.DRep.AlwaysNoConfidence n -> new DelegationCerts.DRep.NoConfidence();
    };
  }

  /** The inverse of {@link #toLedgerDRep} — used to prove the bridge round-trips. */
  public static Cert.DRep fromLedgerDRep(DelegationCerts.DRep drep) {
    return switch (drep) {
      case DelegationCerts.DRep.Credentialed c -> new Cert.DRep.Cred(c.credential());
      case DelegationCerts.DRep.Abstain a -> new Cert.DRep.AlwaysAbstain();
      case DelegationCerts.DRep.NoConfidence n -> new Cert.DRep.AlwaysNoConfidence();
    };
  }

  /** Map the tracker's owner-neutral DRep target to the ledger ratification target. */
  public static DelegationCerts.DRep toLedgerDRep(LedgerStateEventProjection.DRep drep) {
    return switch (drep) {
      case LedgerStateEventProjection.CredentialDRep c ->
          new DelegationCerts.DRep.Credentialed(credential(c.credential()));
      case LedgerStateEventProjection.AlwaysAbstain ignored -> new DelegationCerts.DRep.Abstain();
      case LedgerStateEventProjection.AlwaysNoConfidence ignored ->
          new DelegationCerts.DRep.NoConfidence();
    };
  }

  private static Credential credential(LedgerStateEventProjection.Credential credential) {
    return new Credential(credential.script(), credential.hash());
  }

  /**
   * Bridge the {@link GovernanceStateTracker}'s vote-delegation graph into a ledger-conway {@link
   * VoteDelegationState}: every owner-neutral {@code staker → DRep} edge becomes a {@code staker →
   * DelegationCerts.DRep} delegation, and {@code registeredDReps} populates the state's
   * registered-DRep set. The registered set is <em>injected</em> because the tracker owns only
   * delegation state — DRep registration/deregistration is DRep-lifecycle state it does not fold —
   * so the ratification-correct "drop stake behind an unregistered DRep credential" rule (applied
   * later by {@code DRepStakeDistribution.from}) needs the registry from the caller.
   *
   * <p>Uses only ledger-conway's public API ({@link VoteDelegationState#applyAll} over a single
   * synthetic {@link TxDelegations} carrying all delegations + registrations), so it stays a thin,
   * allocation-light adapter.
   */
  public static VoteDelegationState voteDelegationState(
      GovernanceStateTracker govTracker, Set<Credential> registeredDReps) {
    Map<Credential, LedgerStateEventProjection.DRep> graph = govTracker.voteDelegations();
    List<VoteDelegation> delegations = new ArrayList<>(graph.size());
    graph.forEach(
        (staker, drep) -> delegations.add(new VoteDelegation(staker, toLedgerDRep(drep))));
    TxDelegations d = new TxDelegations(delegations, List.copyOf(registeredDReps), List.of());
    return VoteDelegationState.EMPTY.applyAll(List.of(d));
  }

  // ---- SPO set-stake accessor (#70/#71) --------------------------------------------------------

  /**
   * The per-pool {@code set}-snapshot active stake keyed by the pool's key-hash {@link Credential}
   * — the SPO ratification weight, summed per pool from {@link
   * LedgerAccountingProjection#poolDistributionForEpoch}. Pass {@code epoch =
   * accounting.currentEpoch()} for the {@code set} distribution (this epoch's
   * leadership/ratification weights, the same snapshot {@code setSnapshotStakeOf} draws from); an
   * epoch the projection holds no distribution for yields an empty map. Exposed for #70/#71, which
   * need the SPO stake alongside the assembled {@link Inputs}.
   */
  public static Map<Credential, Long> poolSetStakeByCredential(
      LedgerAccountingProjection accounting, long epoch) {
    return accounting
        .poolDistributionForEpoch(epoch)
        .map(BeanRatifyInputs::byCredential)
        .orElseGet(Map::of);
  }

  private static Map<Credential, Long> byCredential(PoolDistribution pd) {
    Map<Credential, Long> m = new LinkedHashMap<>();
    for (PoolDistribution.PoolStake p : pd.pools()) {
      m.merge(Credential.keyHash(p.poolId()), p.totalStake(), Long::sum);
    }
    return m;
  }

  /** An empty committee (no members, zero quorum, unelected, unhealthy) — the #69 placeholder. */
  public static CommitteeState emptyCommittee() {
    return new CommitteeState(List.of(), Ratio.ZERO, false, false);
  }

  /**
   * Bridge a {@link CommitteeStateTracker}'s folded committee into a ledger-conway {@link
   * CommitteeState} evaluated as-of {@code epoch} — the committee input the ratify tally ({@link
   * com.zw3rk.bean.ledger.conway.VoteTally#committeeAcceptedRatio}) consumes (task #77, the
   * counterpart to {@link #emptyCommittee()} once the committee fold is wired). Each folded {@link
   * CommitteeStateTracker.Member} becomes a {@link CommitteeMember} carrying its (possibly empty)
   * hot credential and whether it <em>counts</em> at {@code epoch} — authorized, not resigned, term
   * not expired ({@link CommitteeStateTracker.Member#activeAt}). The quorum is the tracker's {@link
   * CommitteeStateTracker#threshold() threshold}; {@code elected} and {@code healthy} both mirror
   * whether a committee currently stands ({@link CommitteeStateTracker#hasCommittee()}).
   *
   * <p>The committee <em>accepted ratio</em> is a head-count over the counting members'
   * hot-credential votes and reads only {@code members}; {@code quorum}/{@code elected}/{@code
   * healthy} matter to the RATIFY threshold gate, not the served ratio. A from-genesis index that
   * seeds no committee yields a tracker with no members, so this returns a members-less {@link
   * CommitteeState} (a 0/0 ratio the caller renders as {@code null}) — the honest degrade, exactly
   * like {@link #emptyCommittee()}.
   */
  public static CommitteeState committeeStateFrom(CommitteeStateTracker tracker, long epoch) {
    List<CommitteeMember> members = new ArrayList<>(tracker.memberCount());
    tracker
        .members()
        .values()
        .forEach(m -> members.add(new CommitteeMember(m.hotCredential(), m.activeAt(epoch))));
    return new CommitteeState(
        members, tracker.threshold(), tracker.hasCommittee(), tracker.hasCommittee());
  }

  // ---- Inputs assembly -------------------------------------------------------------------------

  /**
   * Assemble the RATIFY/ENACT {@link Inputs} from bean-index's folded state — the convenience form
   * <b>#70/#71 call</b>. Reads the SPO {@code set}-stake and the ratification-weight {@code
   * stakeOf} from {@code accounting} at its current epoch ({@code set} distribution) and bridges
   * {@code govTracker}'s graph with {@code registeredDReps}; the best-effort DRep-expiry /
   * committee / per-action-expiry are supplied by the caller (a {@code null} committee ⇒ {@link
   * #emptyCommittee()}).
   *
   * @param govTracker the owner-neutral vote-delegation graph
   * @param accounting the ledger-accounting projection (the {@code set}-snapshot stake + per-pool
   *     distribution)
   * @param registeredDReps the currently-registered DRep credentials (the DRep registry — a
   *     caller-supplied best-effort input)
   * @param dRepExpired whether a DRep credential is expired this epoch (best-effort)
   * @param committee the committee state this epoch, or {@code null} for {@link #emptyCommittee()}
   *     (supplied by #69 later)
   * @param expiresAfter the expiry epoch of a tabled gov action (best-effort)
   */
  public static Inputs assemble(
      GovernanceStateTracker govTracker,
      LedgerAccountingProjection accounting,
      Set<Credential> registeredDReps,
      Predicate<Credential> dRepExpired,
      CommitteeState committee,
      ToLongFunction<GovActionId> expiresAfter) {
    long epoch = accounting.currentEpoch();
    return assemble(
        govTracker,
        registeredDReps,
        accounting.ledger()::setSnapshotStakeOf,
        poolSetStakeByCredential(accounting, epoch),
        dRepExpired,
        committee,
        expiresAfter);
  }

  /**
   * The lower-level assembly: bridge {@code govTracker} + {@code registeredDReps} to a {@link
   * VoteDelegationState} and delegate to {@link LiveRatifyInputs#assemble} with the supplied {@code
   * stakeOf} / {@code poolStakes} (each pool defaulting to {@code NO}). Kept explicit so it can be
   * driven with synthetic stake functions in tests and by callers that already hold the
   * distributions. A {@code null} committee is treated as {@link #emptyCommittee()}.
   */
  public static Inputs assemble(
      GovernanceStateTracker govTracker,
      Set<Credential> registeredDReps,
      ToLongFunction<Credential> stakeOf,
      Map<Credential, Long> poolStakes,
      Predicate<Credential> dRepExpired,
      CommitteeState committee,
      ToLongFunction<GovActionId> expiresAfter) {
    return LiveRatifyInputs.assemble(
        voteDelegationState(govTracker, registeredDReps),
        stakeOf,
        poolStakes,
        dRepExpired,
        committee == null ? emptyCommittee() : committee,
        expiresAfter);
  }
}
