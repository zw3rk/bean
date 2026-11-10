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
package com.zw3rk.bean.network.protocols.chainsync;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Upstream's per-state ChainSync timeouts for a peer the operator did not configure (ZD222).
 *
 * <p><b>Upstream.</b> ouroboros-network {@code protocols/lib/Ouroboros/Network/Protocol/ChainSync/
 * Codec.hs:55-62} at {@code d6596cfb5}: {@code StCanAwait} 10 s (a peer owing a reply that is
 * either a Roll* or an AwaitReply), {@code StMustReply} a random 601..911 s (the peer said it is
 * at its tip and owes the next block; was 135..269 s, widened because the false-positive rate is
 * "less than once a decade"), {@code StIntersect} 10 s. Trustable peers (configured roots) have no
 * timeout. The random draw per wait spreads the disconnects of peers that went quiet together.
 *
 * <p>This reverses the 2026-08-18 decision BEAN-AR-20260818-16, which left the post-AwaitReply
 * wait unbounded because a blanket deadline "would disconnect honest idle peers"; the owner
 * adopted upstream's ranges on 2026-11-10 (keepalive and the p2p governor make a false positive at
 * 601..911 s negligible).
 *
 * <p>Knobs (read at each use): {@code -Dcardano.bean.chainsync.timeouts=off} restores the
 * unbounded post-AwaitReply wait everywhere (the kill switch); {@code
 * -Dcardano.bean.chainsync.canAwaitMs} (default 10000), {@code
 * -Dcardano.bean.chainsync.mustReplyMinMs} (601000) and {@code
 * -Dcardano.bean.chainsync.mustReplyMaxMs} (911000).
 */
public final class ChainSyncTimeouts {

  public static final String PROP_SWITCH = "cardano.bean.chainsync.timeouts";
  public static final String PROP_CAN_AWAIT_MS = "cardano.bean.chainsync.canAwaitMs";
  public static final String PROP_MUST_REPLY_MIN_MS = "cardano.bean.chainsync.mustReplyMinMs";
  public static final String PROP_MUST_REPLY_MAX_MS = "cardano.bean.chainsync.mustReplyMaxMs";

  private static final long UPSTREAM_CAN_AWAIT_MS = 10_000;
  private static final long UPSTREAM_MUST_REPLY_MIN_MS = 601_000;
  private static final long UPSTREAM_MUST_REPLY_MAX_MS = 911_000;

  private final long canAwaitNanos;
  private final long mustReplyMinNanos;
  private final long mustReplyMaxNanos;

  private ChainSyncTimeouts(long canAwaitNanos, long mustReplyMinNanos, long mustReplyMaxNanos) {
    if (canAwaitNanos < 1 || mustReplyMinNanos < 1 || mustReplyMaxNanos < mustReplyMinNanos) {
      throw new IllegalArgumentException(
          "chain-sync timeouts must be positive with mustReplyMin <= mustReplyMax");
    }
    this.canAwaitNanos = canAwaitNanos;
    this.mustReplyMinNanos = mustReplyMinNanos;
    this.mustReplyMaxNanos = mustReplyMaxNanos;
  }

  /** Explicit values (tests, and callers with their own budgets). */
  public static ChainSyncTimeouts of(
      long canAwaitNanos, long mustReplyMinNanos, long mustReplyMaxNanos) {
    return new ChainSyncTimeouts(canAwaitNanos, mustReplyMinNanos, mustReplyMaxNanos);
  }

  /** Whether the per-state timeouts apply at all ({@code -D...timeouts=off} turns them off). */
  public static boolean enabled() {
    return !"off".equalsIgnoreCase(System.getProperty(PROP_SWITCH, "on"));
  }

  /** Upstream's ranges, overridable by the {@code -D} knobs; a malformed knob keeps the default. */
  public static ChainSyncTimeouts upstream() {
    long can = millis(PROP_CAN_AWAIT_MS, UPSTREAM_CAN_AWAIT_MS);
    long min = millis(PROP_MUST_REPLY_MIN_MS, UPSTREAM_MUST_REPLY_MIN_MS);
    long max = millis(PROP_MUST_REPLY_MAX_MS, UPSTREAM_MUST_REPLY_MAX_MS);
    if (max < min) {
      min = UPSTREAM_MUST_REPLY_MIN_MS;
      max = UPSTREAM_MUST_REPLY_MAX_MS;
    }
    return new ChainSyncTimeouts(
        TimeUnit.MILLISECONDS.toNanos(can),
        TimeUnit.MILLISECONDS.toNanos(min),
        TimeUnit.MILLISECONDS.toNanos(max));
  }

  private static long millis(String property, long fallback) {
    try {
      long v = Long.parseLong(System.getProperty(property, "").trim());
      return v > 0 ? v : fallback;
    } catch (NumberFormatException unset) {
      return fallback;
    }
  }

  /** {@code StCanAwait} / {@code StIntersect}: a reply the peer owes at once. */
  public long canAwaitNanos() {
    return canAwaitNanos;
  }

  /** {@code StMustReply}: a fresh random draw in [min, max] for each wait. */
  public long mustReplyNanos() {
    return mustReplyMinNanos == mustReplyMaxNanos
        ? mustReplyMinNanos
        : ThreadLocalRandom.current().nextLong(mustReplyMinNanos, mustReplyMaxNanos + 1);
  }
}
