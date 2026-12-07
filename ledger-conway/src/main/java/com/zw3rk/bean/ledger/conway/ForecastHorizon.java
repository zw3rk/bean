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
package com.zw3rk.bean.ledger.conway;

import java.util.Objects;
import java.util.OptionalLong;

/**
 * The consensus hard-fork {@code Summary} horizon against which Plutus validity-interval bounds are
 * translated to POSIX time (X67: {@code TimeTranslationPastHorizon}).
 *
 * <p><b>Primary-source grounding (cardano-ledger {@code a8202cd7f3} / {@code 1.22.1.0} and
 * ouroboros-consensus {@code 0ce94ef21} / {@code 3.0.1.0 c87aa760}):</b>
 *
 * <ul>
 *   <li>{@code Globals.epochInfo} ({@code Cardano/Ledger/BaseTypes.hs:769} pin, {@code :720}
 *       relays) is built by {@code completeLedgerConfig} from {@code History.summaryToEpochInfo
 *       summary} ({@code Ouroboros/Consensus/Shelley/Ledger/Ledger.hs:242-251} pin, {@code
 *       :234-243} relays; {@code Cardano/Ledger/Shelley/Genesis.hs:770-790} pin, {@code :660-680}
 *       relays).
 *   <li>Every Shelley-based era uses {@code shelleyEraParams} with {@code eraSafeZone =
 *       StandardSafeZone stabilityWindow}, where {@code stabilityWindow = ceiling(3 * k / f)}
 *       ({@code Ouroboros/Consensus/Shelley/Ledger/Ledger.hs:164-182}, {@code
 *       Cardano/Ledger/Shelley/StabilityWindow.hs:18-21}).
 *   <li><b>Unscheduled hard fork ({@code TransitionUnknown ledgerTip}):</b> {@code
 *       reconstructSummary} / {@code summarize} ({@code
 *       Ouroboros/Consensus/HardFork/Combinator/State/Infra.hs:258-270, 291-305} pin, {@code
 *       :260-272, 293-307} relays; {@code Ouroboros/Consensus/HardFork/History/Summary.hs:126-172,
 *       429-460} pin, {@code :117-156, 382-413} relays) takes {@code next ledgerTip} ({@code 0} for
 *       {@code Origin}, {@code tipSlot + 1} for {@code NotOrigin tipSlot}), adds {@code
 *       safeFromTip} ({@code addSlots safeFromTip (next ledgerTip)} directly in {@code
 *       reconstructSummary}, with a defensive {@code max(nextTip, boundSlot currentStart)} floor
 *       here only for synthetic pre-era-start test inputs), <b>rounds up to an epoch boundary</b>
 *       via {@code slotToEpochBound}, and converts that epoch to the exclusive upper bound {@code
 *       endSlot} via {@code mkUpperBound}.
 *   <li><b>Block application vs mempool:</b> {@code applyBlockLedgerResultWithValidation} ({@code
 *       Ouroboros/Consensus/HardFork/Combinator/Ledger.hs:248-272} pin, {@code :246-270} relays)
 *       constructs {@code EpochInfo} once for the whole block from the pre-block ticked state,
 *       whose {@code ledgerTip} is the <b>parent block's slot</b> (or {@code Origin}). The mempool
 *       ({@code Ouroboros/Consensus/Mempool/Impl/Common.hs:337-357}, {@code
 *       Ouroboros/Consensus/HardFork/Combinator/Mempool.hs:458-504} pin, {@code :442-488} relays)
 *       ticks the chain-tip state, whose {@code ledgerTip} is the <b>current chain tip block's
 *       slot</b> (or {@code Origin}).
 *   <li><b>Scheduled / confirmed hard fork ({@code TransitionKnown epoch}):</b> when a hard-fork
 *       transition is confirmed for {@code epoch} ({@code
 *       Ouroboros/Consensus/Shelley/ShelleyHFC.hs:200-250}), {@code reconstructSummary} ({@code
 *       Infra.hs:212-257} pin, {@code :214-259} relays) caps the current era at {@code currentEnd =
 *       mkUpperBound params currentStart epoch}; if a next era exists in {@code Shape}, it appends
 *       a second {@code EraSummary} starting at {@code currentEnd} and ending at {@code
 *       applySafeZone nextParams currentEnd (boundSlot currentEnd)} (rounded up to an epoch
 *       boundary of the next era). If no next era exists in {@code Shape}, the summary ends at
 *       {@code currentEnd}.
 *   <li><b>Exclusive bound:</b> {@code slotToWallclock} evaluates {@code ESlotLength (ELit s)} in
 *       {@code evalExprInEra}, which enforces {@code s >= boundSlot eraStart} and {@code s <
 *       boundSlot end} ({@code Ouroboros/Consensus/HardFork/History/Qry.hs:403-407} pin, {@code
 *       :375-379} relays). Thus {@code endSlot} is <b>strictly exclusive</b>: {@code endSlot - 1}
 *       is the last valid slot and {@code endSlot} is the first slot that fails with {@code
 *       PastHorizon} → {@code TimeTranslationPastHorizon}.
 * </ul>
 */
