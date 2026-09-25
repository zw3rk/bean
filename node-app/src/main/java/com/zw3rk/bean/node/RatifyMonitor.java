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
package com.zw3rk.bean.node;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LiveRatifyInputs;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

/**
 * Runs Conway RATIFY/ENACT <b>each epoch boundary</b> in <b>monitor mode</b> and logs the candidate
 * enacted protocol parameters — the recurring counterpart of the one-shot {@link GovernanceEnactor}
 * (HE-B1, {@code lode/plan/conway-governance-pparam-enactment.md}). The one-shot enactor can only
 * serve the first {@code E → E+1} boundary because the snapshot's pulser distributions are frozen;
 * this re-derives the <b>live</b> ratification distributions every boundary via {@link
 * LiveRatifyInputs} (the live DRep-stake distribution + per-pool stake), so it can ratify each
 * epoch.
 *
 * <p><b>Monitor-only — never applies.</b> It computes the candidate enacted pparams and logs them;
 * it does <em>not</em> write them to the served state or remove the {@code
 * ProposalDepositIncorrect} carve-out. That apply/flip is gated on a cross-check soak: a stock
 * cardano-node's {@code query protocol-parameters} at each boundary is the oracle, and the
 * candidate logged here must match it byte-for-byte before recurring enactment is trusted. Enacting
 * wrong pparams forks the node, so this <b>cannot</b> be flipped on an unverified computation — the
 * same monitor→enforce discipline as the phase-2 {@code is_valid} recompute (HE-C6). The live DRep
 * distribution + SPO stake are verified; the committee evolution / DRep-expiry / per-action expiry
 * are best-effort (snapshot-seeded) until tracked live — exactly the divergences this soak
 * surfaces.
 *
 * <p>It threads its own enacted-action {@link GovRelation} forward across boundaries (independent
 * of the served state, since nothing is applied). {@code synchronized}: the follow thread drives
 * it; a query thread may read the live state suppliers.
 */
public final class RatifyMonitor implements BlockSink {

  private static final System.Logger LOG = System.getLogger(RatifyMonitor.class.getName());

  private final EpochSchedule epochs;
  private final long firstEpoch; // bootstrapEpoch + 1: the first boundary we monitor
  private final Supplier<GovState> liveGovState;
  private final Supplier<VoteDelegationState> liveDelegation;
  private final ToLongFunction<Credential> stakeOf;
  private final Supplier<Map<Credential, Long>> livePoolStakes;
  private final Supplier<byte[]> currentPParams;
  // epoch → the snapshot-seeded best-effort inputs (committee/DRep-expiry/per-action expiry); their
  // distributions are replaced with the live ones by LiveRatifyInputs.
  private final LongFunction<Inputs> bestEffortInputs;
  // HE-B1 flip hook: applied each boundary with the candidate enacted pparams. The default is a
  // NO-OP — the monitor only logs (the safe, shipped behaviour). FullNodeMain supplies a real
  // consumer (enact into the served pparams + phase-1 validation + mempool) ONLY when the flip flag
  // is set, AFTER the recurring computation is soak-verified against a node oracle (enacting wrong
  // pparams forks the node). Default-off mirrors the phase-2 enforce flag.
  private final BiConsumer<Long, byte[]> enact;
  // L-GOVPRUNE: handed each boundary's outcome, at the boundary block, so the governance tracker
  // can remove the enacted / expired proposals (and upstream's siblings/descendants). A no-op on
  // the legacy constructors.
  private final BiConsumer<LedgerPoint, RatifyLoop.Outcome> onOutcome;

  private GovRelation relation;

  /**
   * L-GOVPARAM: receives, per entering epoch, the {@code protocol_param_update} maps of the
   * ParameterChange actions the candidate enacts there (in enactment order). Default: nobody.
   */
  private BiConsumer<Long, List<byte[]>> enactedParameterUpdates = (epoch, updates) -> {};

