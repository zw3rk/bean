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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * W42-10: the only kept Leios generation is W42. A 24-key count is detected as W42 and {@link
 * LeiosPrototype#arm} accepts it. A key count other than 24 is refused. The assertion property does
 * not select and does not arm.
 */
final class LeiosPrototypeW41Test {

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
    System.clearProperty(LeiosPrototype.PROPERTY);
  }

  @Test
  void sixteenKeysAreRefusedAndTwentyFourDeclareW42() {
    assertEquals(LeiosPrototype.W42, LeiosPrototype.forDijkstraKeyCount(24));
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.forDijkstraKeyCount(16));
  }

  @Test
  void anyOtherKeyCountIsRefused() {
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.forDijkstraKeyCount(4));
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.forDijkstraKeyCount(15));
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.forDijkstraKeyCount(16));
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.forDijkstraKeyCount(23));
  }

  @Test
  void retiredOverrideNamesAreRefused() {
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.resolveOverride("w35"));
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.resolveOverride("w36"));
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.resolveOverride("2026w36"));
    assertThrows(
        IllegalArgumentException.class, () -> LeiosPrototype.resolveOverride("prototype-2026w36"));
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.resolveOverride("w41"));
    assertThrows(
        IllegalArgumentException.class, () -> LeiosPrototype.resolveOverride("rc-2026w41"));
    assertEquals(LeiosPrototype.W42, LeiosPrototype.resolveOverride("w42").orElseThrow());
  }

  /** (+) Only W42 arms: a 24-key count arms, and any other count is refused. */
  @Test
  void onlyW42Arms() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    assertEquals(LeiosPrototype.W42, LeiosPrototype.active());
    assertFalse(LeiosPrototype.NONE.atLeast(LeiosPrototype.W42));
    LeiosPrototype.resetForTesting();
    assertThrows(
        IllegalArgumentException.class,
        () -> LeiosPrototype.arm(LeiosPrototype.forDijkstraKeyCount(16)));
  }

  @Test
  void anUnarmedReaderIgnoresTheAssertionProperty() {
    System.setProperty(LeiosPrototype.PROPERTY, "w42");
    assertEquals(LeiosPrototype.NONE, LeiosPrototype.active());
    assertFalse(LeiosPrototype.active().atLeast(LeiosPrototype.W42));
  }
}
