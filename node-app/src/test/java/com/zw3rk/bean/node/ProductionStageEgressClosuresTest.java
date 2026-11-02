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

import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.node.egress.EgressSettings;
import com.zw3rk.bean.node.egress.EgressWiring;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The closure half of the egress credit as ProductionStage wires it: the demo store's first-held
 * closures reach the installed scheduled policy's fresh counter, and nothing is hooked unscheduled.
 */
final class ProductionStageEgressClosuresTest {

  @Test
  void aFirstHeldFreshClosureRefillsTheEgressCredit() {
    try (EgressWiring w =
        EgressWiring.start(
            new EgressSettings(250, "test", false, 60, true), List.of(), List.of("192.0.2.9"))) {
      LeiosRelayStore store = new LeiosRelayStore();
      long now = System.currentTimeMillis();
      // slot onset = now for the fresh EB, an hour ago for the stale one
      assertTrue(ProductionStage.egressClosures(store, slot -> slot == 1 ? now : now - 3_600_000));
      store.putTxs(new DemoPoint(1, new byte[32]), List.of(new byte[300], new byte[200]));
      store.putTxs(new DemoPoint(1, new byte[32]), List.of(new byte[300], new byte[200]));
      store.putTxs(new DemoPoint(2, new byte[32]), List.of(new byte[999]));
      assertEquals(500, w.fresh().bytes(), "once, fresh only");
    }
  }

  @Test
  void unscheduledNothingIsHooked() {
    try (EgressWiring w =
        EgressWiring.start(new EgressSettings(0, "test", false, 60, true), List.of(), List.of())) {
      assertFalse(ProductionStage.egressClosures(new LeiosRelayStore(), slot -> 0));
    }
  }
}
