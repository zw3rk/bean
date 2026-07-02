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
 * The diffusion-path taxonomy ({@link DiffusionPath}). A forged block reaches the network over one
 * of three serve paths; the tracker buckets timings so the forge PDF stays truthful as the relay
 * carries more of the fan-out. Only {@code RELAY_EGRESS} is broken out in the CSV — the two
 * direct-peer paths share the legacy {@code announce_ms}/{@code n_pulls} columns.
 */
final class DiffusionPathTest {

  @Test
  void relayEgressIsTheOnlyRelayPath() {
    assertTrue(DiffusionPath.RELAY_EGRESS.isRelayEgress(), "RELAY_EGRESS is the relay bucket");
    assertFalse(
        DiffusionPath.SOCAT_INBOUND.isRelayEgress(),
        "an inbound direct peer is not a relay egress");
    assertFalse(
        DiffusionPath.OUTBOUND_BIDIRECTIONAL.isRelayEgress(),
        "an outbound duplex peer is not a relay egress");
  }

  @Test
  void hasExactlyTheThreeSpecifiedPaths() {
    // The plan pins the taxonomy at exactly three arms (socat-inbound | outbound-bidirectional |
    // relay-egress); guard against an accidental addition that would silently mis-bucket the CSV.
    assertTrue(DiffusionPath.values().length == 3, "exactly three diffusion paths");
  }
}
