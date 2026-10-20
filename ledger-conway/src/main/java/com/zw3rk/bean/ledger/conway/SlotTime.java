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

import java.util.OptionalLong;

/**
 * Converts an absolute slot number to a POSIX time in <b>milliseconds</b> — the form the Plutus
 * {@code ScriptContext} carries in {@code txInfoValidRange} — and optionally carries the consensus
 * {@link ForecastHorizon} beyond which slot-to-POSIX translation fails with {@code
 * TimeTranslationPastHorizon} (X67).
 *
 * <p>The ledger builds the validity-interval POSIX bounds via {@code transValidityInterval} (Alonzo
 * {@code TxInfo}), which calls {@code epochInfoSlotToUTCTime} over the <em>full era history</em> —
 * NOT a single linear Plutus {@code SlotConfig}. So the conversion must account for the Byron
 * prefix (20s slots) before the Shelley-onward 1s slots. Cardano changed the slot length exactly
 * once (Byron 20000ms → Shelley 1000ms) and never since, so a two-segment linear model is exact for
 * every Plutus-era slot:
 *
 * <pre>{@code posixMs(slot) = systemStartMs
 *                + min(slot, shelleyFirstSlot) * byronSlotMs
 *                + max(0, slot - shelleyFirstSlot) * shelleySlotMs}</pre>
 *
 * <p>The returned value is the <b>begin-of-slot</b> time (Plutus {@code slotToBeginPOSIXTime}); the
 * validity-interval closures (lower inclusive, upper exclusive in Conway) are applied by the {@code
 * ScriptContext} builder.
 *
 * <p>Networks without a Byron prefix (e.g. Preview, and the cardano-ledger translation goldens) use
 * {@code shelleyFirstSlot = 0}, collapsing to {@code systemStartMs + slot * shelleySlotMs}.
 */
