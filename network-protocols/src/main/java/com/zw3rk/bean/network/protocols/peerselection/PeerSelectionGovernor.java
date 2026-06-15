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
import java.util.Optional;
import java.util.Set;

/**
 * The peer-selection governor's <b>pure decision core</b>: given the current {@link
 * PeerSelectionState} and {@link PeerSelectionTargets}, decide the single next action that moves
 * the peer sets toward target. Mirrors the governor's guard composition
 * (ouroboros-network@1671947b, {@code PeerSelection/Governor/*.hs}).
 *
 * <p>The real governor races a monoid of guards via STM and acts on whichever fires first; we model
 * that as a deterministic <b>priority order</b> returning at most one action per tick (the driver
 * applies it, then re-decides — the same converge-over-ticks loop). Order: <b>shed excess → fill
 * from known → discover last</b> — above-active (deactivate) → above-established (close) →
 * above-known (forget) → below-established (connect) → below-active (activate) → below-known
 * (peer-share). Discovery is intentionally last: with strict priority it must not starve connection
 * work (the upstream races, so its textual order is not a strict priority); shedding before filling
 * is causally correct (deactivate before close, establish before activate). The universal count is
 * {@code numToAct = target − current − inProgress}; local roots are never demoted or forgotten.
 *
 * <p>The {@link PeerSelectionPolicy.Pick} direction passed at each site says whether the action
 * adds peers (promotion → take the {@code BEST}) or removes them (demotion/forget → take the {@code
 * WORST}); {@link PeerSelectionPolicy#byQuality} ranks by {@link PeerMetrics}. Deferred (driver/
 * later-slice concerns, documented in {@code peer-selection-governor.md}): the connect back-off
 * window, block-level peer metrics (upstreamyness/fetchyness, from the follower), the big-ledger
 * promotion track, bootstrap/Genesis regimes, and the async connection-manager jobs themselves.
 */
public final class PeerSelectionGovernor {

  private PeerSelectionGovernor() {}

  /** Decide the next action, or empty if the peer sets are within target (quiescent). */
  public static Optional<PeerSelectionAction> decide(
      PeerSelectionState s, PeerSelectionTargets t, PeerSelectionPolicy policy) {
    PeerSelectionState.InProgress ip = s.inProgress();
    int known = s.known().size();
    int established = s.established().size();
    int active = s.active().size();

    // --- shed excess (top down: deactivate before close before forget) ---

    // 1. Above active target → demote hot → warm (deactivate). Never local roots.
    if (active > t.active()) {
      Set<PeerAddress> candidates =
          PeerSelectionState.minus(
              PeerSelectionState.minus(s.active(), s.localRoots()), ip.demoteHot());
      int numToDemote = Math.min(active - t.active() - ip.demoteHot().size(), candidates.size());
      if (numToDemote > 0) {
        Set<PeerAddress> pick =
            policy.pick(PeerSelectionPolicy.Pick.WORST, candidates, numToDemote);
        if (!pick.isEmpty()) {
          return Optional.of(new PeerSelectionAction.DemoteHot(pick));
        }
      }
    }

    // 2. Above established target → demote warm → cold (close). Never local roots / non-warm.
    if (established > t.established()) {
      Set<PeerAddress> candidates =
          PeerSelectionState.minus(
              PeerSelectionState.minus(
                  PeerSelectionState.minus(s.warm(), s.localRoots()), ip.demoteWarm()),
              ip.promoteWarm());
      int numToDemote =
          Math.min(established - t.established() - ip.demoteWarm().size(), candidates.size());
      if (numToDemote > 0) {
        Set<PeerAddress> pick =
            policy.pick(PeerSelectionPolicy.Pick.WORST, candidates, numToDemote);
        if (!pick.isEmpty()) {
          return Optional.of(new PeerSelectionAction.DemoteWarm(pick));
        }
      }
    }

    // 3. Above known target (and cold peers exist) → forget excess cold peers.
    if (known > t.known() && known > established) {
      Set<PeerAddress> candidates =
          PeerSelectionState.minus(
              PeerSelectionState.minus(s.cold(), s.localRoots()), ip.promoteCold());
      int numToForget = Math.min(known - t.known(), candidates.size());
      Set<PeerAddress> pick = policy.pick(PeerSelectionPolicy.Pick.WORST, candidates, numToForget);
      if (!pick.isEmpty()) {
        return Optional.of(new PeerSelectionAction.ForgetCold(pick));
      }
    }

    // --- fill from the known set (bottom up: establish before activate) ---

    // 4. Below established target → promote cold → warm (establish connections).
    int promoteColdNeeded = t.established() - established - ip.promoteCold().size();
    if (promoteColdNeeded > 0) {
      Set<PeerAddress> candidates = PeerSelectionState.minus(s.cold(), ip.promoteCold());
      Set<PeerAddress> pick =
          policy.pick(
              PeerSelectionPolicy.Pick.BEST,
              candidates,
              Math.min(promoteColdNeeded, candidates.size()));
      if (!pick.isEmpty()) {
        return Optional.of(new PeerSelectionAction.PromoteCold(pick));
      }
    }

    // 5. Below active target → promote warm → hot (activate heavy protocols).
    int promoteWarmNeeded = t.active() - active - ip.promoteWarm().size();
    if (promoteWarmNeeded > 0) {
      Set<PeerAddress> candidates =
          PeerSelectionState.minus(
              PeerSelectionState.minus(s.warm(), ip.promoteWarm()), ip.demoteWarm());
      Set<PeerAddress> pick =
          policy.pick(
              PeerSelectionPolicy.Pick.BEST,
              candidates,
              Math.min(promoteWarmNeeded, candidates.size()));
      if (!pick.isEmpty()) {
        return Optional.of(new PeerSelectionAction.PromoteWarm(pick));
      }
    }

    // --- discover last (so it never starves connection work) ---

    // 6. Below known target → ask established peers (PeerSharing) for more. Needs someone to ask.
    if (known < t.known() && !s.established().isEmpty()) {
      int amount = Math.min(255, t.known() - known);
      return Optional.of(new PeerSelectionAction.RequestPeerShare(amount));
    }

    return Optional.empty(); // within target — nothing to do
  }
}
