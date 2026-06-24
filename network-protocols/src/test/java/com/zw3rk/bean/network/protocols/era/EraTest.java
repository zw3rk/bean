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

/**
 * The era model: wire identity (upstream-confirmed) + the decode-support policy.
 *
 * <p>Covers the full era set Byron→Dijkstra. The pre-Conway eras (Byron…Babbage) were added in
 * M8.0a (the genesis-sync foundation, {@code lode/plan/sync-from-genesis.md}) as <b>recognised but
 * not yet decodable</b> arms — exactly as M7.0 added Dijkstra. Earlier revisions of this test
 * asserted those indices were <em>unmodelled</em> (e.g. {@code forTelescopeIndex(5)} empty); those
 * scope-assertions necessarily moved when the model was extended.
 */
final class EraTest {

  @Test
  void byronWireIdentity() {
    assertEquals("Byron", Era.BYRON.displayName());
    assertEquals(0, Era.BYRON.telescopeIndex());
    assertEquals(0, Era.BYRON.blockArm()); // Byron is arm 0 with no arm 1 (the exception)
    assertEquals(0, Era.BYRON.protocolMajorLow());
    assertEquals(1, Era.BYRON.protocolMajorHigh());
    assertFalse(Era.BYRON.codecsImplemented(), "Byron recognised, OBFT + codecs deferred (M8.8)");
  }

  @Test
  void shelleyWireIdentity() {
    assertEquals("Shelley", Era.SHELLEY.displayName());
    assertEquals(1, Era.SHELLEY.telescopeIndex());
    assertEquals(2, Era.SHELLEY.blockArm());
    assertEquals(2, Era.SHELLEY.protocolMajorLow());
    assertEquals(2, Era.SHELLEY.protocolMajorHigh());
    assertFalse(
        Era.SHELLEY.codecsImplemented(), "Shelley recognised, TPraos + codecs deferred (M8.7)");
  }

  @Test
  void allegraWireIdentity() {
    assertEquals("Allegra", Era.ALLEGRA.displayName());
    assertEquals(2, Era.ALLEGRA.telescopeIndex());
    assertEquals(3, Era.ALLEGRA.blockArm());
    assertEquals(3, Era.ALLEGRA.protocolMajorLow());
    assertEquals(3, Era.ALLEGRA.protocolMajorHigh());
    assertFalse(Era.ALLEGRA.codecsImplemented());
  }

  @Test
  void maryWireIdentity() {
    assertEquals("Mary", Era.MARY.displayName());
    assertEquals(3, Era.MARY.telescopeIndex());
    assertEquals(4, Era.MARY.blockArm());
    assertEquals(4, Era.MARY.protocolMajorLow());
    assertEquals(4, Era.MARY.protocolMajorHigh());
    assertFalse(Era.MARY.codecsImplemented());
  }

  @Test
  void alonzoWireIdentity() {
    assertEquals("Alonzo", Era.ALONZO.displayName());
    assertEquals(4, Era.ALONZO.telescopeIndex());
    assertEquals(5, Era.ALONZO.blockArm());
    assertEquals(5, Era.ALONZO.protocolMajorLow());
    assertEquals(6, Era.ALONZO.protocolMajorHigh()); // intra-era HF 5→6
    assertFalse(Era.ALONZO.codecsImplemented());
  }

  @Test
  void babbageWireIdentity() {
    assertEquals("Babbage", Era.BABBAGE.displayName());
    assertEquals(5, Era.BABBAGE.telescopeIndex());
    assertEquals(6, Era.BABBAGE.blockArm());
    assertEquals(7, Era.BABBAGE.protocolMajorLow());
    assertEquals(8, Era.BABBAGE.protocolMajorHigh()); // Vasil 7, Valentine 8
    assertFalse(Era.BABBAGE.codecsImplemented());
  }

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
  void byronIsBlockArmZeroTheOneException() {
    // Byron occupies cardanoBlock arm 0 with no arm 1, so its block arm equals its telescope index.
    assertEquals(Era.BYRON.telescopeIndex(), Era.BYRON.blockArm());
    assertEquals(0, Era.BYRON.blockArm());
  }

  @Test
  void blockArmIsTelescopeIndexPlusOneForShelleyBasedEras() {
    // Every Shelley-based era (Shelley…Dijkstra) is arm = telescope + 1; Byron is the exception.
    for (Era e : Era.values()) {
      if (e == Era.BYRON) {
        continue;
      }
      assertEquals(e.telescopeIndex() + 1, e.blockArm(), e.displayName());
    }
  }

  @Test
  void onlyConwayHasCodecsImplemented() {
    for (Era e : Era.values()) {
      assertEquals(e == Era.CONWAY, e.codecsImplemented(), e.displayName());
    }
  }

