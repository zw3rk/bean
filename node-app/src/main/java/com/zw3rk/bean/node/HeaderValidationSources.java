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

import com.zw3rk.bean.consensus.leios.LeiosParams;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import java.util.function.LongUnaryOperator;

/**
 * The shared stateless resolution behind {@link PeerHeaderValidator} and {@link HeaderMonitor}'s
 * per-slot lookups: the HDR27-1 header-size bound, the LF4 Leios parameters, and the CON-2
 * wall-clock slot. Both classes delegate their same-named private methods here, so the fail-open
 * sentinels (0, null, {@code Long.MIN_VALUE}) and the exact evaluation order stay identical
 * wherever they are read.
 */
final class HeaderValidationSources {

  private HeaderValidationSources() {}

  /**
   * HDR27-1: the header-size bound in force at {@code slot}, or 0 when unknown/unreadable. A
   * per-slot schedule takes precedence over the flat bound; an unreadable schedule never refuses an
   * honest header.
   */
  static long maxBlockHeaderSizeAt(
      long slot, LongUnaryOperator maxBlockHeaderSizeAt, LongSupplier maxBlockHeaderSize) {
    if (maxBlockHeaderSizeAt != null) {
      try {
        return maxBlockHeaderSizeAt.applyAsLong(slot);
      } catch (RuntimeException unavailable) {
        return 0L; // an unreadable schedule never refuses an honest header
      }
    }
    if (maxBlockHeaderSize == null) {
      return 0L;
    }
    try {
      return maxBlockHeaderSize.getAsLong();
    } catch (RuntimeException unavailable) {
      return 0L; // an unreadable source never refuses an honest header
    }
  }

  /**
   * The Leios parameters in force at {@code slot}, or {@code null} when none can be had. Judged as
   * unknown parameters: refused, never admitted unjudged.
   */
  static LeiosParams leiosParamsAt(
      long slot, LongFunction<LeiosParams> leiosSchedule, LongUnaryOperator epochOfSlot) {
    if (leiosSchedule == null) {
      return null;
    }
    try {
      return leiosSchedule.apply(epochOfSlot.applyAsLong(slot));
    } catch (RuntimeException unavailable) {
      return null; // judged as unknown parameters: refused, never admitted unjudged
    }
  }

  /** The wall-clock slot, or {@code < 0} when unknown (CON-2 fails open). */
  static long wallClockSlot(LongSupplier currentWallSlot) {
    if (currentWallSlot == null) {
      return Long.MIN_VALUE;
    }
    try {
      return currentWallSlot.getAsLong();
    } catch (RuntimeException unavailable) {
      return Long.MIN_VALUE;
    }
  }
}