public record ForecastHorizon(long endSlot, OptionalLong endEpoch, Kind kind) {

  /** How the horizon bound was derived. */
  public enum Kind {
    /** {@code TransitionUnknown ledgerTip}: {@code StandardSafeZone} rounded up to an epoch. */
    UNSCHEDULED,
    /**
     * {@code TransitionKnown epoch} with a successor era in {@code Shape}: the successor era's own
     * {@code StandardSafeZone} from the transition boundary, rounded up to a successor-era epoch.
     */
    SCHEDULED_NEXT_ERA,
    /**
     * {@code TransitionKnown epoch} for the terminal era in {@code Shape} ({@code ExactlyNil}):
     * capped at the transition epoch boundary itself.
     */
    SCHEDULED_TERMINAL,
    /** An explicit exclusive upper-bound slot supplied directly. */
    EXPLICIT
  }

  /**
   * Consensus {@code EraParams} and era start {@code Bound} for a Shelley-onward era: {@code
   * eraStartSlot} ({@code boundSlot currentStart}), {@code eraStartEpoch} ({@code boundEpoch
   * currentStart}), {@code epochSize} ({@code unEpochSize eraEpochSize}), and {@code safeFromTip}
   * ({@code StandardSafeZone safeFromTip}, where {@code safeFromTip = stabilityWindow = ceiling(3 *
   * k / f)}).
   */
  public record EraParams(long eraStartSlot, long eraStartEpoch, long epochSize, long safeFromTip) {

    public EraParams {
      if (eraStartSlot < 0) {
        throw new IllegalArgumentException("eraStartSlot must be >= 0, was " + eraStartSlot);
      }
      if (eraStartEpoch < 0) {
        throw new IllegalArgumentException("eraStartEpoch must be >= 0, was " + eraStartEpoch);
      }
      if (epochSize <= 0) {
        throw new IllegalArgumentException("epochSize must be > 0, was " + epochSize);
      }
      if (safeFromTip < 0) {
        throw new IllegalArgumentException("safeFromTip must be >= 0, was " + safeFromTip);
      }
    }

    /**
     * Mainnet Shelley-onward parameters: start slot 4,492,800 (epoch 208), 432,000s, 3k/f=129,600.
     */
    public static final EraParams MAINNET = new EraParams(4_492_800L, 208L, 432_000L, 129_600L);

    /** Preprod Shelley-onward parameters: start slot 86,400 (epoch 4), 432,000s, 3k/f=129,600. */
    public static final EraParams PREPROD = new EraParams(86_400L, 4L, 432_000L, 129_600L);

    /** Preview Shelley-onward parameters: start slot 0 (epoch 0), 86,400s, 3k/f=25,920. */
    public static final EraParams PREVIEW = new EraParams(0L, 0L, 86_400L, 25_920L);

