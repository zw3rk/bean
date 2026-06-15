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

/**
 * The status of a peer in the peer-selection governor. Mirrors {@code PeerStatus}
 * (ouroboros-network@1671947b, {@code PeerSelection/Types.hs}). Operationally the governor holds
 * peers as nested sets ({@code active ⊆ established ⊆ known}; see {@link PeerSelectionState}); this
 * enum is the derived per-peer view.
 */
public enum PeerStatus {
  /** Known address, no connection — eligible for cold→warm promotion. */
  COLD,
  /** Logically cold but the connection is still being torn down (a clean demotion in progress). */
  COOLING,
  /** Connected; only lightweight protocols run (KeepAlive, PeerSharing) — RTT measured here. */
  WARM,
  /** Warm plus the heavy protocols active (ChainSync + BlockFetch) — a fully-participating peer. */
  HOT
}
