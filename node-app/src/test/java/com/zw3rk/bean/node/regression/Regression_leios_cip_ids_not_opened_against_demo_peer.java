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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.FullNodeMain;
import com.zw3rk.bean.node.NodeConfig;
import org.junit.jupiter.api.Test;

/**
 * Regression (#115): with {@code --producer --leios-produce}, bean opened the real CIP-0164 Leios
 * mini-protocol ids 16/17 on the OUTBOUND follow mux to the magic-164 prototype, which speaks only
 * the 2-protocol demo wire (18/19). The prototype's mux tears down the whole bearer on the first
 * unassigned-id SDU (bean sends on id 16 right after the handshake), so the follow stopped (0
 * blocks), the staking ledger never advanced past the genesis seed, and σ stayed 0 — the producer
 * could never be VRF-elected. The fix gates the CIP Leios layer on {@code --leios-wire CIP}; the
 * magic-164 supervisor runs {@code --leios-wire none}, forging plain Dijkstra RBs with no CIP id
 * opened. (Demo-wire EB participation is routed separately — task #116.)
 */
final class Regression_leios_cip_ids_not_opened_against_demo_peer {

  @Test
  void cipLeiosOpensOnlyForCipWireWithAnActiveProducer() {
    // The ONLY combination that opens the CIP ids 16/17/18/19 is an active producer on the CIP
    // wire.
    assertTrue(FullNodeMain.shouldOpenCipLeios(NodeConfig.LeiosWire.CIP, true), "CIP + producing");

    // THE BUG'S FIX: a producer on a demo-wire (NONE) peer must NOT open the CIP ids → no bearer
    // teardown, the follow continues, the staking ledger advances.
    assertFalse(
        FullNodeMain.shouldOpenCipLeios(NodeConfig.LeiosWire.NONE, true),
        "magic-164 (--leios-wire none) producer must not open CIP Leios");

    // No producer ⇒ never open Leios, regardless of wire.
    assertFalse(FullNodeMain.shouldOpenCipLeios(NodeConfig.LeiosWire.CIP, false), "no producer");
    assertFalse(FullNodeMain.shouldOpenCipLeios(NodeConfig.LeiosWire.NONE, false), "no producer");
  }

  /**
   * #116: {@code --leios-wire demo} opens the 2-protocol demo wire (mux 18/19) and NOT the CIP ids
   * — the two are mutually exclusive (they reuse ids 18/19 with different semantics). So an active
   * producer on the DEMO wire must open demo (true) but keep CIP closed (false).
   */
  @Test
  void demoWireOpensTheDemoWireAndNotTheCipIds() {
    assertTrue(
        FullNodeMain.shouldOpenDemoLeios(NodeConfig.LeiosWire.DEMO, true),
        "DEMO + producing opens the demo wire");
    assertFalse(
        FullNodeMain.shouldOpenCipLeios(NodeConfig.LeiosWire.DEMO, true),
        "DEMO must NOT open the CIP ids 16/17");

    // And the CIP wire opens CIP, not demo — the two paths never both fire.
    assertFalse(
        FullNodeMain.shouldOpenDemoLeios(NodeConfig.LeiosWire.CIP, true),
        "CIP must not open the demo wire");
    assertFalse(
        FullNodeMain.shouldOpenDemoLeios(NodeConfig.LeiosWire.NONE, true), "NONE = no Leios");
    // No producer ⇒ never open the demo wire.
    assertFalse(FullNodeMain.shouldOpenDemoLeios(NodeConfig.LeiosWire.DEMO, false), "no producer");
  }

  @Test
  void leiosWireDemoParses() {
    assertEquals(
        NodeConfig.LeiosWire.DEMO,
        NodeConfig.parse(new String[] {"--network", "leios", "--leios", "--leios-wire", "demo"})
            .leiosWire(),
        "--leios-wire demo parses to DEMO");
  }

  @Test
  void leiosWireParsesAndDefaultsToCip() {
    // Default preserves the bean↔bean devnet behaviour — on a --leios node (LF1: without the flag
    // the wire is NONE, pinned by Regression_lf1_wire_is_none_without_leios).
    assertEquals(
        NodeConfig.LeiosWire.CIP,
        NodeConfig.parse(new String[] {"--network", "leios", "--leios"}).leiosWire(),
        "default --leios-wire is CIP");
    // The magic-164 supervisor opts out of the CIP wire.
    assertEquals(
        NodeConfig.LeiosWire.NONE,
        NodeConfig.parse(new String[] {"--network", "leios", "--leios-wire", "none"}).leiosWire(),
        "--leios-wire none parses to NONE");
  }
}
