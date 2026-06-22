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
import java.util.List;

/**
 * An established connection to a peer, as handled by the {@link PeerSelectionDriver}. The lifecycle
 * mirrors the governor's transitions: a fresh connection is <em>warm</em>; {@link #activate()}
 * starts the heavy protocols (warm→hot) and {@link #deactivate()} stops them (hot→warm); {@link
 * #close()} tears it down (→cold). {@link #sharePeers(int)} runs the PeerSharing mini-protocol over
 * this connection to discover more peers.
 *
 * <p>{@code activate}/{@code deactivate} are hooks: starting/stopping ChainSync + BlockFetch on the
 * connection is the follower's responsibility, attached here when the consensus follow path is
 * wired in (a documented seam). A connection manager that only does discovery may leave them
 * no-ops.
 */
public interface PeerConnection {

  /** The peer this connection is to. */
  PeerAddress peer();

  /** Start the heavy protocols (ChainSync + BlockFetch) — warm → hot. */
  void activate();

  /** Stop the heavy protocols — hot → warm. */
  void deactivate();

  /** Request up to {@code amount} more peer addresses over the PeerSharing mini-protocol. */
  List<PeerAddress> sharePeers(int amount);

  /** Tear the connection down — established → cold. */
  void close();

  /**
   * Whether this connection is still usable. Default {@code true} — connections the loop fully
   * controls never drop unobserved. A connection that can drop <em>on its own</em> (e.g. a capture
   * follow whose peer disconnects) overrides this to report {@code false} once it has, so the
   * control loop reaps it (frees the established/active slot + records a failure) instead of
   * leaving a zombie until the next failed interaction.
   */
  default boolean isAlive() {
    return true;
  }

  /**
   * Whether this peer agreed to PeerSharing in the handshake. Default {@code true}. A connection
   * manager that negotiates PeerSharing per-peer overrides this to {@code false} when the peer did
   * not enable it — so the loop does not ask it for peers (an unexpected PeerSharing request makes
   * many peers reset the whole connection).
   */
  default boolean isPeerSharingCapable() {
    return true;
  }
}
