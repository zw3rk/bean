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
 * Whether — and when — the Praos VRF tiebreak is consulted when two chains have equal length.
 * Mirrors upstream {@code VRFTiebreakerFlavor} (ouroboros-consensus {@code
 * Ouroboros.Consensus.Protocol.Praos.Common}); see lode/research/consensus/chain-selection.md §5.
 *
 * <ul>
 *   <li>{@link Unrestricted} — always compare the VRF tiebreak. The behaviour of all eras
 *       <em>before</em> Conway. bean does not implement pre-Conway eras; this exists only so the
 *       comparator is complete and testable.
 *   <li>{@link Restricted} — compare the VRF tiebreak only when the tips' slots differ by at most
 *       {@code maxDistSlots}. Beyond that the same-length chains are equally preferable (keep the
 *       current one). Conway-and-later uses {@code RestrictedVRFTiebreaker 5} ({@link #CONWAY}).
 * </ul>
 */
public sealed interface VrfTiebreakerFlavor
    permits VrfTiebreakerFlavor.Unrestricted, VrfTiebreakerFlavor.Restricted {

  /** Always compare the VRF tiebreak (pre-Conway behaviour). */
  record Unrestricted() implements VrfTiebreakerFlavor {}

  /** Compare the VRF tiebreak only when the slot distance is at most {@code maxDistSlots}. */
  record Restricted(long maxDistSlots) implements VrfTiebreakerFlavor {
    public Restricted {
      if (maxDistSlots < 0) {
        throw new IllegalArgumentException("maxDistSlots must be non-negative: " + maxDistSlots);
      }
    }
  }

  /**
   * The deployed Conway-and-later flavor: {@code RestrictedVRFTiebreaker 5}. The "5 slots" is the
   * usual maximum-propagation-delay value (upstream {@code mkShelleyBlockConfig}).
   */
  Restricted CONWAY = new Restricted(5);
}
