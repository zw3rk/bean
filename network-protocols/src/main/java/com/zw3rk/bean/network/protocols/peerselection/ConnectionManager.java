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

/**
 * Establishes outbound connections for the {@link PeerSelectionDriver} — the seam between the pure
 * governor and the network. {@link #connect(PeerAddress)} performs the cold→warm transition (open a
 * bearer + negotiate the handshake); an empty result means the establishment failed (the driver
 * applies a bounded retry then forgets the peer).
 *
 * <p>Implementations: {@link MuxConnectionManager} (real — mux + N2N handshake + PeerSharing), or a
 * fake for testing the driver's logic without sockets.
 */
public interface ConnectionManager {

  /** Establish a connection to {@code peer}, or empty if it could not be established. */
  Optional<PeerConnection> connect(PeerAddress peer);
}
