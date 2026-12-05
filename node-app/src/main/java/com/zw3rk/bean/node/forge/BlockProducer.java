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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.time.Clock;
import java.util.Optional;
import java.util.function.LongFunction;
import java.util.function.LongPredicate;

/**
 * The G7 producer core: drives the {@link ForgeLoop}/{@code ForgeService} per slot while
 * <b>maintaining the live Praos nonces across epoch boundaries</b> — the piece the standalone
 * {@code ForgeServeMain} devnet driver lacked (it forged with a single static epoch nonce, so it
 * could not produce a correct chain past the first boundary).
 *
 * <p>Each {@link #produce} tick: (1) advances the maintained nonces to the wall-clock slot's epoch
 * ({@link PraosNonces#tickEpoch}), so the epoch nonce η handed to the forge is the one this epoch's
 * leadership VRF uses; (2) forges the slot if this pool leads it (delegating leadership + KES/VRF
 * to the injected {@link ForgeFn}); (3) on a forged block, folds its VRF output + prev-hash back
 * into the nonces ({@link PraosNonces#applyBlock}) — exactly as a follower derives them from the
 * header — so η evolves correctly into the next epoch.
 *
 * <p><b>Two η sources.</b> Self-maintained nonces fold only the blocks THIS producer forges — exact
 * for a sole-producer chain (a private devnet, every block bean's), but on a multi-producer network
 * (Preview/mainnet) bean forges a tiny fraction, so a self-evolved η diverges from the chain past
 * an epoch boundary. There the producer must read the FOLLOW's live η ({@link FollowEpochNonce} —
 * the network's, maintained from every followed block); supply one and the producer forges with it
 * instead of maintaining its own. {@code sigmaForEpoch} supplies this pool's relative active stake
 * σ for an epoch (the live ledger tracker on a real network, or a fixed value on a sole-pool
 * devnet); σ = 0 ⇒ leads nothing.
 *
 * <p>Single-owner (the node's producer thread); {@code produce} is {@code synchronized} as a guard.
 */
public final class BlockProducer {

  /** The leadership + forge step, injected so the nonce maintenance is testable without crypto. */
  @FunctionalInterface
  public interface ForgeFn {
    Optional<ForgeLoop.Forged> forge(Clock wallClock, byte[] epochNonce, Ratio sigma, Ratio f);
  }

  /** Producer-side outcome before or after the consensus forge loop runs. */
  public enum OutcomeReason {
    NOT_LED,
    FORGED,
    NO_ETA,
    /** Led, but the empty chain is past the ledger-view forecast horizon (no upstream forge). */
    EMPTY_CHAIN_PAST_HORIZON,
    NO_SIGMA,
    KES_EXPIRED,
    FORGE_VETO,
    TIP_MOVED,
    BLOCK_TOO_LARGE,
    /** Led, but the protocol major names no era bean forges (A-ERA-FORGE). */
    ERA_NOT_FORGEABLE,
    /** Led, but the I2 latch refused a second block for this (pool, slot). */
    ALREADY_APPENDED,
    EXCEPTION,
    CHAIN_VETO,
    LOCAL_SLOT_SUPPRESSED
  }

  private final ForgeFn forge;
  private final SlotSource slots;
  private final EpochSchedule epochs;
  private final long stabilityWindow;
  private final Ratio activeSlotCoeff;
  private final LongFunction<Ratio> sigmaForEpoch;
  private final FollowEpochNonce
      followEpochNonce; // null ⇒ maintain own nonces (sole-producer/test)
  private volatile LongPredicate zeroStakeMemberForEpoch = ignored -> false;

  private PraosNonces nonces;
  private long currentEpoch;
  private OutcomeReason lastOutcomeReason = OutcomeReason.NOT_LED;
  private long lastSlot = -1L;

  /** The current wall-clock slot — the same source the forge step uses, so they agree. */
  @FunctionalInterface
  public interface SlotSource {
    long currentSlot(Clock wallClock);
  }

  /**
   * The chain's epoch nonce η for an epoch, from the FOLLOW (HeaderMonitor) — the network-matching
   * η. Returns null when the follow has not yet reached {@code epoch} (it lags the tip by seconds
   * at a boundary), so the producer skips that slot rather than forging with a stale η. When
   * supplied, the producer reads η here instead of maintaining its own (which would fold only its
   * own blocks and diverge from a multi-producer chain past a boundary — the G7 correctness fix).
   */
  @FunctionalInterface
  public interface FollowEpochNonce {
    byte[] forEpoch(long epoch);

    /**
     * Whether the follow is still on the empty chain and {@code slot} is at or past the
     * ledger-view forecast horizon ({@code ceil(3k/f)} slots after system start) — where upstream
     * refuses the slot with {@code TraceNoLedgerView} instead of forging. Default: never (only
     * the from-genesis empty-chain source enforces it).
     */
    default boolean isEmptyChainPastHorizon(long slot) {
      return false;
    }

    /**
     * Log the past-horizon refusal, throttled to one line per epoch. Returns whether a line was
     * logged. Default: nothing.
     */
    default boolean logEmptyChainPastHorizonOncePerEpoch(long slot, long epoch) {
      return false;
    }
  }

  /** Maintain-own-nonces mode (sole-producer devnet / unit tests). */
  public BlockProducer(
      ForgeFn forge,
      SlotSource slots,
      EpochSchedule epochs,
      long stabilityWindow,
      Ratio activeSlotCoeff,
      PraosNonces seedNonces,
      long seedEpoch,
      LongFunction<Ratio> sigmaForEpoch) {
    this(
        forge,
        slots,
        epochs,
        stabilityWindow,
        activeSlotCoeff,
        seedNonces,
        seedEpoch,
        sigmaForEpoch,
        null);
  }

