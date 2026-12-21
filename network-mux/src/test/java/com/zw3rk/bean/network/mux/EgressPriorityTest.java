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
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The centralized egress-class mapping ({@link EgressPriority#of}), Wave P0.5 tiers: HIGH
 * (KeepAlive/ChainSync/control) &gt; ELEVATED (Peras 16/17) &gt; NORMAL (BlockFetch bulk) &gt; LOW
 * (TxSubmission2, demo Leios 18/19, bean-local Leios 0x4C01..0x4C04).
 */
final class EgressPriorityTest {

  @Test
  void consensusProtocolsAreHigh() {
    assertEquals(EgressPriority.HIGH, EgressPriority.of(MiniProtocolId.KEEP_ALIVE.number()));
    assertEquals(EgressPriority.HIGH, EgressPriority.of(MiniProtocolId.CHAIN_SYNC.number()));
  }

  @Test
  void perasIsElevatedBelowHighAndAboveBulk() {
    // MEDIUM-4: PerasCert(16) sits in its own tier ahead of PerasVote(17), so a vote flood
    // cannot starve the round certificate.
    assertEquals(EgressPriority.PERAS_CERT, EgressPriority.of(MiniProtocolId.PERAS_CERT.number()));
    assertEquals(EgressPriority.ELEVATED, EgressPriority.of(MiniProtocolId.PERAS_VOTE.number()));
    assertEquals(EgressPriority.PERAS_CERT, EgressPriority.of(16));
    assertEquals(EgressPriority.ELEVATED, EgressPriority.of(17));
    assertEquals(EgressPriority.NORMAL, EgressPriority.of(MiniProtocolId.BLOCK_FETCH.number()));
    assertTrue(
        EgressPriority.HIGH.ordinal()
            < EgressPriority.ELEVATED.ordinal()
            && EgressPriority.ELEVATED.ordinal() < EgressPriority.NORMAL.ordinal()
            && EgressPriority.NORMAL.ordinal() < EgressPriority.LOW.ordinal(),
        "tier order HIGH > PerasCert > PerasVote(ELEVATED) > BlockFetch(NORMAL) > LOW");
  }

  @Test
  void bestEffortDiffusionIsLow() {
    assertEquals(EgressPriority.LOW, EgressPriority.of(MiniProtocolId.TX_SUBMISSION2.number()));
    assertEquals(EgressPriority.LOW, EgressPriority.of(MiniProtocolId.DEMO_LEIOS_NOTIFY.number()));
    assertEquals(EgressPriority.LOW, EgressPriority.of(MiniProtocolId.DEMO_LEIOS_FETCH.number()));
    assertEquals(EgressPriority.LOW, EgressPriority.of(18));
    assertEquals(EgressPriority.LOW, EgressPriority.of(19));
    assertEquals(EgressPriority.LOW, EgressPriority.of(MiniProtocolId.LEIOS_ANNOUNCE.number()));
    assertEquals(EgressPriority.LOW, EgressPriority.of(MiniProtocolId.LEIOS_BLOCK_NOTIFY.number()));
    assertEquals(EgressPriority.LOW, EgressPriority.of(MiniProtocolId.LEIOS_FETCH.number()));
    assertEquals(EgressPriority.LOW, EgressPriority.of(MiniProtocolId.LEIOS_VOTES.number()));
  }

  @Test
  void controlAndClientProtocolsDefaultToHigh() {
    // Conservative default: anything not explicitly classified keeps full priority so we never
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

}
