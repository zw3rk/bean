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

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The peer-selection layer's own observations of peer quality, feeding {@link
 * PeerSelectionPolicy#byQuality}: connection failures (a failing peer is worse), the tepid flag (a
 * peer just demoted hot→warm is a worse re-promotion/keep candidate), and — the realised {@code
 * upstreamyness} input — <b>delivery recency</b>: a peer that recently served us a fresh tip/block
 * is a better keep candidate (the "keep the fast peers" signal). Delivery is a decaying
 * <em>bonus</em> ({@link #markServed}); it lapses after {@link #DELIVER_WINDOW_NANOS} unless the
 * peer keeps delivering, so a once-fast-then-quiet peer drifts back to neutral and is eligible for
 * churn.
 *
 * <p>Backed by concurrent maps so the control loop + the capture/follow path can update it freely
 * (the follow marks served on a fresh tip; the loop marks failures/tepid). Quality combines the
 * signals: failures/tepid are non-positive, delivery a small positive — so failures still dominate
 * (a recently-served but failing peer ranks below a pristine one), but among healthy peers the
 * recent deliverers win.
 */
public final class MutablePeerMetrics implements PeerMetrics {

  /** Quality lost per connection failure. */
  public static final double FAIL_WEIGHT = 1.0;

  /** Quality lost while a peer is flagged tepid (recently demoted) — ½ a failure. */
  public static final double TEPID_WEIGHT = 0.5;

  /**
   * Quality gained while a peer is a recent deliverer — ¼ a failure (never outweighs a failure).
   */
  public static final double DELIVER_WEIGHT = 0.25;

  /** How long a delivery keeps its bonus before lapsing to neutral (90 s). */
  public static final long DELIVER_WINDOW_NANOS = 90_000_000_000L;

  /**
   * Size past which lapsed delivery stamps are pruned — bounds memory against churned deliverers.
   */
  private static final int MAX_SERVED_ENTRIES = 1024;

  private final Map<PeerAddress, Integer> failures = new ConcurrentHashMap<>();
  private final Set<PeerAddress> tepid = ConcurrentHashMap.newKeySet();
  private final Map<PeerAddress, Long> lastServedNanos = new ConcurrentHashMap<>();

  public void recordFailure(PeerAddress peer) {
    failures.merge(peer, 1, Integer::sum);
  }

  public void clearFailures(PeerAddress peer) {
    failures.remove(peer);
  }

  public void markTepid(PeerAddress peer) {
    tepid.add(peer);
  }

  public void clearTepid(PeerAddress peer) {
    tepid.remove(peer);
  }

  /** Record that {@code peer} just delivered a fresh tip/block — a decaying quality bonus. */
  public void markServed(PeerAddress peer) {
    long now = System.nanoTime();
    lastServedNanos.put(peer, now);
    // Bound memory: drop stamps whose bonus has already lapsed (they no longer affect quality) once
    // the map grows past the cap — so a long churn of distinct deliverers cannot accumulate.
    if (lastServedNanos.size() > MAX_SERVED_ENTRIES) {
      lastServedNanos.entrySet().removeIf(e -> now - e.getValue() >= DELIVER_WINDOW_NANOS);
    }
  }

  @Override
  public double quality(PeerAddress peer) {
    return qualityAt(peer, System.nanoTime());
  }

  /** Quality at an explicit {@code nowNanos} — the decay seam (package-private for tests). */
  double qualityAt(PeerAddress peer, long nowNanos) {
    double q =
        -FAIL_WEIGHT * failures.getOrDefault(peer, 0) - (tepid.contains(peer) ? TEPID_WEIGHT : 0);
    Long served = lastServedNanos.get(peer);
    if (served != null && nowNanos - served < DELIVER_WINDOW_NANOS) {
      q += DELIVER_WEIGHT; // a recent deliverer ranks above an equal-but-quiet peer
    }
    return q;
  }
}
