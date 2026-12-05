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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.network.protocols.leios.LeiosSpecPin;
import org.junit.jupiter.api.Test;

/**
 * The canonical {@link LeiosSpecPin} (owner decision 6A, in {@code network-protocols} so every
 * consumer shares one copy) states the ledger pin literally, because {@code network-protocols}
 * cannot depend on {@code ledger-dijkstra}. This test keeps those literals equal to the
 * single-source ledger pin ({@link PinnedCddl}), so a re-pin that updates one and forgets the
 * other fails closed.
 */
final class LeiosSpecPinTest {

  @Test
  void canonicalPinAgreesWithPinnedCddl() {
    assertEquals(PinnedCddl.COMMIT, LeiosSpecPin.LEDGER_COMMIT);
    assertEquals(PinnedCddl.CDDL_SHA256, LeiosSpecPin.CDDL_SHA256);
  }
}