  /**
   * L-GOVPARAM: install the sink for enacted {@code ParameterChange} updates. It is fed from {@link
   * #enactedIdsForEpoch} — the call the ledger tracker makes while crossing INTO the epoch, before
   * that epoch is visible to anyone reading the tracker — so a consumer keyed by entering epoch is
   * up to date before the first slot of the epoch is acted on.
   */
  public synchronized void setEnactedParameterUpdatesSink(BiConsumer<Long, List<byte[]>> sink) {
    this.enactedParameterUpdates = java.util.Objects.requireNonNull(sink, "sink");
  }
  private long lastMonitoredEpoch = Long.MIN_VALUE;
  private long skippedEnactments;

  public synchronized long skippedEnactments() {
    return skippedEnactments;
  }

  /** Monitor-only (the shipped default): computes + logs candidate pparams, applies nothing. */
  public RatifyMonitor(
      EpochSchedule epochs,
      long bootstrapEpoch,
      GovRelation initialRelation,
      Supplier<GovState> liveGovState,
      Supplier<VoteDelegationState> liveDelegation,
      ToLongFunction<Credential> stakeOf,
      Supplier<Map<Credential, Long>> livePoolStakes,
      Supplier<byte[]> currentPParams,
      LongFunction<Inputs> bestEffortInputs) {
    this(
        epochs,
        bootstrapEpoch,
        initialRelation,
        liveGovState,
        liveDelegation,
        stakeOf,
        livePoolStakes,
        currentPParams,
        bestEffortInputs,
        (epoch, pparams) -> {
          /* monitor-only: apply nothing */
        });
  }

  /**
   * As above, additionally <b>applying</b> each boundary's candidate enacted pparams via {@code
   * enact} (HE-B1 flip). Used only when the recurring enactment has been soak-verified and the
   * operator has enabled it; a no-op {@code enact} is the monitor-only default.
   */
  public RatifyMonitor(
      EpochSchedule epochs,
      long bootstrapEpoch,
      GovRelation initialRelation,
      Supplier<GovState> liveGovState,
      Supplier<VoteDelegationState> liveDelegation,
      ToLongFunction<Credential> stakeOf,
      Supplier<Map<Credential, Long>> livePoolStakes,
      Supplier<byte[]> currentPParams,
      LongFunction<Inputs> bestEffortInputs,
      Consumer<byte[]> enact) {
    this(
        epochs,
        bootstrapEpoch,
        initialRelation,
        liveGovState,
        liveDelegation,
        stakeOf,
        livePoolStakes,
        currentPParams,
        bestEffortInputs,
        (epoch, pparams) -> enact.accept(pparams));
  }

  /** Point-aware enactment callback used by production validation history. */
  public static RatifyMonitor pointAware(
      EpochSchedule epochs,
      long bootstrapEpoch,
      GovRelation initialRelation,
      Supplier<GovState> liveGovState,
      Supplier<VoteDelegationState> liveDelegation,
      ToLongFunction<Credential> stakeOf,
      Supplier<Map<Credential, Long>> livePoolStakes,
      Supplier<byte[]> currentPParams,
      LongFunction<Inputs> bestEffortInputs,
      BiConsumer<Long, byte[]> enact) {
    return pointAware(
        epochs,
        bootstrapEpoch,
        initialRelation,
        liveGovState,
        liveDelegation,
        stakeOf,
        livePoolStakes,
        currentPParams,
        bestEffortInputs,
        enact,
        (point, outcome) -> {
          /* no proposal pruning */
        });
  }

  /**
   * As {@link #pointAware(EpochSchedule, long, GovRelation, Supplier, Supplier, ToLongFunction,
   * Supplier, Supplier, LongFunction, BiConsumer)}, additionally handing each boundary's outcome to
   * {@code onOutcome} at the boundary block (L-GOVPRUNE: the production wiring prunes the live
   * governance state with it).
   */
  public static RatifyMonitor pointAware(
      EpochSchedule epochs,
      long bootstrapEpoch,
      GovRelation initialRelation,
      Supplier<GovState> liveGovState,
      Supplier<VoteDelegationState> liveDelegation,
      ToLongFunction<Credential> stakeOf,
      Supplier<Map<Credential, Long>> livePoolStakes,
      Supplier<byte[]> currentPParams,
      LongFunction<Inputs> bestEffortInputs,
      BiConsumer<Long, byte[]> enact,
      BiConsumer<LedgerPoint, RatifyLoop.Outcome> onOutcome) {
    return new RatifyMonitor(
        epochs,
        bootstrapEpoch,
        initialRelation,
        liveGovState,
        liveDelegation,
        stakeOf,
        livePoolStakes,
        currentPParams,
        bestEffortInputs,
        enact,
        onOutcome);
  }

