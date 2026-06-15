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
package com.zw3rk.bean.network.protocols.peerselection;

import java.time.Duration;

/**
 * Churn: the governor's eclipse-resistance mechanism. Mirrors {@code PeerSelection/Churn.hs}
 * (ouroboros-network@1671947b). Churn does <b>not</b> demote peers directly — each cycle it
 * <em>lowers</em> a tier's target (so the normal {@code aboveTarget} guards evict the worst peers),
 * then <em>restores</em> it (so the {@code belowTarget} guards re-fill from the wider known set).
 * Continuously rotating a fraction of peers stops a node getting permanently stuck on a bad or
 * adversarial peer set.
 *
 * <p>The per-step decrease is <b>20% of the current target, but at least 1</b> ({@link
 * #decreaseWithMin}), and the drop of an upper tier feeds the lower tier as its minimum decrease,
 * so eviction propagates consistently active→established→known ({@link #reduce}).
 */
public final class Churn {

  private Churn() {}

  /** Steady-state (caught-up Praos) churn interval — ~55 min. */
  public static final Duration DEADLINE_INTERVAL = Duration.ofSeconds(3300);

  /** Bulk-sync / Genesis churn interval — 15 min. */
  public static final Duration BULK_INTERVAL = Duration.ofSeconds(900);

  /** Max added timing fuzz for the deadline interval, so peers do not churn in lockstep. */
  public static final Duration DEADLINE_MAX_FUZZ = Duration.ofSeconds(600);

  /** Max added timing fuzz for the bulk interval. */
  public static final Duration BULK_MAX_FUZZ = Duration.ofSeconds(60);

  /**
   * Decrease {@code value} by 20% (rounding down), but by at least {@code minDecrease} (and always
   * at least 1), never below 0. {@code decreaseWithMin u v = max 0 (v − max u (max 1 (v `div`
   * 5)))}.
   */
  public static int decreaseWithMin(int minDecrease, int value) {
    int step = Math.max(minDecrease, Math.max(1, value / 5));
    return Math.max(0, value - step);
  }

  /** Decrease {@code value} by 20% (≥1), never below 0 — the no-propagation case. */
  public static int decrease(int value) {
    return decreaseWithMin(1, value);
  }

  /**
   * One churn step's reduced targets: drop {@code active}, then {@code established} (by at least
   * the active drop), then {@code known} (by at least the established drop) — the downward
   * propagation the Haskell churn applies. The big-ledger trio is left unchanged here (its own
   * churn track is deferred). The governor's {@code aboveTarget} guards then demote/forget down to
   * these reduced targets; restoring the original targets afterwards re-fills with fresh peers.
   */
  public static PeerSelectionTargets reduce(PeerSelectionTargets t) {
    int newActive = decreaseWithMin(1, t.active());
    int activeDrop = t.active() - newActive;
    int newEstablished = decreaseWithMin(activeDrop, t.established());
    int establishedDrop = t.established() - newEstablished;
    int newKnown = decreaseWithMin(establishedDrop, t.known());
    return t.withActive(newActive).withEstablished(newEstablished).withKnown(newKnown);
  }
}
