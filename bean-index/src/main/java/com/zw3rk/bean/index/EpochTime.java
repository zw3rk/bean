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

import java.time.Instant;
import java.util.Objects;
import java.util.function.LongUnaryOperator;

/**
 * The network's <b>epoch wall-clock</b> — the genesis-derived mapping from an epoch number to its
 * start/end {@link Instant}, backing the cardanoscan epoch {@code startTime}/{@code endTime} fields
 * (task&nbsp;#21). Parsed from a {@code shelley-genesis.json} by {@link
 * GenesisAccounting#parseEpochTime} and installed on the {@link LedgerAccountingProjection}, from
 * where the {@code ScanEpochApi} reshaper reads it.
 *
 * <p><b>Uniform-slot assumption.</b> Epoch {@code N} starts at {@code systemStart + firstSlot(N) ·
 * slotLength}. That is exact on the Shelley-genesis testnets (Preview / Preprod), whose slots run
 * at a single length from genesis. It is <em>not</em> exact on mainnet, whose Byron prefix uses 20s
 * slots before the 1s Shelley slots — the absolute slot count {@code firstSlot(N)} then mixes two
 * slot lengths, which this single {@code slotLength} cannot express. Mainnet epoch times therefore
 * stay stubbed (the wiring installs an {@code EpochTime} only for uniform-slot networks); a
 * Byron-prefix-aware epoch clock is a follow-up.
 *
 * @param systemStart the network's genesis system start (the chain's slot-0 wall-clock)
 * @param slotLengthMillis the slot length in milliseconds (Shelley: 1000)
 * @param epochToFirstSlot epoch → its first absolute slot ({@link EpochSlots#forNetwork})
 */
public record EpochTime(
    Instant systemStart, long slotLengthMillis, LongUnaryOperator epochToFirstSlot) {

  public EpochTime {
    Objects.requireNonNull(systemStart, "systemStart");
    Objects.requireNonNull(epochToFirstSlot, "epochToFirstSlot");
    if (slotLengthMillis <= 0) {
      throw new IllegalArgumentException("slotLengthMillis must be > 0: " + slotLengthMillis);
    }
  }

  /**
   * The wall-clock start of {@code epoch} = {@code systemStart + firstSlot(epoch) · slotLength}.
   */
  public Instant startOf(long epoch) {
    long firstSlot = epochToFirstSlot.applyAsLong(epoch);
    return systemStart.plusMillis(Math.multiplyExact(firstSlot, slotLengthMillis));
  }

  /**
   * The wall-clock end of {@code epoch} — the start of the next epoch ({@code startOf(epoch+1)}).
   */
  public Instant endOf(long epoch) {
    return startOf(Math.addExact(epoch, 1L));
  }
}
