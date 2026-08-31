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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import org.junit.jupiter.api.Test;

/**
 * PLAN-RELAY-leios-carriage.md §7, A5.1: the authenticated producer↔relay backhaul admits {@code
 * DemoLeiosNotify} (mux 18, votes) but never {@code DemoLeiosFetch} (mux 19, bodies) — the relay
 * carries no EB bodies, so mux 19 stays off this link entirely (§11).
 */
final class RelayUpstreamProtocolsTest {

  @Test
  void theBackhaulAdmitsTheDemoLeiosNotifyId() {
    assertTrue(
        RelayUpstreamProtocols.PROTOCOLS.contains(DemoLeiosNotify.MINI_PROTOCOL_ID),
        "mux 18 (votes) must be admitted on the authenticated backhaul");
    assertFalse(
        RelayUpstreamProtocols.PROTOCOLS.contains(DemoLeiosFetch.MINI_PROTOCOL_ID),
        "mux 19 (bodies) must NOT be admitted — the relay carries no EB bodies");
  }
}
