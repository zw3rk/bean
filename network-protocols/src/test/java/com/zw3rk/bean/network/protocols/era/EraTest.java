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
import org.junit.jupiter.api.Test;

/** The era model: wire identity (upstream-confirmed) + the decode-support policy. */
final class EraTest {

  @Test
  void conwayWireIdentity() {
    assertEquals("Conway", Era.CONWAY.displayName());
    assertEquals(6, Era.CONWAY.telescopeIndex()); // ns8 header / N2C / tx era index
    assertEquals(7, Era.CONWAY.blockArm()); // cardanoBlock union arm
    assertEquals(9, Era.CONWAY.protocolMajorLow());
    assertEquals(11, Era.CONWAY.protocolMajorHigh());
    assertTrue(Era.CONWAY.codecsImplemented(), "Conway is fully implemented");
  }

  @Test
  void dijkstraWireIdentity() {
    assertEquals("Dijkstra", Era.DIJKSTRA.displayName());
    assertEquals(7, Era.DIJKSTRA.telescopeIndex());
    assertEquals(8, Era.DIJKSTRA.blockArm());
    assertEquals(12, Era.DIJKSTRA.protocolMajorLow());
    assertEquals(12, Era.DIJKSTRA.protocolMajorHigh());
    assertFalse(Era.DIJKSTRA.codecsImplemented(), "Dijkstra recognised, codecs deferred to freeze");
  }

  @Test
  void blockArmIsTelescopeIndexPlusOneForShelleyBasedEras() {
    // Byron (arm 0, no arm 1) is the exception; every modelled era is Shelley-based.
    for (Era e : Era.values()) {
      assertEquals(e.telescopeIndex() + 1, e.blockArm(), e.displayName());
    }
  }

  @Test
  void resolvesByTelescopeIndex() {
    assertEquals(Optional.of(Era.CONWAY), Era.forTelescopeIndex(6));
    assertEquals(Optional.of(Era.DIJKSTRA), Era.forTelescopeIndex(7));
  }

  @Test
  void resolvesByBlockArm() {
    assertEquals(Optional.of(Era.CONWAY), Era.forBlockArm(7));
    assertEquals(Optional.of(Era.DIJKSTRA), Era.forBlockArm(8));
  }

  @Test
  void resolvesByProtocolMajor() {
    assertEquals(Optional.of(Era.CONWAY), Era.forProtocolMajor(9));
    assertEquals(Optional.of(Era.CONWAY), Era.forProtocolMajor(11));
    assertEquals(Optional.of(Era.DIJKSTRA), Era.forProtocolMajor(12));
  }

  @Test
  void unknownIndicesAreEmptyNotMisattributed() {
    // Babbage (telescope 5 / arm 6) and pre-Conway versions are not modelled → empty, never Conway.
    assertEquals(Optional.empty(), Era.forTelescopeIndex(5));
    assertEquals(Optional.empty(), Era.forTelescopeIndex(8));
    assertEquals(Optional.empty(), Era.forTelescopeIndex(-1));
    assertEquals(Optional.empty(), Era.forBlockArm(6));
    assertEquals(Optional.empty(), Era.forBlockArm(9));
    assertEquals(Optional.empty(), Era.forProtocolMajor(8)); // Babbage-era version
    assertEquals(Optional.empty(), Era.forProtocolMajor(13)); // beyond Dijkstra
  }
}
