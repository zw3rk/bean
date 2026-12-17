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
 * The inbound Leios hold predicate. A full-duplex Leios peer (Dingo) opens LeiosNotify(18) on the
 * connection it dials into our relay; with no store wired RelayServer refuses id 18 at the framing
 * layer and the whole bearer — ChainSync included — dies with it (seen live on the Bean+Dingo PQ
 * devnet). The boot attaches an empty store exactly when Leios is on, no demo store will serve the
 * real layer, and a relay is listening.
 */
final class ProductionStageLeiosHoldTest {

  @Test
  void holdsWhenLeiosOnWithoutDemoStoreOrRelayGap() {
    assertTrue(ProductionStage.shouldHoldInboundLeios(true, false, true));
  }

  @Test
  void doesNotHoldOtherwise() {
    assertFalse(ProductionStage.shouldHoldInboundLeios(false, false, true), "Leios off");
    assertFalse(
        ProductionStage.shouldHoldInboundLeios(true, true, true),
        "the demo store serves the real layer; no empty hold may shadow it");
    assertFalse(ProductionStage.shouldHoldInboundLeios(true, false, false), "no relay to hold on");
    assertFalse(ProductionStage.shouldHoldInboundLeios(false, true, false));
  }
}
