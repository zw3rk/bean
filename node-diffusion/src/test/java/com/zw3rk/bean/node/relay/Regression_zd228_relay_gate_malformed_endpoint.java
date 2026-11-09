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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/** ZD228: a malformed {@code --relay-health} endpoint is an unhealthy verdict, never a throw. */
final class Regression_zd228_relay_gate_malformed_endpoint {

  private static final Point TIP = Point.at(10, new byte[32]);

  /** (-) Each malformed form yields a named unhealthy verdict. */
  @Test
  void malformedEndpointsGiveAnUnhealthyVerdict() {
    for (String bad : List.of("nohost", "[::1]", "host:notaport", "a:b:c", " ")) {
      var verdict = RelayProducerHealthGate.check(List.of(bad), 164L, TIP, Duration.ofMillis(50));
      assertFalse(verdict.healthy(), bad);
      assertTrue(verdict.detail().contains("invalid --relay-health endpoint"), verdict.detail());
    }
  }

  /** (+) A well-formed endpoint still parses. */
  @Test
  void aWellFormedEndpointStillParses() {
    assertEquals(
        new RelayHealthCheck.Host("relay.example", 3003),
        RelayProducerHealthGate.parseFanout("relay.example:3003"));
  }
}