    /**
     * Leios prototype testnet parameters for the 2026-10-18 Musashi respin. Start slot 0 (epoch 0),
     * {@code epochLength = 21,600}, {@code securityParam = 108}, {@code activeSlotsCoeff = 0.05}
     * &rarr; {@code 3k/f = 6,480}. The abandoned 2026-09-07 chain used the same window. {@code
     * systemStart} moved and lives on {@link SlotTime#forNetwork(String)}, not here.
     */
    public static final EraParams LEIOS = new EraParams(0L, 0L, 21_600L, 6_480L);

    /**
     * Derive {@link EraParams} from the Shelley genesis security parameter {@code k} and {@code
     * activeSlotsCoeff} {@code f} via {@code computeStabilityWindow k f = ceiling(3 * k / f)}.
     */
    public static EraParams fromSecurityParam(
        long eraStartSlot,
        long eraStartEpoch,
        long epochSize,
        long securityParamK,
        Ratio activeSlotCoeff) {
      long stabilityWindow =
          PreConwayUpdateState.computeStabilityWindow(securityParamK, activeSlotCoeff);
      return new EraParams(eraStartSlot, eraStartEpoch, epochSize, stabilityWindow);
    }

    /** The Shelley-onward {@link EraParams} for a named Cardano network. */
    public static EraParams forNetwork(String network) {
      return switch (network) {
        case "mainnet" -> MAINNET;
        case "preprod" -> PREPROD;
        case "preview" -> PREVIEW;
        case "leios" -> LEIOS;
        default -> throw new IllegalArgumentException("unknown network: " + network);
      };
    }

    /**
     * {@code slotToEpochBound} ({@code Ouroboros/Consensus/HardFork/History/Summary.hs:152-172}
     * pin, {@code :139-156} relays): round {@code hiSlot} (&ge; {@code eraStartSlot}) <b>up</b> to
     * an epoch boundary:
     *
     * <pre>{@code
     * (epochs, inEpoch) = (hiSlot - boundSlot start) `divMod` epochSize
     * epochBound        = boundEpoch start + (if inEpoch == 0 then epochs else epochs + 1)
     * }</pre>
     */
    public long slotToEpochBound(long hiSlot) {
      if (hiSlot < eraStartSlot) {
        throw new IllegalArgumentException(
            "hiSlot (" + hiSlot + ") < eraStartSlot (" + eraStartSlot + ")");
      }
      long offset = Math.subtractExact(hiSlot, eraStartSlot);
      long epochs = offset / epochSize;
      long inEpoch = offset % epochSize;
      long deltaEpochs = inEpoch == 0 ? epochs : Math.addExact(epochs, 1L);
      return Math.addExact(eraStartEpoch, deltaEpochs);
    }

    /**
     * {@code mkUpperBound}'s slot calculation ({@code Summary.hs:126-149} pin, {@code :117-136}
     * relays): the first slot of {@code endEpoch} (&ge; {@code eraStartEpoch}).
     */
    public long epochToSlot(long endEpoch) {
      if (endEpoch < eraStartEpoch) {
        throw new IllegalArgumentException(
            "endEpoch (" + endEpoch + ") < eraStartEpoch (" + eraStartEpoch + ")");
      }
      long elapsedEpochs = Math.subtractExact(endEpoch, eraStartEpoch);
      return Math.addExact(eraStartSlot, Math.multiplyExact(elapsedEpochs, epochSize));
    }
  }

  public ForecastHorizon {
    if (endSlot < 0) {
      throw new IllegalArgumentException("endSlot must be >= 0, was " + endSlot);
    }
    Objects.requireNonNull(endEpoch, "endEpoch");
    Objects.requireNonNull(kind, "kind");
  }

  /** A horizon with an explicit exclusive upper-bound slot {@code endSlot}. */
  public static ForecastHorizon ofEndSlot(long endSlot) {
    return new ForecastHorizon(endSlot, OptionalLong.empty(), Kind.EXPLICIT);
  }

