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

/**
 * A per-peer quality score the {@link PeerSelectionPolicy#byQuality} policy ranks by — <b>higher is
 * healthier</b> (more worth keeping/promoting). It collapses the upstream's separate per-purpose
 * weightings (hot-demote by {@code upstreamyness + fetchynessBlocks}, warm-demote favouring tepid,
 * forget favouring failures; {@code Diffusion/Policies.hs}) into one number, so the policy just
 * takes the lowest-quality peers to remove and the highest to add.
 */
public interface PeerMetrics {

  /** The peer's quality (higher = healthier). Unknown peers should score neutral (0). */
  double quality(PeerAddress peer);

  /** No information — every peer is equal (the policy then degenerates to the stable order). */
  PeerMetrics NEUTRAL = peer -> 0.0;
}