  @Test
  void beanCanForgeConwayAndDijkstra() {
    // T1.2 (#48): the producer can forge BOTH Conway (arm 7) and Dijkstra (arm 8, the Leios ranking
    // block) — distinct from codecsImplemented, which (decode/validate) is still Conway-only. Every
    // other modelled era is not forgeable.
    for (Era e : Era.values()) {
      assertEquals(e == Era.CONWAY || e == Era.DIJKSTRA, e.forgeImplemented(), e.displayName());
    }
  }

  @Test
  void highestForgeableProtocolMajorIsDijkstrasTop() {
    // The producer-spine refuse guard derives its supported-forge ceiling from the registry, not a
    // hard-coded constant: the highest major of any forge-implemented era — Dijkstra's 12 (NOT
    // Conway's 11). So a Dijkstra major is a FORGE era, not a refuse era.
    assertEquals(Era.DIJKSTRA.protocolMajorHigh(), Era.highestForgeableProtocolMajor());
    assertEquals(12, Era.highestForgeableProtocolMajor());
  }

  @Test
  void aDijkstraMajorIsNotARefuseMajorForForging() {
    // The forge-vs-refuse predicate: at major 12 (Dijkstra) the producer must NOT refuse; beyond it
    // (an era bean does not implement) it must.
    assertTrue(12 <= Era.highestForgeableProtocolMajor(), "Dijkstra major 12 is forgeable");
    assertFalse(13 <= Era.highestForgeableProtocolMajor(), "a post-Dijkstra major is a refuse era");
  }

  @Test
  void resolvesByTelescopeIndex() {
    assertEquals(Optional.of(Era.BYRON), Era.forTelescopeIndex(0));
    assertEquals(Optional.of(Era.SHELLEY), Era.forTelescopeIndex(1));
    assertEquals(Optional.of(Era.ALLEGRA), Era.forTelescopeIndex(2));
    assertEquals(Optional.of(Era.MARY), Era.forTelescopeIndex(3));
    assertEquals(Optional.of(Era.ALONZO), Era.forTelescopeIndex(4));
    assertEquals(Optional.of(Era.BABBAGE), Era.forTelescopeIndex(5));
    assertEquals(Optional.of(Era.CONWAY), Era.forTelescopeIndex(6));
    assertEquals(Optional.of(Era.DIJKSTRA), Era.forTelescopeIndex(7));
  }

  @Test
  void resolvesByBlockArm() {
    assertEquals(Optional.of(Era.BYRON), Era.forBlockArm(0));
    assertEquals(Optional.of(Era.SHELLEY), Era.forBlockArm(2));
    assertEquals(Optional.of(Era.ALLEGRA), Era.forBlockArm(3));
    assertEquals(Optional.of(Era.MARY), Era.forBlockArm(4));
    assertEquals(Optional.of(Era.ALONZO), Era.forBlockArm(5));
    assertEquals(Optional.of(Era.BABBAGE), Era.forBlockArm(6));
    assertEquals(Optional.of(Era.CONWAY), Era.forBlockArm(7));
    assertEquals(Optional.of(Era.DIJKSTRA), Era.forBlockArm(8));
  }

  @Test
  void resolvesByProtocolMajor() {
    assertEquals(Optional.of(Era.BYRON), Era.forProtocolMajor(0));
    assertEquals(Optional.of(Era.BYRON), Era.forProtocolMajor(1));
    assertEquals(Optional.of(Era.SHELLEY), Era.forProtocolMajor(2));
    assertEquals(Optional.of(Era.ALLEGRA), Era.forProtocolMajor(3));
    assertEquals(Optional.of(Era.MARY), Era.forProtocolMajor(4));
    assertEquals(Optional.of(Era.ALONZO), Era.forProtocolMajor(5));
    assertEquals(Optional.of(Era.ALONZO), Era.forProtocolMajor(6));
    assertEquals(Optional.of(Era.BABBAGE), Era.forProtocolMajor(7));
    assertEquals(Optional.of(Era.BABBAGE), Era.forProtocolMajor(8));
    assertEquals(Optional.of(Era.CONWAY), Era.forProtocolMajor(9));
    assertEquals(Optional.of(Era.CONWAY), Era.forProtocolMajor(11));
    assertEquals(Optional.of(Era.DIJKSTRA), Era.forProtocolMajor(12));
  }

  @Test
  void unknownIndicesAreEmptyNotMisattributed() {
    // Block arm 1 genuinely does not exist (Byron is arm 0, Shelley jumps to arm 2).
    assertEquals(Optional.empty(), Era.forBlockArm(1));
    // Beyond the modelled range, and negatives, resolve to empty — never misattributed.
    assertEquals(Optional.empty(), Era.forTelescopeIndex(8));
    assertEquals(Optional.empty(), Era.forTelescopeIndex(-1));
    assertEquals(Optional.empty(), Era.forBlockArm(9));
    assertEquals(Optional.empty(), Era.forProtocolMajor(13)); // beyond Dijkstra
    assertEquals(Optional.empty(), Era.forProtocolMajor(-1));
  }
}
