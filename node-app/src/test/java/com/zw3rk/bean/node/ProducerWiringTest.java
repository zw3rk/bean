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

import com.zw3rk.bean.network.protocols.era.Era;
import org.junit.jupiter.api.Test;

/**
 * The producer-spine hard-fork refuse gate (T1.2 / #48): the producer must refuse to forge once the
 * <em>enacted</em> protocol major moves into an era bean cannot produce blocks for — but a Dijkstra
 * major (12) is now a <b>forge</b> era (the arm-8 Leios ranking block), not a refuse era. The
 * ceiling is derived from the Era registry, never hard-coded.
 */
final class ProducerWiringTest {

  @Test
  void doesNotRefuseAtConwayMajors() {
    // Conway's whole window (9..11) is forgeable, so the spine never refuses there.
    for (int major = Era.CONWAY.protocolMajorLow();
        major <= Era.CONWAY.protocolMajorHigh();
        major++) {
      assertFalse(
          ProducerWiring.refuseForgeForEnactedMajor(major),
          "the producer must forge at the Conway major " + major);
    }
  }

  @Test
  void doesNotRefuseAtTheDijkstraMajor() {
    // The core of #48: a Dijkstra enacted major (12) must NOT refuse — bean forges the arm-8
    // ranking
    // block. (Before the era-aware gate this refused, because the gate hard-coded Conway's 11.)
    assertFalse(
        ProducerWiring.refuseForgeForEnactedMajor(Era.DIJKSTRA.protocolMajorLow()),
        "a Dijkstra major (12) is a forge era, not a refuse era");
  }

  @Test
  void refusesBeyondTheHighestForgeableEra() {
    // An enacted major past every era bean can forge is a genuine "bean too old" refuse — bean
    // would
    // otherwise stamp a version it cannot honour for a block format it does not implement.
    assertTrue(
        ProducerWiring.refuseForgeForEnactedMajor(Era.highestForgeableProtocolMajor() + 1),
        "a post-Dijkstra major (an era bean does not implement) must refuse");
  }

  @Test
  void theForgeCeilingIsDerivedFromTheEraRegistry() {
    // The refuse boundary is exactly the registry's highest forge-implemented major (Dijkstra's
    // 12),
    // not a separate hard-coded constant that could drift.
    assertFalse(ProducerWiring.refuseForgeForEnactedMajor(Era.highestForgeableProtocolMajor()));
    assertTrue(ProducerWiring.refuseForgeForEnactedMajor(Era.highestForgeableProtocolMajor() + 1));
  }
}
