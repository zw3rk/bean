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

/**
 * Converts an absolute slot number to a POSIX time in <b>milliseconds</b> — the form the Plutus
 * {@code ScriptContext} carries in {@code txInfoValidRange}.
 *
 * <p>The ledger builds the validity-interval POSIX bounds via {@code transValidityInterval}
 * (Alonzo {@code TxInfo}), which calls {@code epochInfoSlotToUTCTime} over the <em>full era
 * history</em> — NOT a single linear Plutus {@code SlotConfig}. So the conversion must account for
 * the Byron prefix (20s slots) before the Shelley-onward 1s slots. Cardano changed the slot length
 * exactly once (Byron 20000ms → Shelley 1000ms) and never since, so a two-segment linear model is
 * exact for every Plutus-era slot:
 *
 * <pre>{@code posixMs(slot) = systemStartMs
 *                + min(slot, shelleyFirstSlot) * byronSlotMs
 *                + max(0, slot - shelleyFirstSlot) * shelleySlotMs}</pre>
 *
 * <p>The returned value is the <b>begin-of-slot</b> time (Plutus {@code slotToBeginPOSIXTime}); the
 * validity-interval closures (lower inclusive, upper exclusive in Conway) are applied by the
 * {@code ScriptContext} builder.
 *
 * <p>Networks without a Byron prefix (e.g. Preview, and the cardano-ledger translation goldens) use
 * {@code shelleyFirstSlot = 0}, collapsing to {@code systemStartMs + slot * shelleySlotMs}.
 */
public record SlotTime(
    long systemStartMs, long shelleyFirstSlot, long byronSlotMs, long shelleySlotMs) {

  /** Byron slots are 20s; Shelley-onward slots are 1s. */
  public static final long BYRON_SLOT_MS = 20_000;

  public static final long SHELLEY_SLOT_MS = 1_000;

  /**
   * A {@code SlotTime} for a network that transitions Byron→Shelley at {@code shelleyFirstSlot}
   * (0 for a network with no Byron prefix), given its genesis {@code systemStartMs}.
   */
  public static SlotTime of(long systemStartMs, long shelleyFirstSlot) {
    return new SlotTime(systemStartMs, shelleyFirstSlot, BYRON_SLOT_MS, SHELLEY_SLOT_MS);
  }

  /** The begin-of-slot POSIX time of {@code slot}, in milliseconds. */
  public long posixMillis(long slot) {
    long byronSlots = Math.min(slot, shelleyFirstSlot);
    long shelleySlots = Math.max(0L, slot - shelleyFirstSlot);
    return systemStartMs + byronSlots * byronSlotMs + shelleySlots * shelleySlotMs;
  }
}
