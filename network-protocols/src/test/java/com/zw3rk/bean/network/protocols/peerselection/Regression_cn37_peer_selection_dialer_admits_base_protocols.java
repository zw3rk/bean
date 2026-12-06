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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** CN37: the peer-selection dialer speaks only handshake + PeerSharing, never the Leios ids. */
final class Regression_cn37_peer_selection_dialer_admits_base_protocols {

  /** CN37 (+): handshake and PeerSharing stay admitted. */
  @Test
  void handshakeAndPeerSharingAreAdmitted() {
    assertTrue(MuxConnectionManager.DIAL_PROTOCOLS.containsAll(java.util.Set.of(0, 10)));
  }

  /** CN37 (-, regression): ids 16-19 are not admitted on this bearer. */
  @Test
  void leiosIdsAreNotAdmitted() {
    for (int id = 16; id <= 19; id++) {
      assertFalse(MuxConnectionManager.DIAL_PROTOCOLS.contains(id), "id " + id);
    }
  }
}
