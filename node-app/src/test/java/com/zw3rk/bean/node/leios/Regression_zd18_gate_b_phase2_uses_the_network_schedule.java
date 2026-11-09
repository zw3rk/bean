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

import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.node.localclient.LedgerHandleTxApplier;
import org.junit.jupiter.api.Test;

/**
 * ZD18: Gate B's closure appliers judge Phase-2 on the network's slot schedule, not the applier's
 * Unix-epoch default (slot * 1000 ms past 1970, a constant 56.8-year shift on the leios network).
 */
final class Regression_zd18_gate_b_phase2_uses_the_network_schedule {

  private static LeiosEbValidatingGate gate() {
    return new LeiosEbValidatingGate(() -> null, LeiosEbValidatingGate.Mode.MONITOR);
  }

  @Test
  void aWiredScheduleReachesTheClosureApplier() {
    LeiosEbValidatingGate gate = gate();
    SlotTime leios = SlotTime.forNetwork("leios");
    gate.setSlotTime(leios);
    LedgerHandleTxApplier applier = gate.withSchedule(new LedgerHandleTxApplier(10L));
    assertEquals(leios.posixMillis(5L), applier.slotTime().posixMillis(5L));
    assertEquals(1_792_281_600_000L + 5_000L, applier.slotTime().posixMillis(5L));
  }

  @Test
  void withoutAWiredScheduleTheApplierKeepsItsDefaultClock() {
    LedgerHandleTxApplier applier = gate().withSchedule(new LedgerHandleTxApplier(10L));
    assertEquals(5_000L, applier.slotTime().posixMillis(5L), "the 1970-anchored default");
  }
}
