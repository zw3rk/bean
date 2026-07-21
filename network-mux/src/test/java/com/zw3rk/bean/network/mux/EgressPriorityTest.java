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
package com.zw3rk.bean.network.mux;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * The centralized egress-class mapping ({@link EgressPriority#of}). Positive: consensus + control +
 * unknown ids are HIGH; negative (best-effort): TxSubmission2 and the Leios range are LOW. This is
 * the auditable policy that keeps a tx/EB flood from starving block fetch.
 */
final class EgressPriorityTest {

  @Test
  void consensusProtocolsAreHigh() {
    assertEquals(EgressPriority.HIGH, EgressPriority.of(MiniProtocolId.KEEP_ALIVE.number()));
    assertEquals(EgressPriority.HIGH, EgressPriority.of(MiniProtocolId.CHAIN_SYNC.number()));
    assertEquals(EgressPriority.HIGH, EgressPriority.of(MiniProtocolId.BLOCK_FETCH.number()));
  }

  @Test
  void bestEffortDiffusionIsLow() {
    // The tx flood that motivated the change, plus the provisional Leios diffusion range (16..19),
    // where the demo wire uses Notify=18 / Fetch=19.
    assertEquals(EgressPriority.LOW, EgressPriority.of(MiniProtocolId.TX_SUBMISSION2.number()));
    assertEquals(EgressPriority.LOW, EgressPriority.of(16));
    assertEquals(EgressPriority.LOW, EgressPriority.of(17));
    assertEquals(EgressPriority.LOW, EgressPriority.of(18));
    assertEquals(EgressPriority.LOW, EgressPriority.of(19));
  }

  @Test
  void controlAndClientProtocolsDefaultToHigh() {
    // Conservative default: anything not explicitly best-effort keeps full priority so we never
    // accidentally deprioritize a control/consensus path. Handshake(0), PeerSharing(10), the N2C
    // suite (5/6/7/9), and the bean-custom producer<->relay links (RELAY_UPSTREAM_AUTH,
    // RELAY_BLOCK_PUSH) must all be HIGH.
    assertEquals(EgressPriority.HIGH, EgressPriority.of(MiniProtocolId.HANDSHAKE.number()));
    assertEquals(EgressPriority.HIGH, EgressPriority.of(MiniProtocolId.PEER_SHARING.number()));
    assertEquals(EgressPriority.HIGH, EgressPriority.of(5));
    assertEquals(EgressPriority.HIGH, EgressPriority.of(6));
    assertEquals(EgressPriority.HIGH, EgressPriority.of(7));
    assertEquals(EgressPriority.HIGH, EgressPriority.of(9));
    assertEquals(EgressPriority.HIGH, EgressPriority.of(MiniProtocolId.RELAY_BLOCK_PUSH.number()));
    assertEquals(
        EgressPriority.HIGH, EgressPriority.of(MiniProtocolId.RELAY_UPSTREAM_AUTH.number()));
  }

  @Test
  void everyConsensusIdIsHighAndDisjointFromBestEffort() {
    // Guard: a future edit to BEST_EFFORT that accidentally listed a consensus id would flip its
    // class — catch that here rather than in production.
    for (int id : EgressPriority.CONSENSUS) {
      assertEquals(
          EgressPriority.HIGH, EgressPriority.of(id), "consensus id " + id + " must be HIGH");
    }
    for (int id : EgressPriority.CONSENSUS) {
      assertEquals(
          false,
          EgressPriority.BEST_EFFORT.contains(id),
          "consensus id " + id + " must not be best-effort");
    }
  }
}
