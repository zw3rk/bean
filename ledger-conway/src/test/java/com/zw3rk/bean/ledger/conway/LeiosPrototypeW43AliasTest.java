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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * rc-2026w43 is byte- and rule-identical to the W42 line (owner decision 2026-10-26): {@code w43},
 * {@code 2026w43} and {@code rc-2026w43} are aliases that assert the W42 line, nothing more. So are
 * {@code w44}, {@code 2026w44} and {@code rc-2026w44}: rc-2026w44 changes no genesis, wire or
 * ledger rule (no respin), and before the alias {@code -Dcardano.bean.leios.prototype=w44} refused
 * the boot.
 */
final class LeiosPrototypeW43AliasTest {

  @AfterEach
  void clear() {
    System.clearProperty(LeiosPrototype.PROPERTY);
  }

  @Test
  void w43NamesResolveToTheW42Line() {
    for (String name : new String[] {"w43", "2026w43", "rc-2026w43", " W43 ", "RC-2026W43"}) {
      assertEquals(LeiosPrototype.W42, LeiosPrototype.resolveOverride(name).orElseThrow(), name);
    }
  }

  @Test
  void w43AgainstA24KeyGenesisBoots() {
    System.setProperty(LeiosPrototype.PROPERTY, "w43");
    LeiosPrototype detected = LeiosPrototype.forDijkstraKeyCount(24);
    assertDoesNotThrow(() -> LeiosPrototype.requireAssertionAgrees(detected));
  }

  @Test
  void w43AgainstAnyOtherGenesisShapeIsRefused() {
    System.setProperty(LeiosPrototype.PROPERTY, "w43");
    // A non-24-key genesis declares no generation at all ...
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.forDijkstraKeyCount(16));
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.forDijkstraKeyCount(25));
    // ... and a boot that detected no Leios generation contradicts the assertion, as w42 does.
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> LeiosPrototype.requireAssertionAgrees(LeiosPrototype.NONE));
    assertTrue(e.getMessage().contains("W42"), e.getMessage());
  }

  @Test
  void w44NamesResolveToTheW42Line() {
    for (String name :
        new String[] {
          "w44", "2026w44", "rc-2026w44", " W44 ", "RC-2026W44", "w45", "2026w45", "rc-2026w45"
        }) {
      assertEquals(LeiosPrototype.W42, LeiosPrototype.resolveOverride(name).orElseThrow(), name);
    }
  }

  @Test
  void w44AgainstA24KeyGenesisBootsAndAgainstNoLeiosIsRefused() {
    System.setProperty(LeiosPrototype.PROPERTY, "rc-2026w44");
    assertDoesNotThrow(
        () -> LeiosPrototype.requireAssertionAgrees(LeiosPrototype.forDijkstraKeyCount(24)));
    assertThrows(
        IllegalStateException.class,
        () -> LeiosPrototype.requireAssertionAgrees(LeiosPrototype.NONE));
  }

  @Test
  void unknownNamesStillThrow() {
    for (String name :
        new String[] {
          "w43x", "w44x", "w46", "rc-2026w44-1", "w41", "w36"
        }) {
      assertThrows(
          IllegalArgumentException.class, () -> LeiosPrototype.resolveOverride(name), name);
    }
  }
}