public record SlotTime(
    long systemStartMs,
    long shelleyFirstSlot,
    long byronSlotMs,
    long shelleySlotMs,
    ForecastHorizon horizon,
    ForecastHorizon.EraParams eraParams) {

  /** Byron slots are 20s; Shelley-onward slots are 1s. */
  public static final long BYRON_SLOT_MS = 20_000;

  public static final long SHELLEY_SLOT_MS = 1_000;

  /** Unbounded 4-component constructor (no {@link ForecastHorizon} attached). */
  public SlotTime(long systemStartMs, long shelleyFirstSlot, long byronSlotMs, long shelleySlotMs) {
    this(systemStartMs, shelleyFirstSlot, byronSlotMs, shelleySlotMs, null, null);
  }

  /** 5-component constructor without network {@link ForecastHorizon.EraParams}. */
  public SlotTime(
      long systemStartMs,
      long shelleyFirstSlot,
      long byronSlotMs,
      long shelleySlotMs,
      ForecastHorizon horizon) {
    this(systemStartMs, shelleyFirstSlot, byronSlotMs, shelleySlotMs, horizon, null);
  }

  /**
   * A {@code SlotTime} for a network that transitions Byron→Shelley at {@code shelleyFirstSlot} (0
   * for a network with no Byron prefix), given its genesis {@code systemStartMs}.
   */
  public static SlotTime of(long systemStartMs, long shelleyFirstSlot) {
    return new SlotTime(
        systemStartMs, shelleyFirstSlot, BYRON_SLOT_MS, SHELLEY_SLOT_MS, null, null);
  }

  /**
   * As {@link #of(long, long)}, bound to {@code horizon} so Plutus validity-interval translation
   * refuses any bound at or past {@code horizon.endSlot()} with {@code TimeTranslationPastHorizon}.
   */
  public static SlotTime of(long systemStartMs, long shelleyFirstSlot, ForecastHorizon horizon) {
    return new SlotTime(
        systemStartMs, shelleyFirstSlot, BYRON_SLOT_MS, SHELLEY_SLOT_MS, horizon, null);
  }

  /**
   * The {@code SlotTime} for a named Cardano network. The system-start is the Byron genesis {@code
   * startTime}; the Shelley-transition slot matches {@code EpochSchedule}.
   *
   * <ul>
   *   <li>mainnet — 2017-09-23T21:44:51Z; Shelley from slot 4492800 (208 Byron epochs).
   *   <li>preprod — 2022-06-01T00:00:00Z (grounded from byron/shelley genesis); Shelley from 86400.
   *   <li>preview — 2022-10-25T00:00:00Z; no Byron prefix (Shelley from slot 0).
   *   <li>leios — the magic-164 Leios prototype testnet, <b>as respun</b> on 2026-10-18T00:00:00Z
   *       ({@code 1_792_281_600_000L}). The 2026-09-07 chain ({@code 1_788_739_200_000L}) is
   *       abandoned. No Byron prefix (Shelley/Conway from slot 0, 1 s slots). This respin kept
   *       {@code epochLength 21600}, {@code securityParam 108} and {@code activeSlotsCoeff 0.05}. A
   *       boot that loaded a shelley genesis derives its clock from that file; this named value is
   *       the fallback when no genesis is loaded, including a proto-devnet whose own {@code
   *       systemStart} differs.
   * </ul>
   */
  public static SlotTime forNetwork(String network) {
    ForecastHorizon.EraParams era = ForecastHorizon.EraParams.forNetwork(network);
    return switch (network) {
      case "mainnet" -> of(1_506_203_091_000L, 4_492_800L).withEraParams(era);
      case "preprod" -> of(1_654_041_600_000L, 86_400L).withEraParams(era);
      case "preview" -> of(1_666_656_000_000L, 0L).withEraParams(era);
      case "leios" -> of(1_792_281_600_000L, 0L).withEraParams(era);
      default -> throw new IllegalArgumentException("unknown network: " + network);
    };
  }

  /**
   * The {@link #forNetwork(String)} schedule bound to the unscheduled safe-zone {@link
   * ForecastHorizon} at {@code ledgerTipSlot} ({@code OptionalLong.empty()} for {@code Origin}).
   */
  public static SlotTime forNetwork(String network, OptionalLong ledgerTipSlot) {
    return forNetwork(network).withHorizon(ForecastHorizon.forNetwork(network, ledgerTipSlot));
  }

  /** Copy of this {@code SlotTime} carrying {@code newHorizon} (may be {@code null}). */
  public SlotTime withHorizon(ForecastHorizon newHorizon) {
    return new SlotTime(
        systemStartMs, shelleyFirstSlot, byronSlotMs, shelleySlotMs, newHorizon, eraParams);
  }

  /** Copy of this {@code SlotTime} carrying {@code newEraParams} (may be {@code null}). */
  public SlotTime withEraParams(ForecastHorizon.EraParams newEraParams) {
    return new SlotTime(
        systemStartMs, shelleyFirstSlot, byronSlotMs, shelleySlotMs, horizon, newEraParams);
  }

  /**
   * Return a copy of this {@code SlotTime} bound to the per-slot {@link ForecastHorizon} at {@code
   * slot} when no explicit {@link #horizon()} is already attached and {@link #eraParams()} is known
   * (see {@link ForecastHorizon#forSlot(ForecastHorizon.EraParams, long, boolean)}).
   */
  public SlotTime forValidationAtSlot(long slot, boolean allowPendingHardForkWindow) {
    if (horizon != null || eraParams == null || slot < 0L) {
      return this;
    }
    return withHorizon(ForecastHorizon.forSlot(eraParams, slot, allowPendingHardForkWindow));
  }

  /**
   * Guard that {@code slot} is within the attached {@link ForecastHorizon} (if any), throwing
   * {@link ScriptContextBuilder#timeTranslationPastHorizon(String)} when {@code slot < 0} or {@code
   * slot >= horizon.endSlot()}.
   */
  public void requireSlotWithinHorizon(long slot) {
    if (horizon != null && !horizon.isWithinHorizon(slot)) {
      throw ScriptContextBuilder.timeTranslationPastHorizon(horizon.pastHorizonDetail(slot));
    }
  }

  /** The begin-of-slot POSIX time of {@code slot}, in milliseconds. */
  public long posixMillis(long slot) {
    long byronSlots = Math.min(slot, shelleyFirstSlot);
    long shelleySlots = Math.max(0L, slot - shelleyFirstSlot);
    return systemStartMs + byronSlots * byronSlotMs + shelleySlots * shelleySlotMs;
  }
}
