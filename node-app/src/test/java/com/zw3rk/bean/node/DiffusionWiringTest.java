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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;

import org.junit.jupiter.api.Test;

/**
 * Wiring test for {@link DiffusionWiring} — the diffusion-telemetry parts (registry, shared RTT
 * tracker, {@link DiffusionTracker}) promoted out of {@link FullNodeMain#main} (REUSE-3), plus the
 * {@code stripPeerScheme} label→RTT-key mapping the tracker's rtt_ms column depends on.
 */
final class DiffusionWiringTest {

  @Test
  void buildProducesTheThreeSharedFreshParts() {
    DiffusionWiring.Telemetry a = DiffusionWiring.build("preview");
    assertNotNull(a.consumers(), "the shared consumer registry is wired");
    assertNotNull(a.rtt(), "the shared KeepAlive RTT tracker is wired");
    assertNotNull(a.tracker(), "the DiffusionTracker is wired");
    assertEquals(0, a.consumers().parkedAtTipCount(), "a fresh registry has nothing parked at tip");

    // Each call wires an independent set of instances (no hidden shared static state).
    DiffusionWiring.Telemetry b = DiffusionWiring.build("preview");
    assertNotSame(a.consumers(), b.consumers());
    assertNotSame(a.rtt(), b.rtt());
    assertNotSame(a.tracker(), b.tracker());
  }

  @Test
  void stripPeerSchemeDropsTheSchemePrefixToTheTrackerKey() {
    // The serve paths tag a peer "<scheme>:<address>"; the RTT tracker keys on the raw host:port,
    // so
    // the scheme (the token before the first colon) is dropped to recover the tracker key.
    assertEquals("1.2.3.4:3001", DiffusionWiring.stripPeerScheme("outbound:1.2.3.4:3001"));
    assertEquals("1.2.3.4:4001", DiffusionWiring.stripPeerScheme("relay-egress:1.2.3.4:4001"));
    assertEquals("/127.0.0.1:40001", DiffusionWiring.stripPeerScheme("inbound:/127.0.0.1:40001"));
  }

  @Test
  void stripPeerSchemeIsRobustAtTheBoundaries() {
    assertEquals("", DiffusionWiring.stripPeerScheme(null), "a null label maps to the empty key");
    assertEquals(
        "nocolon",
        DiffusionWiring.stripPeerScheme("nocolon"),
        "a schemeless label with no colon is returned unchanged (it simply misses)");
  }
}
