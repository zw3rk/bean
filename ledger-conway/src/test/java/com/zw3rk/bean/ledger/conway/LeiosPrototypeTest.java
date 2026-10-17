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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The Leios prototype-generation switch: which upstream wire generation this bean speaks. Both
 * generations must be reachable from ONE binary, so the mode is data (derived from the network's
 * own genesis) and never a compiled constant.
 */
final class LeiosPrototypeTest {

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
  }

  @Test
  void theUnarmedDefaultIsNonLeios() {
    assertEquals(LeiosPrototype.NONE, LeiosPrototype.active());
    assertFalse(LeiosPrototype.active().atLeast(LeiosPrototype.W36));
    assertFalse(LeiosPrototype.active().atLeast(LeiosPrototype.W42));
  }

  @Test
  void armingSetsTheActiveGeneration() {
    LeiosPrototype.arm(LeiosPrototype.W36);
    assertEquals(LeiosPrototype.W36, LeiosPrototype.active());
  }

  @Test
  void reArmingToTheSameGenerationIsIdempotent() {
    LeiosPrototype.arm(LeiosPrototype.W36);
    LeiosPrototype.arm(LeiosPrototype.W36);
    assertEquals(LeiosPrototype.W36, LeiosPrototype.active());
  }

  @Test
  void reArmingToADifferentGenerationIsRefusedLoudly() {
    LeiosPrototype.arm(LeiosPrototype.W36);
    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> LeiosPrototype.arm(LeiosPrototype.W42));
    assertTrue(e.getMessage().contains("W36"), e.getMessage());
    assertTrue(e.getMessage().contains("W42"), e.getMessage());
    assertEquals(LeiosPrototype.W36, LeiosPrototype.active(), "the armed mode is not clobbered");
  }

  /** 16 top-level keys is W36, 24 is W42, and any other count is refused. */
  @Test
  void theModeIsDerivedFromTheGenesisKeyCount() {
    assertEquals(LeiosPrototype.W36, LeiosPrototype.forDijkstraKeyCount(16));
    assertEquals(LeiosPrototype.W42, LeiosPrototype.forDijkstraKeyCount(24));
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.forDijkstraKeyCount(4));
    assertTrue(e.getMessage().contains("16"), e.getMessage());
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.forDijkstraKeyCount(15));
  }

  @Test
  void theAssertionParsesW36AndW42AndRefusesRetiredNames() {
    assertEquals(LeiosPrototype.W36, LeiosPrototype.resolveOverride("w36").orElseThrow());
    assertEquals(LeiosPrototype.W36, LeiosPrototype.resolveOverride(" W36 ").orElseThrow());
    assertEquals(LeiosPrototype.W42, LeiosPrototype.resolveOverride("w42").orElseThrow());
    assertEquals(LeiosPrototype.W42, LeiosPrototype.resolveOverride("rc-2026w42").orElseThrow());
    assertTrue(LeiosPrototype.resolveOverride(null).isEmpty());
    assertTrue(LeiosPrototype.resolveOverride("  ").isEmpty());
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.resolveOverride("w35"));
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.resolveOverride("w41"));
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.resolveOverride("w37"));
    assertTrue(e.getMessage().contains("cardano.bean.leios.prototype"), e.getMessage());
  }

  /** An assertion that contradicts the genesis is refused. The property does not select. */
  @Test
  void anAssertionThatContradictsTheGenesisIsRefused() {
    System.setProperty(LeiosPrototype.PROPERTY, "w42");
    try {
      IllegalStateException e =
          assertThrows(
              IllegalStateException.class,
              () -> LeiosPrototype.requireAssertionAgrees(LeiosPrototype.W36));
      assertTrue(e.getMessage().contains("W42"), e.getMessage());
      assertTrue(e.getMessage().contains("W36"), e.getMessage());
      assertEquals(LeiosPrototype.NONE, LeiosPrototype.active());
    } finally {
      System.clearProperty(LeiosPrototype.PROPERTY);
    }
  }
}