  /**
   * Unscheduled hard-fork horizon ({@code TransitionUnknown ledgerTip}):
   *
   * <pre>{@code
   * nextTip  = Origin -> 0 | NotOrigin s -> s + 1
   * fromSlot = max(nextTip, eraStartSlot)   -- defensive floor for synthetic pre-era-start inputs;
   *                                         -- upstream reconstructSummary (Infra.hs:260-271)
   *                                         -- computes addSlots safeFromTip (next ledgerTip)
   *                                         -- directly because ledgerTip >= boundSlot currentStart
   * hiSlot   = fromSlot + safeFromTip
   * endEpoch = slotToEpochBound(era, hiSlot)
   * endSlot  = epochToSlot(era, endEpoch)
   * }</pre>
   *
   * @param era the current era's start bound, epoch size, and safe-from-tip window
   * @param ledgerTipSlot the unticked ledger state's tip slot ({@code OptionalLong.empty()} for
   *     {@code Origin})
   */
  public static ForecastHorizon unscheduled(EraParams era, OptionalLong ledgerTipSlot) {
    Objects.requireNonNull(era, "era");
    Objects.requireNonNull(ledgerTipSlot, "ledgerTipSlot");
    long nextTip = ledgerTipSlot.isEmpty() ? 0L : Math.addExact(ledgerTipSlot.getAsLong(), 1L);
    long fromSlot = Math.max(nextTip, era.eraStartSlot());
    long hiSlot = Math.addExact(fromSlot, era.safeFromTip());
    long endEpoch = era.slotToEpochBound(hiSlot);
    long endSlot = era.epochToSlot(endEpoch);
    return new ForecastHorizon(endSlot, OptionalLong.of(endEpoch), Kind.UNSCHEDULED);
  }

  /** Convenience overload of {@link #unscheduled(EraParams, OptionalLong)}. */
  public static ForecastHorizon unscheduled(
      long eraStartSlot,
      long eraStartEpoch,
      long epochSize,
      long safeFromTip,
      OptionalLong ledgerTipSlot) {
    return unscheduled(
        new EraParams(eraStartSlot, eraStartEpoch, epochSize, safeFromTip), ledgerTipSlot);
  }

  /**
   * Block-application horizon ({@code applyBlockLedgerResultWithValidation}, {@code
   * Ouroboros/Consensus/HardFork/Combinator/Ledger.hs:248-272}): the pre-block ticked state's
   * {@code ledgerTip} is {@code parentBlockSlot} (or {@code Origin} for the first block of the
   * chain), and that single {@code EpochInfo} is reused across every transaction in the block.
   */
  public static ForecastHorizon forBlockApplication(EraParams era, OptionalLong parentBlockSlot) {
    return unscheduled(era, parentBlockSlot);
  }

  /**
   * Block-application horizon accounting for a scheduled / confirmed hard-fork transition epoch
   * ({@code TransitionKnown transitionEpoch} when {@code scheduledTransitionEpoch.isPresent()},
   * else {@code TransitionUnknown parentBlockSlot}; {@code Infra.hs:212-270} pin, {@code :214-272}
   * relays).
   */
  public static ForecastHorizon forBlockApplication(
      EraParams era, OptionalLong parentBlockSlot, OptionalLong scheduledTransitionEpoch) {
    Objects.requireNonNull(era, "era");
    Objects.requireNonNull(parentBlockSlot, "parentBlockSlot");
    Objects.requireNonNull(scheduledTransitionEpoch, "scheduledTransitionEpoch");
    return scheduledTransitionEpoch.isPresent()
        ? scheduled(era, scheduledTransitionEpoch.getAsLong())
        : forBlockApplication(era, parentBlockSlot);
  }

  /**
   * Mempool horizon ({@code tickLedgerState} + {@code applyHelper}, {@code
   * Ouroboros/Consensus/Mempool/Impl/Common.hs:337-357} and {@code
   * Ouroboros/Consensus/HardFork/Combinator/Mempool.hs:458-504}): the mempool ticks the chain-tip
   * ledger state whose {@code ledgerTip} is {@code chainTipSlot} (or {@code Origin}).
   */
  public static ForecastHorizon forMempool(EraParams era, OptionalLong chainTipSlot) {
    return unscheduled(era, chainTipSlot);
  }

