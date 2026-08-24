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
package com.zw3rk.bean.consensus;

/**
 * The slot↔epoch mapping a chain uses — abstracted so consensus code (e.g. {@link
 * GenesisVrfReplay}) can reconstruct epoch boundaries on any network without depending on the node
 * layer's richer {@code EpochSchedule}. A Byron-prefix network (preprod/mainnet) has shorter Byron
 * epochs before Shelley, so {@code slot/epochLength} is wrong; node-app's {@code EpochSchedule}
 * implements this with the correct offset. {@link #uniform(long)} covers the no-Byron case
 * (Preview, devnets) where epochs are a fixed length from slot 0.
 */
public interface EpochBoundaries {

  /** The epoch the given absolute slot falls in. */
  long epochOf(long slot);

  /** The first absolute slot of {@code epoch} (the inverse of {@link #epochOf} at a boundary). */
  long firstSlotOf(long epoch);

  /**
   * A schedule with fixed-length epochs starting at slot 0 — a chain with no Byron prefix (it
   * begins in a Shelley-based era at epoch 0, like Preview).
   */
  static EpochBoundaries uniform(long epochLength) {
    // C-MED-02: epochLength comes from shelley-genesis.json — untrusted config. A zero (or
    // negative) length must fail fast here, at construction, not as an ArithmeticException
    // (divide by zero) on the follow/forge thread the first time epochOf is called.
    if (epochLength <= 0) {
      throw new IllegalArgumentException("epochLength must be > 0, got " + epochLength);
    }
    return new EpochBoundaries() {
      @Override
      public long epochOf(long slot) {
        return slot / epochLength;
      }

      @Override
      public long firstSlotOf(long epoch) {
        return epoch * epochLength;
      }
    };
  }
}
