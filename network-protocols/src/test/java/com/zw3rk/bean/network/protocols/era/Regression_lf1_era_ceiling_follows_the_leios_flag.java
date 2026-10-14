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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * LF1 step 6 (gates G1, G6): the protocol-major ceiling is Conway's 11 without {@code --leios} and
 * Dijkstra's 12 with it.
 *
 * <p><b>The upstream rule.</b> cardano-node 11.0.1 {@code
 * cardano-node/src/Cardano/Node/Protocol/Cardano.hs:183-185}: {@code cardanoProtocolVersion} is
 * {@code ProtVer 12 0} only when {@code ExperimentalHardForksEnabled}, else {@code ProtVer 11 0} —
 * the {@code maxpv} the envelope check compares the enacted version against and the version the
 * node forges. The era windows are the ledger's, the same in both trees: {@code ConwayEra} 9..11,
 * {@code DijkstraEra} 12..12 ({@code
 * libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:132-141} at the pin
 * {@code a8202cd7f3}, {@code :131-140} at {@code cardano-ledger-conway-1.22.1.0}).
 */
final class Regression_lf1_era_ceiling_follows_the_leios_flag {

  @AfterEach
  void restoreTheDefault() {
    Era.enableDijkstra(true);
  }

  /** (−) Without the flag the ceiling is Conway's top. */
  @Test
  void withoutTheFlagTheCeilingIsConwaysTop() {
    Era.enableDijkstra(false);
    assertEquals(11, Era.highestForgeableProtocolMajor());
  }

  /** (+) With the flag (and by default) the ceiling is Dijkstra's top, as before. */
  @Test
  void withTheFlagTheCeilingIsDijkstrasTop() {
    assertEquals(12, Era.highestForgeableProtocolMajor(), "the default keeps today's ceiling");
    Era.enableDijkstra(true);
    assertEquals(12, Era.highestForgeableProtocolMajor());
  }

  /** Dijkstra is forgeable only with the flag; Conway always; the build's ceiling never moves. */
  @Test
  void forgeabilityFollowsTheFlagAndTheBuildCeilingDoesNot() {
    Era.enableDijkstra(false);
    assertFalse(Era.DIJKSTRA.forgeable());
    assertTrue(Era.CONWAY.forgeable());
    assertTrue(Era.DIJKSTRA.forgeImplemented(), "the capability is unchanged");
    assertEquals(12, Era.highestImplementedProtocolMajor());
    Era.enableDijkstra(true);
    assertTrue(Era.DIJKSTRA.forgeable());
    assertEquals(12, Era.highestImplementedProtocolMajor());
  }

  /** (+) Decoding stays dispatched by wire tag: the flag never changes which era a tag names. */
  @Test
  void theFlagDoesNotChangeDispatch() {
    Era.enableDijkstra(false);
    assertEquals(Optional.of(Era.DIJKSTRA), Era.forProtocolMajor(12));
    assertEquals(Optional.of(Era.DIJKSTRA), Era.forBlockArm(8));
    assertEquals(Optional.of(Era.DIJKSTRA), Era.forTelescopeIndex(7));
  }
}