  /**
   * As above, but with a {@code followEpochNonce} source: the producer forges with the FOLLOW's
   * live η (the network's, maintained across boundaries) instead of a self-evolved one — correct
   * for a real multi-producer network. {@code seedNonces}/{@code seedEpoch} then only seed the
   * epoch counter used for σ lookup.
   */
  public BlockProducer(
      ForgeFn forge,
      SlotSource slots,
      EpochSchedule epochs,
      long stabilityWindow,
      Ratio activeSlotCoeff,
      PraosNonces seedNonces,
      long seedEpoch,
      LongFunction<Ratio> sigmaForEpoch,
      FollowEpochNonce followEpochNonce) {
    this.forge = forge;
    this.slots = slots;
    this.epochs = epochs;
    this.stabilityWindow = stabilityWindow;
    this.activeSlotCoeff = activeSlotCoeff;
    this.nonces = seedNonces;
    this.currentEpoch = seedEpoch;
    this.sigmaForEpoch = sigmaForEpoch;
    this.followEpochNonce = followEpochNonce;
  }

  /**
   * Produce the current wall-clock slot if this pool leads it, maintaining the Praos nonces across
   * any epoch boundary crossed. Returns the forged block, or empty when not led / already handled.
   */
  public synchronized Optional<ForgeLoop.Forged> produce(Clock wallClock) {
    long slot = slots.currentSlot(wallClock);
    lastSlot = slot;
    long epoch = epochs.epochOf(slot);

    byte[] epochNonce;
    if (followEpochNonce != null) {
      // Match upstream's forecast horizon on an empty chain: past ceil(3k/f) slots after system
      // start upstream refuses the slot (TraceNoLedgerView) instead of forging, so bean refuses
      // exactly there too — with a distinct reason, not a bare NO_ETA.
      if (followEpochNonce.isEmptyChainPastHorizon(slot)) {
        followEpochNonce.logEmptyChainPastHorizonOncePerEpoch(slot, epoch);
        lastOutcomeReason = OutcomeReason.EMPTY_CHAIN_PAST_HORIZON;
        return Optional.empty();
      }
      // Forge with the FOLLOW's live η (the network's). Skip the slot if the follow has not yet
      // reached this epoch — better a missed slot than a block with a stale η the network rejects.
      epochNonce = followEpochNonce.forEpoch(epoch);
      if (epochNonce == null) {
        lastOutcomeReason = OutcomeReason.NO_ETA;
        return Optional.empty();
      }
      currentEpoch = epoch; // track for σ lookup; the follow owns η maintenance in this mode
    } else {
      // CON-13: exactly ONE transition per slot, however many epoch numbers are crossed —
      // upstream `tickChainDepState` ticks on the boolean `isNewEpoch` transition, not once per
      // skipped epoch number (see the same fix in `PeerHeaderValidator`, `HeaderMonitor` and
      // `GenesisVrfReplay`). Identical for every forge at most one boundary ahead (all traffic).
      if (currentEpoch < epoch) {
        nonces =
            nonces.tickEpoch(); // η_{E+1} = candidate ⭒ lastEpochBlock; candidate/evolving carry
        currentEpoch = epoch;
      }
      epochNonce = nonces.epoch().value();
    }
    Ratio sigma = sigmaForEpoch.apply(currentEpoch);
    boolean memberAtZeroStakeAndFOne =
        sigma != null
            && sigma.numerator().signum() == 0
            && activeSlotCoeff.compareTo(Ratio.ONE) >= 0
            && zeroStakeMemberForEpoch.test(currentEpoch);
    if (sigma == null
        || (sigma.numerator().signum() <= 0 && !memberAtZeroStakeAndFOne)
        || sigma.denominator().signum() <= 0) {
      lastOutcomeReason = OutcomeReason.NO_SIGMA;
      return Optional.empty();
    }

    Optional<ForgeLoop.Forged> forged = forge.forge(wallClock, epochNonce, sigma, activeSlotCoeff);
    lastOutcomeReason = forged.isPresent() ? OutcomeReason.FORGED : OutcomeReason.NOT_LED;
    if (followEpochNonce == null) {
      forged.ifPresent(
          fg -> {
            byte[] prev = fg.prevHash();
            Nonce lab = (prev == null || prev.length == 0) ? Nonce.NEUTRAL : new Nonce(prev);
            nonces =
                nonces.applyBlock(
                    fg.vrfOutput(),
                    lab,
                    fg.slot(),
                    epochs.firstSlotOf(currentEpoch + 1),
                    stabilityWindow);
          });
    }
    return forged;
  }

  /** Install the membership guard used only for the f=1, σ=0 ledger boundary. */
  public void setZeroStakeMemberForEpoch(LongPredicate membership) {
    zeroStakeMemberForEpoch = membership == null ? ignored -> false : membership;
  }

  /** The normalized reason from the most recent {@link #produce} call. */
  public OutcomeReason lastOutcomeReason() {
    return lastOutcomeReason;
  }

  /** The wall-clock slot evaluated by the most recent {@link #produce} call. */
  public long lastSlot() {
    return lastSlot;
  }

  /** The maintained Praos nonces (for tests / diagnostics). */
  public PraosNonces nonces() {
    return nonces;
  }

  /** The epoch the producer is currently in (advanced as boundaries are crossed). */
  public long currentEpoch() {
    return currentEpoch;
  }
}
