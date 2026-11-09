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
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import com.zw3rk.bean.ledger.conway.VoteTally;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Drives Conway RATIFY/ENACT at the epoch boundary so the served protocol parameters follow the
 * chain — the trigger that completes the live-pparams milestone ({@code
 * lode/plan/conway-governance-pparam-enactment.md}, increment 6 step 5/the epoch trigger). A {@link
 * BlockSink} in {@code FullNodeMain}'s follow sink: it watches followed-block slots for the epoch
 * boundary, and at the boundary runs {@link GovernanceEnactment#enactForEpoch} over the live {@link
 * GovState} (the snapshot seed folded with followed-block votes by {@link GovernanceTracker}) and
 * the snapshot's pre-computed ratification distributions, then writes the enacted pparams through
 * to the served state.
 *
 * <p><b>Fires exactly once, at the first boundary after bootstrap.</b> The snapshot's pulser
 * distributions ({@code psDRepDistr}/{@code psPoolDistr}) and committee are the distributions the
 * ledger ratifies the {@code E → E+1} boundary with (for a snapshot taken in epoch {@code E}). They
 * are stale for any later boundary, which bean cannot yet re-derive (DRep-stake tracking from the
 * UTxO is a follow-up). So this engages only for the {@code E → E+1} boundary — exactly the van
 * Rossem cross-fork case — and then disables. Later epochs' protocol-version changes are NOT
 * enacted for now: the {@link ProtocolVersionEnactor} only OBSERVES the followed headers (it must
 * not enact a header's major, which can be a fork SIGNAL above the enacted version — Preview
 * signalled PV12 over enacted PV11), so re-enacting a later boundary's version needs the
 * DRep-stake-tracking follow-up that would re-enable the tally each epoch. Until then a node run
 * well past its snapshot serves the last-enacted version (stale but correct), never a signalled
 * one.
 *
 * <p><b>Defensive:</b> any failure is caught and skipped — it must never propagate out and stall
 * the follow loop (cf. the non-canonical integer that wedged the catch-up). A failed or empty
 * enactment leaves the served pparams unchanged (the bootstrap snapshot's), degrading to "stale but
 * correct" rather than serving wrong pparams. The trigger is engaged by {@code FullNodeMain} only
 * when the {@link EpochSchedule} self-checks against the snapshot ({@code epochOf(snapshotSlot) ==
 * nesEL}).
 *
 * <p><b>TRUST resume (WS46):</b> the trigger is {@code epochOf(slot) >= bootstrapEpoch + 1}, so a
 * resume from a checkpoint epochs past the boundary still fires at the first replayed block. The
 * restored governance tracker and σ already hold the boundary there, so {@link #resumeAt} narrows
 * the outcome to the consumers the resume starts from the snapshot.
 *
 * <p><b>Rollback:</b> a rollback to before the boundary re-arms the trigger, and (N21) puts the
 * array from before the boundary back into the consumers that took the outcome and that no journal
 * rewinds ({@link ReversibleSink#restore}); the boundary is enacted again when it is re-crossed.
 * Upstream the parameters are a field of the ledger state, changed only by EPOCH on entry to the
 * epoch (cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Epoch.hs:327}), so the state a
 * rollback restores holds the parent epoch's array. Consumers handed over as a plain {@code
 * BiConsumer} take nothing back. {@code synchronized}: the follow thread applies blocks; the
 * served-pparams supplier/consumer touch the volatile served pparams.
 */
public final class GovernanceEnactor implements BlockSink {

  private static final System.Logger LOG = System.getLogger(GovernanceEnactor.class.getName());

  /**
   * L-RAT: how many blocks the boundary is retried before it is abandoned. A transient failure (a
   * distribution not yet materialised, a momentary state gap) resolves within a block or two;
   * anything that survives this many is persistent, and retrying every block forever would turn a
   * degraded enactment into a hot loop.
   */
  private static final int MAX_ENACTMENT_ATTEMPTS = 8;

  private int failedAttempts;

  private final EpochSchedule epochs;
  private final long targetEpoch; // the boundary we enact: bootstrapEpoch + 1
  private final SnapshotGovState seed;
  private final Map<Credential, Optional<Credential>> committeeHotAuthorizations;
  private final long committeeMinSize;
  private final Supplier<GovState> liveGovState;
  private final Supplier<byte[]> currentPParams;

  /** L-RAT: the live treasury pot RATIFY bounds treasury withdrawals against. */
  private final java.util.function.LongSupplier treasury;

  /**
   * Each pool's default vote when it does not vote (upstream {@code defaultStakePoolVote}): derived
   * from what the pool's reward account delegates to. Defaults to {@code NO} for every pool (exact
   * for a {@code HardForkInitiation}, conservative otherwise); the snapshot boot wires the live
   * delegation-derived resolver. Set before any block via {@link #withPoolDefaultVote}.
   */
  private volatile Function<Credential, VoteTally.DefaultVote> poolDefaultVote =
      pool -> VoteTally.DefaultVote.NO;

  /** Every consumer of the outcome, or only the snapshot-restored ones after {@link #resumeAt}. */
  private BiConsumer<Long, byte[]> enact;

  /**
   * N21: the consumers of the boundary's outcome when they can also take the previous array back.
   * {@code accept} is the enactment. {@link #restore} is its inverse for the consumers that sit
   * outside the block-sink journals, so that nothing else puts them back when a rollback crosses
   * the boundary.
   */
  public interface ReversibleSink extends BiConsumer<Long, byte[]> {

    /**
     * Put {@code parentPParams} back in force: the array these consumers held before the boundary.
     * Each write is absolute, so a repeated delivery is harmless.
     */
    void restore(byte[] parentPParams);
  }

  /** N21: {@link ReversibleSink#restore} of {@link #enact}; {@code null} when it has none. */
  private Consumer<byte[]> restore;

  /**
   * N21: the array the consumers held before the boundary's outcome was handed to them, kept from
   * the moment that outcome is latched (so a partial fan-out is covered too) until a rollback to
   * before the boundary has put it back. {@code null} while nothing was handed out.
   */
  private byte[] parentPParams;

  /**
   * The snapshot's forced {@code DRComplete} {@code RatifyState}. When set, the one boundary this
   * enactor fires adopts it and does not tally.
   */
  private SnapshotGovStateLoader.DecodedRatifyState snapshotRatify;

  /**
   * Fallback signal when {@link #snapshotRatify} could not be decoded: the pulser's {@code
   * psProposals}, tallied once. Not the live gov state, and not "whatever the first followed block
   * showed".
   */
  private GovState pulsingProposals;

  private GovRelation govRelation;
  private boolean enacted;

  /**
   * L-ENACT2: the outcome RATIFY computed for the boundary, held until every consumer of {@link
   * #enact} has taken it. A retry re-applies THIS outcome instead of recomputing one: the served
   * pparams blob that {@link #currentPParams} reads is one of the consumers, so after a partial
   * fan-out a recomputation starts from the already-enacted blob, finds nothing to change, and
   * never reaches the consumers that threw.
   */
  private RatifyLoop.Outcome pendingOutcome;

  private long skippedEnactments;

  public synchronized long skippedEnactments() {
    return skippedEnactments;
  }

  /**
   * @param epochs the per-network slot→epoch schedule (already self-checked vs the snapshot)
   * @param bootstrapEpoch the snapshot's epoch ({@code nesEL}); the trigger fires entering {@code
   *     bootstrapEpoch + 1}
   * @param seed the decoded snapshot governance seed (proposals/committee/roots + distributions)
   * @param committeeHotAuthorizations the committee cold→hot authorisations (from {@code VState})
   * @param committeeMinSize the {@code committee_min_size} protocol parameter
   * @param liveGovState supplies the live {@link GovState} (seed folded with followed-block votes)
   * @param currentPParams reads the current served PParams CBOR
   * @param treasury reads the live treasury pot (L-RAT: the bound RATIFY applies to a {@code
   *     TreasuryWithdrawals}; supply {@code () -> 0} where no pot is available, which stalls a
   *     withdrawal rather than over-drawing)
   * @param enact applies updated served PParams CBOR (e.g. {@code SnapshotNodeQueryState::enact})
   */
  public GovernanceEnactor(
      EpochSchedule epochs,
      long bootstrapEpoch,
      SnapshotGovState seed,
      Map<Credential, Optional<Credential>> committeeHotAuthorizations,
      long committeeMinSize,
      Supplier<GovState> liveGovState,
      Supplier<byte[]> currentPParams,
      java.util.function.LongSupplier treasury,
      Consumer<byte[]> enact) {
    this(
        epochs,
        bootstrapEpoch,
        seed,
        committeeHotAuthorizations,
        committeeMinSize,
        liveGovState,
        currentPParams,
        treasury,
        (epoch, pparams) -> enact.accept(pparams));
  }

  /** Point-aware enactment callback used by production validation history. */
  public static GovernanceEnactor pointAware(
      EpochSchedule epochs,
      long bootstrapEpoch,
      SnapshotGovState seed,
      Map<Credential, Optional<Credential>> committeeHotAuthorizations,
      long committeeMinSize,
      Supplier<GovState> liveGovState,
      Supplier<byte[]> currentPParams,
      java.util.function.LongSupplier treasury,
      BiConsumer<Long, byte[]> enact) {
    return new GovernanceEnactor(
        epochs,
        bootstrapEpoch,
        seed,
        committeeHotAuthorizations,
        committeeMinSize,
        liveGovState,
        currentPParams,
        treasury,
        enact);
  }

  /**
   * N21: as {@link #pointAware(EpochSchedule, long, SnapshotGovState, Map, long, Supplier,
   * Supplier, java.util.function.LongSupplier, BiConsumer)}, over consumers that can also take the
   * previous array back: a rollback to before the boundary then hands them the parent epoch's array
   * ({@link #rollbackTo}).
   */
  public static GovernanceEnactor pointAware(
      EpochSchedule epochs,
      long bootstrapEpoch,
      SnapshotGovState seed,
      Map<Credential, Optional<Credential>> committeeHotAuthorizations,
      long committeeMinSize,
      Supplier<GovState> liveGovState,
      Supplier<byte[]> currentPParams,
      java.util.function.LongSupplier treasury,
      ReversibleSink enact) {
    GovernanceEnactor enactor =
        new GovernanceEnactor(
            epochs,
            bootstrapEpoch,
            seed,
            committeeHotAuthorizations,
            committeeMinSize,
            liveGovState,
            currentPParams,
            treasury,
            enact);
    enactor.restore = enact::restore;
    return enactor;
  }

  private GovernanceEnactor(
      EpochSchedule epochs,
      long bootstrapEpoch,
      SnapshotGovState seed,
      Map<Credential, Optional<Credential>> committeeHotAuthorizations,
      long committeeMinSize,
      Supplier<GovState> liveGovState,
      Supplier<byte[]> currentPParams,
      java.util.function.LongSupplier treasury,
      BiConsumer<Long, byte[]> enact) {
    this.epochs = epochs;
    this.targetEpoch = bootstrapEpoch + 1;
    this.seed = seed;
    this.committeeHotAuthorizations = committeeHotAuthorizations;
    this.committeeMinSize = committeeMinSize;
    this.liveGovState = liveGovState;
    this.currentPParams = currentPParams;
    this.treasury = treasury;
    this.enact = enact;
    this.govRelation = seed.govRelation();
  }

  /**
   * Install the snapshot's {@code DRComplete} {@code RatifyState}. The one boundary then adopts
   * {@code rsEnactState} / {@code rsEnacted} / {@code rsExpired} and does not tally. Call before
   * any block.
   */
  public synchronized void adoptSnapshotRatifyState(
      SnapshotGovStateLoader.DecodedRatifyState state) {
    this.snapshotRatify = java.util.Objects.requireNonNull(state, "state");
    this.pulsingProposals = null;
  }

  /**
   * Fallback when {@code RatifyState} did not decode: tally {@code psProposals} instead of the live
   * gov state. The caller logs that fallback. Call before any block.
   */
  public synchronized void ratifyPulsingProposals(GovState frozen) {
    this.pulsingProposals = java.util.Objects.requireNonNull(frozen, "frozen");
    this.snapshotRatify = null;
  }

  /**
   * Resolve each pool's default vote from its reward-account DRep delegation (upstream {@code
   * defaultStakePoolVote}) instead of the {@code NO}-for-every-pool default. Call before any block;
   * a {@code null} vote for a pool falls back to {@code NO}.
   */
  public synchronized void withPoolDefaultVote(
      Function<Credential, VoteTally.DefaultVote> poolDefaultVote) {
    this.poolDefaultVote = java.util.Objects.requireNonNull(poolDefaultVote, "poolDefaultVote");
  }

  /**
   * WS46 (a): a TRUST resume. Call before any block, with the checkpoint's settled point.
   *
   * <p>When {@code settledPoint} is already in the boundary's epoch or later, the writing run
   * crossed the boundary before it wrote the checkpoint, and the settled σ and governance it
   * restores already carry this enactor's effects on them (the settled pair replays them from the
   * decision log, WS39). Re-delivering them would put the snapshot-era major and reward parameters
   * back over whatever the chain enacted since. From then on the outcome goes only to {@code
   * snapshotRestoredConsumers}: the consumers a TRUST resume starts from the snapshot, which a run
   * that never restarted moved to this outcome at the boundary.
   *
   * <p>N21: the boundary is then behind the checkpoint, where no rollback reaches, and what the
   * consumers hold when the first replayed block fires this enactor is not the parent epoch's
   * array. So nothing is put back from then on.
   *
   * @return whether the checkpoint holds the boundary (the consumers were narrowed)
   */
  public synchronized boolean resumeAt(
      LedgerPoint settledPoint, BiConsumer<Long, byte[]> snapshotRestoredConsumers) {
    if (settledPoint == null || epochs.epochOf(settledPoint.slot()) < targetEpoch) {
      return false; // the boundary is still ahead of the resumed state: enact it everywhere
    }
    this.enact = java.util.Objects.requireNonNull(snapshotRestoredConsumers, "consumers");
    this.restore = null; // N21: the boundary is behind the checkpoint
    return true;
  }

  @Override
  public synchronized void applyBlock(LedgerPoint point, byte[] rawBlock) {
    if (enacted) {
      return; // the one boundary we can enact has already been processed
    }
    try {
      if (epochs.epochOf(point.slot()) < targetEpoch) {
        return; // still before the boundary; the signal is the snapshot, not this block
      }
      runEnactment();
      enacted = true; // fire once; later boundaries' distributions are stale (see class note)
    } catch (RuntimeException e) {
      // Never stall the follow loop on an enactment failure; a stale served pparams blob is
      // degraded but recoverable, a wedged follower is not.
      //
      // L-RAT: but do not burn the boundary on the FIRST failure either. runEnactment computes the
      // outcome and then writes it through `enact`, so a throw can land after RATIFY decided to
      // enact a ParameterChange and before that change reached the served pparams / validator /
      // mempool. Marking `enacted` there dropped the change permanently — for the whole bootstrap,
      // since this enactor fires once — and the only symptom was one WARNING line. Retry on the
      // next block a bounded number of times, then give up loudly.
      failedAttempts++;
      if (failedAttempts < MAX_ENACTMENT_ATTEMPTS) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "governance enactment attempt %d of %d failed at the epoch boundary; retrying on"
                    + " the next block: %s",
                failedAttempts, MAX_ENACTMENT_ATTEMPTS, e));
        return; // leave `enacted` false so the next block re-runs the boundary
      }
      enacted = true;
      skippedEnactments++;
      LOG.log(
          System.Logger.Level.ERROR,
          String.format(
              "governance enactment ABANDONED after %d attempts at the epoch boundary — any"
                  + " ParameterChange this boundary would have enacted is NOT applied%s: %s",
              failedAttempts,
              // L-ENACT2: with an outcome still latched, some consumers may already hold it —
              // say so, rather than claim every consumer is still on the snapshot's pparams.
              pendingOutcome != null
                  ? " to every consumer (the served pparams, validator, mempool and reward"
                      + " parameters may now DISAGREE)"
                  : ", and the served pparams stay at the snapshot's values",
              e));
    }
  }

  /**
   * Run RATIFY/ENACT for the boundary and write any enacted pparams to every consumer.
   *
   * <p>L-ENACT2: the outcome is computed once and latched in {@link #pendingOutcome} before the
   * fan-out, and cleared only after {@link #enact} returned normally — i.e. after every consumer
   * took it. A consumer throw leaves the latch set, so the next block's retry re-delivers the same
   * outcome to all consumers (each write is absolute, so re-delivery to the ones that already took
   * it is idempotent) rather than recomputing against the partially-updated served blob.
   */
  private void runEnactment() {
    if (pendingOutcome == null) {
      GovernanceEnactment.Inputs inputs =
          SnapshotGovStateLoader.buildInputs(
              seed,
              committeeHotAuthorizations,
              poolDefaultVote,
              targetEpoch,
              committeeMinSize,
              treasury.getAsLong());
      byte[] before = currentPParams.get();
      RatifyLoop.Outcome outcome;
      if (snapshotRatify != null) {
        // The ledger already ran RATIFY. Re-tallying the live gov state would count votes cast
        // during the snapshot epoch, one boundary early.
        outcome =
            new RatifyLoop.Outcome(
                snapshotRatify.curPParams(),
                snapshotRatify.prevGovActionIds(),
                snapshotRatify.enacted(),
                snapshotRatify.expired());
      } else if (pulsingProposals != null) {
        LOG.log(
            System.Logger.Level.WARNING,
            "RATIFY-EARLY: snapshot RatifyState unavailable; tallying psProposals for the one-shot"
                + " boundary (not the live gov state)");
        outcome =
            GovernanceEnactment.enactForEpoch(
                pulsingProposals, before, govRelation, targetEpoch, inputs);
      } else {
        // No snapshot pulser was installed (unit tests, and a boot that has no gov seed). The
        // snapshot boot always installs one of the two arms above.
        outcome =
            GovernanceEnactment.enactForEpoch(
                liveGovState.get(), before, govRelation, targetEpoch, inputs);
      }
      if (Arrays.equals(outcome.pparams(), before)) {
        return; // nothing enacted: no consumer to update
      }
      pendingOutcome = outcome;
      // N21: what the consumers hold now is what a rollback to before the boundary puts back. A
      // retry skips this branch, so the array stays the one from before the first delivery.
      parentPParams = before == null ? null : before.clone();
    }
    RatifyLoop.Outcome outcome = pendingOutcome;
    enact.accept(targetEpoch, outcome.pparams());
    pendingOutcome = null; // every consumer took it
    govRelation = outcome.enacted();
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "⚖️  governance enactment at epoch %d: enacted %d action(s), served protocol version"
                + " now %d.%d",
            targetEpoch,
            outcome.enactedIds().size(),
            Enact.protocolVersionOf(outcome.pparams()).major(),
            Enact.protocolVersionOf(outcome.pparams()).minor()));
  }

  @Override
  public synchronized void rollbackTo(LedgerPoint point) {
    // A rollback to before the boundary lets the trigger fire again when the boundary is
    // re-crossed, and (N21) the tip is in the parent epoch again, so the consumers that took the
    // boundary's outcome take the parent epoch's array back.
    if (point != null && epochs.epochOf(point.slot()) < targetEpoch) {
      enacted = false;
      failedAttempts = 0; // ZD159: the re-crossed boundary gets its full retry budget again
      pendingOutcome = null; // the re-crossed boundary is ratified afresh
      restoreParentPParams();
    }
  }

  /**
   * N21: hand the array from before the boundary back to the consumers that took the boundary's
   * outcome, whole or in part. A failure is not swallowed: the array stays latched for the next
   * rollback, and the caller's rollback fails loudly instead of leaving consumers on the child
   * epoch's array without a word (the composite still rolls every other sink back).
   */
  private void restoreParentPParams() {
    byte[] parent = parentPParams;
    if (parent == null || restore == null) {
      return; // nothing was handed out, or these consumers take nothing back
    }
    restore.accept(parent.clone());
    parentPParams = null; // every consumer took it back
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "⚖️  governance enactment at epoch %d rolled back: the parameters of epoch %d are in"
                + " force again",
            targetEpoch, targetEpoch - 1));
  }
}
