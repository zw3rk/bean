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

import java.util.function.LongSupplier;
import java.util.function.LongUnaryOperator;

/**
 * Throttle for the periodic settled-ledger checkpoint ({@code SettledLedgerCheckpointer.advanceTo}
 * in the {@code overlay-checkpoint} loop).
 *
 * <p>Each checkpoint serialises the whole mainnet ledger state into one {@code byte[]}. Doing that
 * every 60 s tick (whenever the settled tip moved one block) cost hundreds of MiB of garbage a
 * minute. The UTxO persist stays on the 60 s tick; only this write is throttled: it runs when
 * {@code -Dcardano.bean.ledger.checkpoint.intervalSec} (default {@value #DEFAULT_INTERVAL_SEC}) has
 * elapsed since the last successful run, or at once when the settled tip's epoch changed since it
 * (so an epoch boundary is checkpointed within a tick). The first call is always due. An interval
 * of {@code 0} or less keeps the legacy every-tick behaviour. The shutdown checkpoint is separate
 * and never throttled.
 *
 * <p>Used from the single {@code overlay-checkpoint} thread; not thread-safe.
 */
final class LedgerCheckpointThrottle {

  static final String INTERVAL_PROPERTY = "cardano.bean.ledger.checkpoint.intervalSec";
  static final long DEFAULT_INTERVAL_SEC = 1800;

  private final long intervalNanos;
  private final LongUnaryOperator slotToEpoch; // null: no epoch-boundary override
  private final LongSupplier nanoClock;
  private boolean everRan;
  private long lastRunNanos;
  private long lastRunEpoch = -1;

  LedgerCheckpointThrottle(
      long intervalSec, LongUnaryOperator slotToEpoch, LongSupplier nanoClock) {
    this.intervalNanos = intervalSec * 1_000_000_000L;
    this.slotToEpoch = slotToEpoch;
    this.nanoClock = nanoClock;
  }

  /** The interval from the system property, defaulting to {@value #DEFAULT_INTERVAL_SEC} s. */
  static long configuredIntervalSec() {
    String v = System.getProperty(INTERVAL_PROPERTY);
    if (v == null || v.isBlank()) {
      return DEFAULT_INTERVAL_SEC;
    }
    try {
      return Long.parseLong(v.trim());
    } catch (NumberFormatException e) {
      return DEFAULT_INTERVAL_SEC;
    }
  }

  /** Whether the checkpoint should run now; {@code settledSlot} is the settled (durable) tip. */
  boolean due(long settledSlot) {
    if (!everRan || intervalNanos <= 0) {
      return true;
    }
    if (nanoClock.getAsLong() - lastRunNanos >= intervalNanos) {
      return true;
    }
    return slotToEpoch != null
        && settledSlot >= 0
        && slotToEpoch.applyAsLong(settledSlot) != lastRunEpoch;
  }

  /** Record a completed checkpoint at {@code settledSlot}. */
  void ran(long settledSlot) {
    everRan = true;
    lastRunNanos = nanoClock.getAsLong();
    lastRunEpoch =
        slotToEpoch != null && settledSlot >= 0 ? slotToEpoch.applyAsLong(settledSlot) : -1;
  }
}