  private RatifyMonitor(
      EpochSchedule epochs,
      long bootstrapEpoch,
      GovRelation initialRelation,
      Supplier<GovState> liveGovState,
      Supplier<VoteDelegationState> liveDelegation,
      ToLongFunction<Credential> stakeOf,
      Supplier<Map<Credential, Long>> livePoolStakes,
      Supplier<byte[]> currentPParams,
      LongFunction<Inputs> bestEffortInputs,
      BiConsumer<Long, byte[]> enact) {
    this(
        epochs,
        bootstrapEpoch,
        initialRelation,
        liveGovState,
        liveDelegation,
        stakeOf,
        livePoolStakes,
        currentPParams,
        bestEffortInputs,
        enact,
        (point, outcome) -> {
          /* no proposal pruning */
        });
  }

  private RatifyMonitor(
      EpochSchedule epochs,
      long bootstrapEpoch,
      GovRelation initialRelation,
      Supplier<GovState> liveGovState,
      Supplier<VoteDelegationState> liveDelegation,
      ToLongFunction<Credential> stakeOf,
      Supplier<Map<Credential, Long>> livePoolStakes,
      Supplier<byte[]> currentPParams,
      LongFunction<Inputs> bestEffortInputs,
      BiConsumer<Long, byte[]> enact,
      BiConsumer<LedgerPoint, RatifyLoop.Outcome> onOutcome) {
    this.onOutcome = onOutcome;
    this.epochs = epochs;
    this.firstEpoch = bootstrapEpoch + 1;
    this.relation = initialRelation;
    this.liveGovState = liveGovState;
    this.liveDelegation = liveDelegation;
    this.stakeOf = stakeOf;
    this.livePoolStakes = livePoolStakes;
    this.currentPParams = currentPParams;
    this.bestEffortInputs = bestEffortInputs;
    this.enact = enact;
  }

  /**
   * Compute the candidate RATIFY outcome for {@code epoch} from the live governance state +
   * distributions. Pure w.r.t. the served state (applies nothing); package-visible so a test can
   * drive it without a block. Does <em>not</em> advance {@link #relation} — {@link #applyBlock}
   * does that once per boundary.
   */
  synchronized RatifyLoop.Outcome candidateForEpoch(long epoch) {
    Inputs base = bestEffortInputs.apply(epoch);
    GovState gov = liveGovState.get();
    Inputs live =
        LiveRatifyInputs.assemble(
            liveDelegation.get(),
            stakeOf,
            livePoolStakes.get(),
            base.dRepExpired(),
            base.committee(),
            // L-GOVPRUNE: a proposal the live fold tabled carries its own gasExpiresAfter
            // (proposedIn + the govActionLifetime in force then). The snapshot seed knows only the
            // proposals present at the snapshot and gave every later one a far-future expiry, so
            // on a snapshot boot nothing tabled after the snapshot could ever expire. The live meta
            // wins where it exists; the seed answers for the rest.
            id ->
                gov.proposalMeta(id)
                    .map(GovState.ProposalMeta::expiresAfter)
                    .orElseGet(() -> base.expiresAfter().applyAsLong(id)),
            // L-RAT: the treasury bound travels with the per-epoch base inputs, exactly as the
            // committee and expiry do. Dropping it here is what let a withdrawal ratify against
            // Long.MAX_VALUE instead of the real pot.
            base.treasury());
    // L-RATFRZ: the DRep-Yes proof travels with the per-epoch base like the committee and expiry.
    live =
        new Inputs(
            live.dRepDistribution(),
            live.dRepExpired(),
            live.spoStakes(),
            live.totalActiveStake(),
            live.committee(),
            live.expiresAfter(),
            live.treasury(),
            base.dRepYesProof());
    return GovernanceEnactment.enactForEpoch(gov, currentPParams.get(), relation, epoch, live);
  }

