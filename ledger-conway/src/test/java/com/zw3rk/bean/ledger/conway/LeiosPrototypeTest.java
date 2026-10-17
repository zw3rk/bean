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
        assertThrows(IllegalStateException.class, () -> LeiosPrototype.arm(LeiosPrototype.W35));
    assertTrue(e.getMessage().contains("W36"), e.getMessage());
    assertTrue(e.getMessage().contains("W35"), e.getMessage());
    assertEquals(LeiosPrototype.W36, LeiosPrototype.active(), "the armed mode is not clobbered");
  }

  /**
   * The whole point of deriving the mode from genesis: {@code leiosCommitteeSize} is a REQUIRED key
   * of the w36 {@code UpgradeDijkstraPParams} JSON (cardano-ledger {@code
   * 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:373}) and does not exist in the w35
   * one, so its presence IS the network's declaration.
   */
  @Test
  void theModeIsDerivedFromTheGenesisSentinelKey() {
    assertEquals(LeiosPrototype.W36, LeiosPrototype.forDijkstraGenesis(true));
    assertEquals(LeiosPrototype.W35, LeiosPrototype.forDijkstraGenesis(false));
  }

  @Test
  void theOverrideParsesBothSpellingsAndRefusesAnythingElse() {
    assertEquals(LeiosPrototype.W35, LeiosPrototype.resolveOverride("w35").orElseThrow());
    assertEquals(LeiosPrototype.W35, LeiosPrototype.resolveOverride(" W35 ").orElseThrow());
    assertEquals(LeiosPrototype.W36, LeiosPrototype.resolveOverride("w36").orElseThrow());
    assertTrue(LeiosPrototype.resolveOverride(null).isEmpty());
    assertTrue(LeiosPrototype.resolveOverride("  ").isEmpty());
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.resolveOverride("w37"));
    assertTrue(e.getMessage().contains("cardano.bean.leios.prototype"), e.getMessage());
  }

  /**
   * An explicit override is the operator's word and outranks whatever genesis says — the boot
   * sequence composes the two exactly this way (see {@code FullNodeMain}).
   */
  @Test
  void anOverrideWinsOverTheGenesisDerivedMode() {
    LeiosPrototype fromGenesis = LeiosPrototype.forDijkstraGenesis(false);
    LeiosPrototype.arm(LeiosPrototype.resolveOverride("w36").orElse(fromGenesis));
    assertEquals(LeiosPrototype.W36, LeiosPrototype.active());
  }
}
