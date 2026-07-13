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

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * RELAY-5 — swarm discovery must NOT cross fly.io process groups. {@code <app>.internal} resolves
 * BOTH process groups (e.g. {@code relays} and {@code leios}); a leios machine that dials every
 * resolved host tries {@code relays}-group machines on its :3003 port where nothing listens — a
 * permanent refused-dial loop every 3&nbsp;s per dead host, plus body-fetch fan-out threads at
 * hosts that can never answer. fly exposes a per-group name — {@code
 * <group>.process.<app>.internal} — that resolves ONLY the machines in the caller's own process
 * group; when {@code FLY_PROCESS_GROUP} is set we must target that, falling back app-wide only when
 * it is absent (single-group apps / non-fly).
 */
final class Regression_relay5_swarm_process_group_discovery {

  @Test
  void targetsOwnProcessGroupWhenSet() {
    assertEquals(
        "relays.process.bean-relays.internal",
        SwarmPeers.internalDnsName("bean-relays", "relays"),
        "a group-scoped app must resolve only its own process group, not the whole app");
    assertEquals(
        "leios.process.bean-relays.internal",
        SwarmPeers.internalDnsName("bean-relays", "leios"),
        "the leios group resolves only leios machines (never the relays-group :3003 dead ports)");
  }

  @Test
  void fallsBackAppWideWhenGroupUnset() {
    assertEquals(
        "bean-relays.internal",
        SwarmPeers.internalDnsName("bean-relays", null),
        "no FLY_PROCESS_GROUP (single-group / non-fly) ⇒ app-wide discovery, unchanged");
    assertEquals(
        "bean-relays.internal",
        SwarmPeers.internalDnsName("bean-relays", ""),
        "a blank process group is treated as unset");
    assertEquals(
        "bean-relays.internal",
        SwarmPeers.internalDnsName("bean-relays", "   "),
        "a whitespace-only process group is treated as unset");
  }
}
