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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * ZD114 characterisation (NOT-A-BUG): sameBlock ignores issueNo, but phase 2 of bestPeer adopts a
 * higher-opcert-counter sibling through the strict order first, and a LOWER-counter sibling must
 * keep being treated as our own block (comparing issueNo in sameBlock would abandon our newer
 * opcert block for the stale one).
 */
class Regression_zd114_same_block_issue_no {

  private static final MultiPeerSelection PRODUCER =
      new MultiPeerSelection(ChainOrder.conway(), /* abandonOwnForkAtEqualHeight= */ true);

  private static SelectView view(long issueNo) {
    byte[] issuer = new byte[28];
    issuer[0] = 0x11;
    byte[] vrf = new byte[32];
    vrf[0] = 0x22; // same slot + same issuer => identical VRF output
    return new SelectView(100, 500, issuer, issueNo, vrf);
  }

  @Test
  void higherOpcertCounterSameSlotSameIssuerIsAbandonedTo() {
    Map<String, SelectView> tips = Map.of("peerA", view(2));
    assertEquals(Optional.of("peerA"), PRODUCER.bestPeer(view(1), tips));
  }

  @Test
  void lowerOpcertCounterSiblingIsNotAbandonedTo() {
    Map<String, SelectView> tips = Map.of("peerA", view(1));
    assertTrue(PRODUCER.bestPeer(view(2), tips).isEmpty());
  }

  @Test
  void trulyIdenticalTipIsStillNotAbandoned() {
    Map<String, SelectView> tips = Map.of("peerA", view(1));
    assertTrue(PRODUCER.bestPeer(view(1), tips).isEmpty());
  }
}
