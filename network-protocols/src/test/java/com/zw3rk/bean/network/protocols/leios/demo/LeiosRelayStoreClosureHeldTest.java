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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The egress credit's closure half: the store says once when an EB's closure is first held. */
final class LeiosRelayStoreClosureHeldTest {

  @Test
  void aFirstDepositIsReportedOnceWithItsBytesARepeatIsNot() {
    LeiosRelayStore store = new LeiosRelayStore();
    List<String> seen = new ArrayList<>();
    store.onClosureFirstHeld((point, bytes) -> seen.add(point.slot() + ":" + bytes));
    DemoPoint p = new DemoPoint(42, new byte[32]);
    store.putTxs(p, List.of(new byte[100], new byte[50]));
    store.putTxs(p, List.of(new byte[100], new byte[50])); // a second delivery finds it held
    store.putTxs(new DemoPoint(43, new byte[32]), List.of(new byte[7]));
    assertEquals(List.of("42:150", "43:7"), seen);
  }

  @Test
  void aFailingListenerNeverFailsADeposit() {
    LeiosRelayStore store = new LeiosRelayStore();
    store.onClosureFirstHeld(
        (point, bytes) -> {
          throw new IllegalStateException("boom");
        });
    store.putTxs(new DemoPoint(1, new byte[32]), List.of(new byte[10]));
  }
}
