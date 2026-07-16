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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.dijkstra.LeiosSpecPin;
import com.zw3rk.bean.ledger.dijkstra.PinnedCddl;
import org.junit.jupiter.api.Test;

/**
 * The single-source-of-truth guard for the M9.2 Leios/Dijkstra provenance pin ({@code
 * lode/plan/m9.2-authoritative-leios-eb-validation.md} §3.3). The pin has to be visible from two
 * modules that do not share a dependency edge — {@code ledger-dijkstra} (the tx-level seam) and
 * {@code consensus} (the wire seam) — so consensus carries a byte-for-byte <b>mirror</b> of the
 * canonical ledger-side value. node-app depends on both, so it is the one place the two can be
 * compared: this test fails closed if a re-pin updates one and forgets the other.
 *
 * <p>It also pins the ledger-side single-source invariant: the canonical {@link LeiosSpecPin}
 * re-exports {@link PinnedCddl}, so the two must agree by construction.
 */
final class LeiosSpecPinConsistencyTest {

  @Test
  void consensusMirrorEqualsTheCanonicalLedgerPin() {
    assertEquals(
        LeiosSpecPin.LEDGER_COMMIT,
        com.zw3rk.bean.consensus.leios.LeiosSpecPin.LEDGER_COMMIT,
        "consensus mirror LEDGER_COMMIT drifted from the canonical ledger-dijkstra pin");
    assertEquals(
        LeiosSpecPin.CDDL_SHA256,
        com.zw3rk.bean.consensus.leios.LeiosSpecPin.CDDL_SHA256,
        "consensus mirror CDDL_SHA256 drifted from the canonical pin");
    assertEquals(
        LeiosSpecPin.CONSENSUS_WIRE_COMMIT,
        com.zw3rk.bean.consensus.leios.LeiosSpecPin.CONSENSUS_WIRE_COMMIT,
        "consensus mirror CONSENSUS_WIRE_COMMIT drifted from the canonical pin");
    assertEquals(
        LeiosSpecPin.NETWORK_MAGIC,
        com.zw3rk.bean.consensus.leios.LeiosSpecPin.NETWORK_MAGIC,
        "consensus mirror NETWORK_MAGIC drifted from the canonical pin");
    assertEquals(
        LeiosSpecPin.ERA_BLOCK_ARM,
        com.zw3rk.bean.consensus.leios.LeiosSpecPin.ERA_BLOCK_ARM,
        "consensus mirror ERA_BLOCK_ARM drifted from the canonical pin");
    assertEquals(
        LeiosSpecPin.ERA_PROTOCOL_MAJOR,
        com.zw3rk.bean.consensus.leios.LeiosSpecPin.ERA_PROTOCOL_MAJOR,
        "consensus mirror ERA_PROTOCOL_MAJOR drifted from the canonical pin");
  }

  @Test
  void canonicalLedgerPinReExportsPinnedCddl() {
    // The ledger-side pin is single-source: it re-exports PinnedCddl rather than restating the sha.
    assertEquals(PinnedCddl.COMMIT, LeiosSpecPin.LEDGER_COMMIT);
    assertEquals(PinnedCddl.CDDL_SHA256, LeiosSpecPin.CDDL_SHA256);
  }

  @Test
  void eraDispatchRoutesOnlyDijkstra() {
    // The follow/apply seam dispatches Dijkstra EB validation by era tag: the Dijkstra arm (8) /
    // major (12) route to the Dijkstra validator; Conway (arm 7 / major 11) does not.
    assertEquals(true, LeiosSpecPin.authoritativeForBlockArm(8));
    assertEquals(false, LeiosSpecPin.authoritativeForBlockArm(7));
    assertEquals(true, LeiosSpecPin.authoritativeForProtocolMajor(12));
    assertEquals(false, LeiosSpecPin.authoritativeForProtocolMajor(11));
  }
}
