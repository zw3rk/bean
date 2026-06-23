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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * #130: the pure handshake-refusal classifier. A wrong-network / incompatible-version-data refusal
 * is PERMANENT (ban the peer, never re-dial); a transient refusal (server busy, too many peers) is
 * not. Drives {@code MultiPeerFollower}'s decision to ban a peer that, like the live preprod relay
 * {@code 195.90.214.121:3001} (a Preview-registered DNS relay actually running preprod), refuses our
 * handshake on {@code networkMagic} every time and would otherwise be re-dialed by ledger-peer churn
 * forever.
 */
final class PeerBanPolicyTest {

  // The exact refuse reason a stock cardano-node sends our magic=2 node when it serves magic=1.
  private static final String LIVE_PREPROD_REFUSAL =
      "Refused(v11): version data mismatch: NodeToNodeVersionData {networkMagic = NetworkMagic"
          + " {unNetworkMagic = 1}, diffusionMode = InitiatorOnlyDiffusionMode, peerSharing ="
          + " PeerSharingDisabled, query = False} /= NodeToNodeVersionData {networkMagic ="
          + " NetworkMagic {unNetworkMagic = 2}, ...}";

  @Test
  void bansTheLiveWrongNetworkRefusal() {
    assertTrue(PeerBanPolicy.banOnHandshakeRefusal(LIVE_PREPROD_REFUSAL));
  }

  @Test
  void bansAnyVersionDataMismatch_caseInsensitive() {
    assertTrue(PeerBanPolicy.banOnHandshakeRefusal("VERSION DATA MISMATCH"));
    assertTrue(PeerBanPolicy.banOnHandshakeRefusal("refused: NetworkMagic differs"));
    assertTrue(PeerBanPolicy.banOnHandshakeRefusal("network magic 1 != 2"));
  }

  @Test
  void doesNotBanTransientRefusals() {
    assertFalse(PeerBanPolicy.banOnHandshakeRefusal("Refused: too many peers, try later"));
    assertFalse(PeerBanPolicy.banOnHandshakeRefusal("Refused: handshake decode error"));
    assertFalse(PeerBanPolicy.banOnHandshakeRefusal("VersionMismatch [13,14]")); // we can upgrade
  }

  @Test
  void doesNotBanOnNullOrEmpty() {
    assertFalse(PeerBanPolicy.banOnHandshakeRefusal(null));
    assertFalse(PeerBanPolicy.banOnHandshakeRefusal(""));
  }
}