  /**
   * #31: the actions the candidate RATIFY enacts entering {@code epoch} — the source {@link
   * LedgerStateTracker} uses (only under the gated recurring enact) to return their deposits at the
   * boundary. Computed from the same pre-advance {@link #relation} the monitor uses, so the
   * returned deposits match the enacted set; called by the tracker <em>before</em> this monitor's
   * {@link #applyBlock} advances {@code relation} for the epoch (the tracker's sink runs first), so
   * both see the same entering-epoch relation. Best-effort: empty if the candidate computation
   * throws, so it never stalls the boundary (mirrors {@link #applyBlock}'s monitor-only guard).
   */
  public synchronized List<GovActionId> enactedIdsForEpoch(long epoch) {
    List<GovActionId> ids;
    try {
      ids = candidateForEpoch(epoch).enactedIds();
    } catch (RuntimeException e) {
      return List.of();
    }
    // L-GOVPARAM: the same enacted set, as parameter updates. Isolated from the ids: a consumer
    // failure must not cost the deposit return its enacted set.
    try {
      GovState gov = liveGovState.get();
      List<byte[]> updates = new java.util.ArrayList<>();
      for (GovActionId id : ids) {
        if (gov.proposal(id).map(p -> p.action()).orElse(null)
            instanceof Governance.GovAction.ParameterChange pc) {
          updates.add(pc.protocolParamUpdate());
        }
      }
      enactedParameterUpdates.accept(epoch, List.copyOf(updates));
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "RATIFY-monitor: enacted parameter updates for epoch " + epoch + " not delivered: " + e);
    }
    return ids;
  }

  @Override
  public synchronized void applyBlock(LedgerPoint point, byte[] rawBlock) {
    long epoch = epochs.epochOf(point.slot());
    if (epoch < firstEpoch || epoch <= lastMonitoredEpoch) {
      return; // before the first monitored boundary, or already monitored this epoch
    }
    try {
      RatifyLoop.Outcome outcome = candidateForEpoch(epoch);
      relation = outcome.enacted(); // thread the monitor's own enacted chain forward
      // L-GOVPRUNE: and remove from the live proposal set exactly what this outcome removes — in
      // step with `relation`, so an action the chain now counts as enacted cannot be ratified
      // again (a TreasuryWithdrawals or InfoAction has no prev-action chain to stop it).
      onOutcome.accept(point, outcome);
      var pv = Enact.protocolVersionOf(outcome.pparams());
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🔬 RATIFY-monitor epoch %d (HE-B1): candidate enacts %d"
                  + " action(s), candidate protocol version %d.%d, candidate pparams %s",
              epoch,
              outcome.enactedIds().size(),
              pv.major(),
              pv.minor(),
              HexFormat.of().formatHex(outcome.pparams())));
      // HE-B1 flip hook (default no-op = monitor-only): when the operator has enabled the
      // soak-verified recurring enactment, apply the candidate pparams to the served state.
      enact.accept(epoch, outcome.pparams());
    } catch (RuntimeException e) {
      // Monitor-only: never stall the follow loop. Log and move on.
      skippedEnactments++;
      LOG.log(System.Logger.Level.WARNING, "RATIFY-monitor skipped epoch " + epoch + ": " + e);
    }
    lastMonitoredEpoch = epoch;
  }

  @Override
  public synchronized void rollbackTo(LedgerPoint point) {
    // Re-arm so a re-crossed boundary is re-monitored; the relation is best-effort re-derived on
    // the
    // next boundary from the live state (monitor-only, so an imprecise rollback only affects logs).
    if (point != null && epochs.epochOf(point.slot()) < lastMonitoredEpoch) {
      lastMonitoredEpoch = epochs.epochOf(point.slot());
    }
  }
}
