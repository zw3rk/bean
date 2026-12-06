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
package com.zw3rk.bean.node.localclient;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * HC21 F4 counters: acquires the serving path answered through the tip-only path because the
 * past-point window lost the target ({@link PastPointResolver.Fallback}), by target, and past
 * points refused because the UTxO lost them. Exported by {@link PastPointMetrics}.
 */
final class PastPointFallbacks {

  /** The fallback targets, as the metric labels them. */
  static final List<String> TARGETS = List.of("volatile_tip", "immutable_tip", "specific_point");

  private static final AtomicLong VOLATILE_TIP = new AtomicLong();
  private static final AtomicLong IMMUTABLE_TIP = new AtomicLong();
  private static final AtomicLong SPECIFIC_POINT = new AtomicLong();

  /** Past points refused {@code PointTooOld} because the UTxO lost them. */
  static final AtomicLong lostRefused = new AtomicLong();

  /**
   * CN56: acquires the tip-only path refused {@code PointTooOld} for a slot below the tip. These
   * are the acquires past points ({@link LocalStateQueryDispatcher#PAST_POINTS_PROPERTY}) would
   * serve when the point is in the window, so the count is how often the default-off path answers
   * differently from the enabled one. Counted whatever the mode, with no resolver bound.
   */
  static final AtomicLong tipOnlyPastPointRefused = new AtomicLong();

  /**
   * CN57: {@code ImmutableTip} acquires the tip-only path refused {@code PointTooOld} (once a block
   * is adopted); past points serve the window anchor instead.
   */
  static final AtomicLong tipOnlyImmutableTipRefused = new AtomicLong();

  private PastPointFallbacks() {}

  /** Count one fallback acquire for {@code target}. */
  static void count(String target) {
    count(target, true);
  }

  /** The fallback count for {@code target}, incremented first when {@code add}. */
  static long count(String target, boolean add) {
    AtomicLong c =
        switch (target) {
          case "volatile_tip" -> VOLATILE_TIP;
          case "immutable_tip" -> IMMUTABLE_TIP;
          case "specific_point" -> SPECIFIC_POINT;
          default -> throw new IllegalArgumentException("unknown fallback target " + target);
        };
    return add ? c.incrementAndGet() : c.get();
  }
}
