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

import com.zw3rk.bean.network.mux.EgressPolicy;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * E45 W3: {@link FullNodeMain#egressUncharged} picks the uncharged protocol set for each Leios
 * wire. The mini-protocol numbers differ between the wires, so each wire is pinned on its own.
 */
final class FullNodeMainEgressUnchargedTest {

  @Test
  void everyLeiosWireHasAnUnchargedSetAndKeepAliveIsNeverCharged() {
    for (NodeConfig.LeiosWire wire : NodeConfig.LeiosWire.values()) {
      Set<Integer> set = FullNodeMain.egressUncharged(wire);
      assertTrue(set.contains(MiniProtocolId.KEEP_ALIVE.number()), wire + ": keep-alive is free");
    }
  }

  @Test
  void noLeiosChargesEverythingButKeepAlive() {
    assertEquals(
        EgressPolicy.UNCHARGED_NO_LEIOS, FullNodeMain.egressUncharged(NodeConfig.LeiosWire.NONE));
    assertEquals(Set.of(8), FullNodeMain.egressUncharged(NodeConfig.LeiosWire.NONE));
  }

  @Test
  void theDemoWireFreesNotifyAndChargesTheBulkFetch() {
    Set<Integer> set = FullNodeMain.egressUncharged(NodeConfig.LeiosWire.DEMO);
    assertEquals(EgressPolicy.UNCHARGED_DEMO_WIRE, set);
    assertEquals(Set.of(8, 18), set, "keep-alive and LeiosNotify (18)");
    assertFalse(set.contains(19), "LeiosFetch is 19 on the demo wire: charged");
  }

  @Test
  void theCipWireFreesAnnounceNotifyAndVotesAndChargesTheBulkFetch() {
    Set<Integer> set = FullNodeMain.egressUncharged(NodeConfig.LeiosWire.CIP);
    assertEquals(EgressPolicy.UNCHARGED_CIP_WIRE, set);
    assertEquals(Set.of(8, 0x4C01, 0x4C02, 0x4C04), set);
    assertFalse(
        set.contains(MiniProtocolId.LEIOS_FETCH.number()),
        "LeiosFetch (0x4C03 on this wire) is the bulk transfer: charged");
  }
}
