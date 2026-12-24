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
package com.zw3rk.bean.network.protocols.era;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * LF1 step 6 (gates G1, G6), as released by cardano-node 12.0.0: the protocol-major ceiling is
 * Dijkstra's 12 in every process — {@code --leios} no longer raises it from Conway's 11.
 *
 * <p><b>The upstream rule, then and now.</b> cardano-node 11.0.1 {@code
 * cardano-node/src/Cardano/Node/Protocol/Cardano.hs:183-185}: {@code cardanoProtocolVersion} was
 * {@code ProtVer 12 0} only when {@code ExperimentalHardForksEnabled}, else {@code ProtVer 11 0} —
 * the pre-12.0 rule this regression originally pinned, and the reason a flagless 11.x node halted
 * {@code ObsoleteNode} at the Dijkstra fork. cardano-node 12.0.0 {@code #6822} ("Advertise protocol
 * version 12 without ExperimentalHardForksEnabled") makes it {@code ProtVer 12} unconditionally.
 * The era windows are the ledger's, the same in both trees: {@code ConwayEra} 9..11, {@code
 * DijkstraEra} 12..12.
 */
final class Regression_lf1_era_ceiling_follows_the_leios_flag {

  /** (+) The ceiling is Dijkstra's top in every process (12.0.0, #6822). */
  @Test
  void theCeilingIsDijkstrasTopUnconditionally() {
    assertEquals(12, Era.highestForgeableProtocolMajor());
    assertEquals(12, Era.highestImplementedProtocolMajor());
  }

  /** (+) Both eras forgeable; the build's ceiling never moves. */
  @Test
  void forgeabilityFollowsTheBuildCeiling() {
    assertTrue(Era.DIJKSTRA.forgeable(), "a flagless node forges across the hard fork");
    assertTrue(Era.CONWAY.forgeable());
    assertTrue(Era.DIJKSTRA.forgeImplemented(), "the capability is unchanged");
    assertEquals(12, Era.highestImplementedProtocolMajor());
  }

  /** (+) Decoding is dispatched by wire tag, as before. */
  @Test
  void dispatchNamesTheEraByWireTag() {
    assertEquals(Optional.of(Era.DIJKSTRA), Era.forProtocolMajor(12));
    assertEquals(Optional.of(Era.DIJKSTRA), Era.forBlockArm(8));
    assertEquals(Optional.of(Era.DIJKSTRA), Era.forTelescopeIndex(7));
  }
}
