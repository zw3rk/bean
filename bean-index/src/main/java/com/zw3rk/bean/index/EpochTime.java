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

import com.zw3rk.bean.ledger.conway.SlotTime;
import java.time.Instant;
import java.util.Objects;
import java.util.function.LongUnaryOperator;

/**
 * The network's <b>genesis wall-clock</b> — the mapping from an absolute slot (or an epoch number)
 * to its wall-clock {@link Instant}. It backs the cardanoscan block/transaction {@code timestamp}
 * (tasks&nbsp;#21/#64) and epoch {@code startTime}/{@code endTime} fields. Parsed from a {@code
 * shelley-genesis.json} by {@link GenesisAccounting#parseEpochTime} and installed on the {@link
 * LedgerAccountingProjection}, from where the {@code ScanBlockApi}/{@code ScanTxApi}/{@code
 * ScanEpochApi} reshapers read it.
 *
 * <p><b>Era-aware slot→time.</b> The slot→instant map is delegated to the ledger-conway {@link
 * SlotTime} — the same two-segment linear clock the ledger uses to build Plutus {@code
 * txInfoValidRange} POSIX bounds. That makes epoch/block times exact on <em>both</em> classes of
 * network (task&nbsp;#64):
 *
 * <ul>
 *   <li><b>Uniform-slot</b> networks (Preview / the Shelley-genesis testnets): a single slot length
 *       from genesis, {@code time(slot) = systemStart + slot · slotLength}. Built by the
 *       {@linkplain #EpochTime(Instant, long, LongUnaryOperator) uniform constructor} with {@code
 *       shelleyFirstSlot = 0}.
 *   <li><b>Mainnet</b>, whose <em>Byron prefix</em> runs 20s slots until the Shelley hard-fork slot
 *       (4 492 800) and 1s slots thereafter — a single {@code slotLength} cannot express this, so
 *       {@link GenesisAccounting#parseEpochTime(String, String, LongUnaryOperator)} installs a
 *       Byron-prefix {@link SlotTime}. Mainnet epoch/block times are therefore now served, not
 *       stubbed.
 * </ul>
 *
 * @param slotTime the era-aware slot→POSIX-millis clock (ledger-conway {@link SlotTime})
 * @param epochToFirstSlot epoch → its first absolute slot ({@link EpochSlots#forNetwork})
 */
public record EpochTime(SlotTime slotTime, LongUnaryOperator epochToFirstSlot) {

  public EpochTime {
    Objects.requireNonNull(slotTime, "slotTime");
    Objects.requireNonNull(epochToFirstSlot, "epochToFirstSlot");
  }

  /**
   * The backward-compatible <b>uniform-slot</b> clock (task&nbsp;#21): {@code time(slot) =
   * systemStart + slot · slotLengthMillis}, i.e. a {@link SlotTime} with no Byron prefix ({@code
   * shelleyFirstSlot = 0}).
   */
  public EpochTime(Instant systemStart, long slotLengthMillis, LongUnaryOperator epochToFirstSlot) {
    this(uniformSlotTime(systemStart, slotLengthMillis), epochToFirstSlot);
  }

  /** A uniform (no-Byron-prefix) {@link SlotTime} at {@code slotLengthMillis} per slot. */
  private static SlotTime uniformSlotTime(Instant systemStart, long slotLengthMillis) {
    Objects.requireNonNull(systemStart, "systemStart");
    if (slotLengthMillis <= 0) {
      throw new IllegalArgumentException("slotLengthMillis must be > 0: " + slotLengthMillis);
    }
    // shelleyFirstSlot = 0 ⇒ the Byron segment is empty, so every slot uses slotLengthMillis. The
    // Byron slot length is set to the same value so the clock is strictly single-length.
    return new SlotTime(systemStart.toEpochMilli(), 0L, slotLengthMillis, slotLengthMillis);
  }

  /** The wall-clock time of an absolute {@code slot} — the begin-of-slot instant. */
  public Instant at(long slot) {
    return Instant.ofEpochMilli(slotTime.posixMillis(slot));
  }

  /** The wall-clock start of {@code epoch} = the instant of its first absolute slot. */
  public Instant startOf(long epoch) {
    return at(epochToFirstSlot.applyAsLong(epoch));
  }

  /**
   * The wall-clock end of {@code epoch} — the start of the next epoch ({@code startOf(epoch+1)}).
   */
  public Instant endOf(long epoch) {
    return startOf(Math.addExact(epoch, 1L));
  }

  /** The network's genesis system start (the chain's slot-0 wall-clock). */
  public Instant systemStart() {
    return Instant.ofEpochMilli(slotTime.systemStartMs());
  }

  /**
   * The steady-state (Shelley-onward) slot length in milliseconds — 1000 on every Cardano network;
   * for a uniform clock this is the single slot length. The Byron-prefix slot length (mainnet 20s)
   * lives on {@link #slotTime()}.
   */
  public long slotLengthMillis() {
    return slotTime.shelleySlotMs();
  }
}
