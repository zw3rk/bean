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
import java.util.Set;

/**
 * Immutable snapshot of the peer-selection governor's peer sets. Mirrors the essential {@code
 * PeerSelectionState} (ouroboros-network@1671947b, {@code PeerSelection/Governor/Types.hs}): peers
 * are held as <b>nested sets</b> {@code active ⊆ established ⊆ known}, from which the per-peer
 * {@link PeerStatus} is derived ({@code cold = known\established}, {@code warm =
 * established\active}, {@code hot = active}). {@code localRoots} are configured peers the governor
 * never demotes or forgets. The {@link InProgress} sets record peers a job is currently acting on,
 * so the decision core does not double-act on them ({@code numToAct = target − current −
 * inProgress}).
 *
 * <p>The connectable peer identity is {@link PeerAddress} (an IPv4/IPv6 socket address); a
 * domain/SRV relay becomes one only after DNS resolution (the ledger-peer seam). Quality weighting
 * (tepid / failure count / peer metrics) and the connect back-off window are policy/driver concerns
 * layered on top — see {@link PeerSelectionPolicy} and {@code peer-selection-governor.md}.
 */
public record PeerSelectionState(
    Set<PeerAddress> known,
    Set<PeerAddress> established,
    Set<PeerAddress> active,
    Set<PeerAddress> localRoots,
    InProgress inProgress) {

  /** Peers a governor job is currently transitioning — excluded from fresh decisions. */
  public record InProgress(
      Set<PeerAddress> promoteCold,
      Set<PeerAddress> promoteWarm,
      Set<PeerAddress> demoteHot,
      Set<PeerAddress> demoteWarm) {

    public InProgress {
      promoteCold = Set.copyOf(promoteCold);
      promoteWarm = Set.copyOf(promoteWarm);
      demoteHot = Set.copyOf(demoteHot);
      demoteWarm = Set.copyOf(demoteWarm);
    }

    /** No job in progress. */
    public static InProgress none() {
      return new InProgress(Set.of(), Set.of(), Set.of(), Set.of());
    }
  }

  public PeerSelectionState {
    known = Set.copyOf(known);
    established = Set.copyOf(established);
    active = Set.copyOf(active);
    localRoots = Set.copyOf(localRoots);
    if (!known.containsAll(established)) {
      throw new IllegalArgumentException("established peers must be a subset of known");
    }
    if (!established.containsAll(active)) {
      throw new IllegalArgumentException("active peers must be a subset of established");
    }
    if (!known.containsAll(localRoots)) {
      throw new IllegalArgumentException("local-root peers must be a subset of known");
    }
  }

  /**
   * A state with the given sets, no local roots and no jobs in progress (test/bootstrap helper).
   */
  public static PeerSelectionState of(
      Set<PeerAddress> known, Set<PeerAddress> established, Set<PeerAddress> active) {
    return new PeerSelectionState(known, established, active, Set.of(), InProgress.none());
  }

  /** Empty governor state. */
  public static PeerSelectionState empty() {
    return of(Set.of(), Set.of(), Set.of());
  }

  /** This state with {@code localRoots} set. */
  public PeerSelectionState withLocalRoots(Set<PeerAddress> roots) {
    return new PeerSelectionState(known, established, active, roots, inProgress);
  }

  /** This state with the in-progress sets set. */
  public PeerSelectionState withInProgress(InProgress jobs) {
    return new PeerSelectionState(known, established, active, localRoots, jobs);
  }

  /** Cold peers: known but not connected. */
  public Set<PeerAddress> cold() {
    return minus(known, established);
  }

  /** Warm peers: established (connected) but not active. */
  public Set<PeerAddress> warm() {
    return minus(established, active);
  }

  /** Hot peers: active (heavy protocols running). */
  public Set<PeerAddress> hot() {
    return active;
  }

  /** The derived status of {@code peer}, or {@link PeerStatus#COLD} if not connected/unknown. */
  public PeerStatus status(PeerAddress peer) {
    if (active.contains(peer)) {
      return PeerStatus.HOT;
    }
    if (established.contains(peer)) {
      return PeerStatus.WARM;
    }
    return PeerStatus.COLD;
  }

  /** {@code a \ b} as an immutable set. */
  static Set<PeerAddress> minus(Set<PeerAddress> a, Set<PeerAddress> b) {
    return a.stream()
        .filter(x -> !b.contains(x))
        .collect(java.util.stream.Collectors.toUnmodifiableSet());
  }
}
