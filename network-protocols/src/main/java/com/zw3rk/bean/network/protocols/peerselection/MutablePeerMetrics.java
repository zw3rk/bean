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
 * PeerSelectionPolicy#byQuality}: connection failures (a failing peer is worse) and the tepid flag
 * (a peer just demoted hot→warm is a worse re-promotion/keep candidate). Block-level metrics
 * ({@code upstreamyness}/{@code fetchynessBlocks}) come from the consensus follow path and are a
 * documented future input — until then those peers score equal and the stable order breaks ties.
 *
 * <p>Backed by concurrent maps so the control loop can update it freely; quality combines the
 * signals into a single non-positive score (0 = pristine, more negative = worse).
 */
public final class MutablePeerMetrics implements PeerMetrics {

  /** Quality lost per connection failure. */
  public static final double FAIL_WEIGHT = 1.0;

  /** Quality lost while a peer is flagged tepid (recently demoted) — ½ a failure. */
  public static final double TEPID_WEIGHT = 0.5;

  private final Map<PeerAddress, Integer> failures = new ConcurrentHashMap<>();
  private final Set<PeerAddress> tepid = ConcurrentHashMap.newKeySet();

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

  @Override
  public double quality(PeerAddress peer) {
    return -FAIL_WEIGHT * failures.getOrDefault(peer, 0)
        - (tepid.contains(peer) ? TEPID_WEIGHT : 0);
  }
}
