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
 * An action the {@link PeerSelectionGovernor} decides to take to move the peer sets toward the
 * {@link PeerSelectionTargets}. Mirrors the governor's promotion/demotion guards
 * (ouroboros-network@1671947b). A driver turns each into the corresponding connection-manager
 * operation (establish / activate / deactivate / close) or a PeerSharing request; this enum is the
 * pure decision output, decoupled from the I/O.
 */
public sealed interface PeerSelectionAction
    permits PeerSelectionAction.PromoteCold,
        PeerSelectionAction.PromoteWarm,
        PeerSelectionAction.DemoteHot,
        PeerSelectionAction.DemoteWarm,
        PeerSelectionAction.ForgetCold,
        PeerSelectionAction.RequestPeerShare {

  /** Establish connections to these cold peers (cold→warm), to reach the established target. */
  record PromoteCold(Set<PeerAddress> peers) implements PeerSelectionAction {
    public PromoteCold {
      peers = Set.copyOf(peers);
    }
  }

  /** Activate the heavy protocols on these warm peers (warm→hot), to reach the active target. */
  record PromoteWarm(Set<PeerAddress> peers) implements PeerSelectionAction {
    public PromoteWarm {
      peers = Set.copyOf(peers);
    }
  }

  /** Deactivate these hot peers (hot→warm), because the active set is over target. */
  record DemoteHot(Set<PeerAddress> peers) implements PeerSelectionAction {
    public DemoteHot {
      peers = Set.copyOf(peers);
    }
  }

  /** Close connections to these warm peers (warm→cold), because established is over target. */
  record DemoteWarm(Set<PeerAddress> peers) implements PeerSelectionAction {
    public DemoteWarm {
      peers = Set.copyOf(peers);
    }
  }

  /** Forget these cold peers (drop from known), because known is over target. */
  record ForgetCold(Set<PeerAddress> peers) implements PeerSelectionAction {
    public ForgetCold {
      peers = Set.copyOf(peers);
    }
  }

  /**
   * Ask established peers (via the PeerSharing mini-protocol) for up to {@code amount} more peer
   * addresses, because the known set is below target. {@code amount} is a word8 (≤255).
   */
  record RequestPeerShare(int amount) implements PeerSelectionAction {
    public RequestPeerShare {
      if (amount < 0 || amount > 255) {
        throw new IllegalArgumentException(
            "peer-share amount out of word8 range [0,255]: " + amount);
      }
    }
  }
}
