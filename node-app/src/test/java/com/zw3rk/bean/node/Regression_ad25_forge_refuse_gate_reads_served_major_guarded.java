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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import org.junit.jupiter.api.Test;

/**
 * AD25: the hard-fork refuse gate reads the served pparams through {@link
 * ProducerWiring#enactedMajorOf}, which degrades to "no major" for a null, empty or undecodable
 * array instead of throwing on the forge thread; a decodable major above the ceiling still refuses.
 */
final class Regression_ad25_forge_refuse_gate_reads_served_major_guarded {

  /** (-) Null, empty and garbage served arrays yield no major (the gate fails open). */
  @Test
  void anUnreadableServedArrayYieldsNoMajorAndDoesNotThrow() {
    assertTrue(ProducerWiring.enactedMajorOf(null).isEmpty());
    assertTrue(ProducerWiring.enactedMajorOf(new byte[0]).isEmpty());
    assertTrue(ProducerWiring.enactedMajorOf(new byte[] {(byte) 0xFF, 0x01}).isEmpty());
  }

  /** (+) A readable array yields its major, and a major beyond the ceiling is refused. */
  @Test
  void aReadableMajorIsReadAndAMajorAboveTheCeilingStillRefuses() {
    byte[] served = ConwayProtocolParams.pparams();
    long major = ProducerWiring.enactedMajorOf(served).orElseThrow();
    assertEquals(Enact.protocolVersionOf(served).major(), major);
    byte[] far = Enact.applyHardFork(served, new ProtocolVersion(99, 0));
    long farMajor = ProducerWiring.enactedMajorOf(far).orElseThrow();
    assertEquals(99L, farMajor);
    assertTrue(ProducerWiring.refuseForgeForEnactedMajor(farMajor));
    assertFalse(ProducerWiring.refuseForgeForEnactedMajor(0));
  }
}