  /**
   * Mempool horizon accounting for a scheduled / confirmed hard-fork transition epoch ({@code
   * TransitionKnown transitionEpoch} when {@code scheduledTransitionEpoch.isPresent()}, else {@code
   * TransitionUnknown chainTipSlot}; {@code Infra.hs:212-270} pin, {@code :214-272} relays).
   */
  public static ForecastHorizon forMempool(
      EraParams era, OptionalLong chainTipSlot, OptionalLong scheduledTransitionEpoch) {
    Objects.requireNonNull(era, "era");
    Objects.requireNonNull(chainTipSlot, "chainTipSlot");
    Objects.requireNonNull(scheduledTransitionEpoch, "scheduledTransitionEpoch");
    return scheduledTransitionEpoch.isPresent()
        ? scheduled(era, scheduledTransitionEpoch.getAsLong())
        : forMempool(era, chainTipSlot);
  }

  /**
   * Derive a block-validation horizon for a block at {@code slot} when only the current block slot
   * is available (conservative upper bound for {@code parentBlockSlot <= slot - 1}):
   *
   * <ul>
   *   <li>When {@code !allowPendingHardForkWindow} or {@code slot < era.eraStartSlot()}, uses
   *       {@code unscheduled(era, slot > 0 ? OptionalLong.of(slot - 1) : OptionalLong.empty())}.
   *   <li>When {@code allowPendingHardForkWindow} is {@code true} and {@code slot} lies inside the
   *       final {@code 2 * safeFromTip} slots of its epoch ({@code inEpoch >= epochSize - 2 *
   *       safeFromTip}), a hard-fork transition into {@code currentEpoch + 1} may already be
   *       confirmed ({@code TransitionKnown (currentEpoch + 1)}), extending the horizon to {@code
   *       scheduled(era, currentEpoch + 1)} (the end of {@code currentEpoch + 1}); otherwise
   *       returns the unscheduled horizon for {@code slot - 1}.
   * </ul>
   */
  public static ForecastHorizon forSlot(
      EraParams era, long slot, boolean allowPendingHardForkWindow) {
    Objects.requireNonNull(era, "era");
    if (slot < 0L) {
      throw new IllegalArgumentException("slot must be >= 0, was " + slot);
    }
    OptionalLong parentSlot = slot > 0L ? OptionalLong.of(slot - 1L) : OptionalLong.empty();
    if (!allowPendingHardForkWindow || slot < era.eraStartSlot()) {
      return unscheduled(era, parentSlot);
    }
    long offset = Math.subtractExact(slot, era.eraStartSlot());
    long currentEpoch = Math.addExact(era.eraStartEpoch(), offset / era.epochSize());
    long inEpoch = offset % era.epochSize();
    long stabilityThreshold = era.epochSize() - Math.multiplyExact(2L, era.safeFromTip());
    if (stabilityThreshold >= 0L && inEpoch >= stabilityThreshold) {
      return scheduled(era, Math.addExact(currentEpoch, 1L));
    }
    return unscheduled(era, parentSlot);
  }

  /** Unscheduled horizon for a named Cardano network at {@code ledgerTipSlot}. */
  public static ForecastHorizon forNetwork(String network, OptionalLong ledgerTipSlot) {
    return unscheduled(EraParams.forNetwork(network), ledgerTipSlot);
  }

  /**
   * Scheduled / confirmed hard-fork horizon ({@code TransitionKnown transitionEpoch}) when a
   * successor era exists in {@code Shape} ({@code reconstructSummary}, {@code
   * Ouroboros/Consensus/HardFork/Combinator/State/Infra.hs:212-257} pin, {@code :214-259} relays):
   * the current era ends at {@code currentEnd = epochToSlot(transitionEpoch)}, and the successor
   * era starts at {@code currentEnd} and extends by {@code applySafeZone nextParams currentEnd
   * (boundSlot currentEnd)} (i.e. {@code currentEndSlot + nextSafeFromTip}, rounded up to a
   * successor-era epoch boundary).
   */
  public static ForecastHorizon scheduled(
      EraParams currentEra, long transitionEpoch, long nextEpochSize, long nextSafeFromTip) {
    Objects.requireNonNull(currentEra, "currentEra");
    long currentEndSlot = currentEra.epochToSlot(transitionEpoch);
    EraParams nextEra =
        new EraParams(currentEndSlot, transitionEpoch, nextEpochSize, nextSafeFromTip);
    long hiSlot = Math.addExact(currentEndSlot, nextSafeFromTip);
    long endEpoch = nextEra.slotToEpochBound(hiSlot);
    long endSlot = nextEra.epochToSlot(endEpoch);
    return new ForecastHorizon(endSlot, OptionalLong.of(endEpoch), Kind.SCHEDULED_NEXT_ERA);
  }

  /**
   * Scheduled / confirmed hard-fork horizon into a successor era that shares {@code currentEra}'s
   * {@code epochSize} and {@code safeFromTip} (all Shelley-onward Cardano eras share {@code
   * shelleyEraParams}).
   */
  public static ForecastHorizon scheduled(EraParams currentEra, long transitionEpoch) {
    Objects.requireNonNull(currentEra, "currentEra");
    return scheduled(currentEra, transitionEpoch, currentEra.epochSize(), currentEra.safeFromTip());
  }

  /**
   * Scheduled / confirmed hard-fork horizon ({@code TransitionKnown transitionEpoch}) for the
   * terminal era in {@code Shape} ({@code ExactlyNil} in {@code reconstructSummary}, {@code
   * Infra.hs:226-227} pin, {@code :228-229} relays): the summary ends at the transition epoch
   * boundary {@code currentEra.epochToSlot(transitionEpoch)} itself.
   */
  public static ForecastHorizon scheduledTerminal(EraParams currentEra, long transitionEpoch) {
    Objects.requireNonNull(currentEra, "currentEra");
    long endSlot = currentEra.epochToSlot(transitionEpoch);
    return new ForecastHorizon(endSlot, OptionalLong.of(transitionEpoch), Kind.SCHEDULED_TERMINAL);
  }

  /**
   * The highest slot {@code s} that is within the horizon ({@code endSlot - 1}). Any slot &ge;
   * {@link #endSlot()} is past the horizon.
   *
   * @throws IllegalStateException for a zero-length horizon ({@code endSlot == 0}): no slot is
   *     within it, so there is no last valid slot (AD82; {@code -1} would be a slot {@link
   *     #isWithinHorizon} rejects)
   */
  public long lastValidSlot() {
    if (endSlot == 0L) {
      throw new IllegalStateException("zero-length horizon has no valid slot");
    }
    return endSlot - 1L;
  }

  /**
   * Whether {@code slot} can be translated by {@code slotToWallclock} ({@code
   * Ouroboros/Consensus/HardFork/History/Qry.hs:403-407} pin, {@code :375-379} relays): {@code 0 <=
   * slot < endSlot}.
   */
  public boolean isWithinHorizon(long slot) {
    return slot >= 0L && slot < endSlot;
  }

  /**
   * The diagnostic {@code PastHorizonException} text payload carried by {@code
   * TimeTranslationPastHorizon Text} ({@code Cardano/Ledger/Shelley/Genesis.hs:785} pin, {@code
   * :675} relays; {@code Qry.hs:408-418}).
   */
  public String pastHorizonDetail(long slot) {
    // PLT2-1: the slot is an unsigned Word64 — a bound in [2^63, 2^64-1] arrives as a
    // negative long and must render as its unsigned value, not as a negative number.
    StringBuilder sb =
        new StringBuilder("PastHorizon {slot = ")
            .append(Long.toUnsignedString(slot))
            .append(", horizonEndSlot = ")
            .append(Long.toUnsignedString(endSlot));
    if (endEpoch.isPresent()) {
      sb.append(", horizonEndEpoch = ").append(endEpoch.getAsLong());
    }
    return sb.append('}').toString();
  }
}
