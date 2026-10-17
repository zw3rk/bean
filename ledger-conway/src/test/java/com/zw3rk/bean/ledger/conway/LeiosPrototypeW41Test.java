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
 * W42-0′: the kept Leios generations are W36 and W42. A 24-key count is detected as W42 and refused
 * at {@link LeiosPrototype#arm} until W42-10, unless {@link LeiosPrototype#ALLOW_INCOMPLETE_W42} is
 * {@code true}. A key count other than 16 or 24 is refused. The assertion property does not select
 * and does not arm W42.
 */
final class LeiosPrototypeW41Test {

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
    System.clearProperty(LeiosPrototype.PROPERTY);
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
  }

  @Test
  void sixteenKeysDeclareW36AndTwentyFourDeclareW42() {
    assertEquals(LeiosPrototype.W36, LeiosPrototype.forDijkstraKeyCount(16));
    assertEquals(LeiosPrototype.W42, LeiosPrototype.forDijkstraKeyCount(24));
  }

  @Test
  void anyOtherKeyCountIsRefused() {
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.forDijkstraKeyCount(4));
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.forDijkstraKeyCount(15));
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.forDijkstraKeyCount(23));
  }

  @Test
  void retiredOverrideNamesAreRefused() {
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.resolveOverride("w35"));
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.resolveOverride("w41"));
    assertThrows(
        IllegalArgumentException.class, () -> LeiosPrototype.resolveOverride("rc-2026w41"));
    assertEquals(LeiosPrototype.W42, LeiosPrototype.resolveOverride("w42").orElseThrow());
  }

  /** (−) Arming W42 with no opt-in refuses and leaves the process unarmed. */
  @Test
  void armingW42IsRefusedUntilW42_10() {
    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> LeiosPrototype.arm(LeiosPrototype.W42));
    assertTrue(e.getMessage().contains("W42-10"), e.getMessage());
    assertTrue(e.getMessage().contains(LeiosPrototype.ALLOW_INCOMPLETE_W42), e.getMessage());
    assertEquals(LeiosPrototype.NONE, LeiosPrototype.active());
    System.setProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42, "false");
    assertThrows(IllegalStateException.class, () -> LeiosPrototype.arm(LeiosPrototype.W42));
    System.setProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42, "1");
    assertThrows(IllegalStateException.class, () -> LeiosPrototype.arm(LeiosPrototype.W42));
    assertEquals(LeiosPrototype.NONE, LeiosPrototype.active());
  }

  /** (+) The dev/test opt-in arms W42. A later arm of the same generation stays idempotent. */
  @Test
  void armingW42SucceedsWhenTheIncompleteOptInIsSet() {
    System.setProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42, "true");
    LeiosPrototype.arm(LeiosPrototype.W42);
    assertEquals(LeiosPrototype.W42, LeiosPrototype.active());
    assertTrue(LeiosPrototype.W42.atLeast(LeiosPrototype.W36));
    assertTrue(LeiosPrototype.W42.atLeast(LeiosPrototype.W42));
    assertFalse(LeiosPrototype.W36.atLeast(LeiosPrototype.W42));
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.arm(LeiosPrototype.W42);
    assertEquals(LeiosPrototype.W42, LeiosPrototype.active());
  }

  @Test
  void w36ArmsAndW42DoesNotWithoutTheOptIn() {
    LeiosPrototype.arm(LeiosPrototype.W36);
    assertEquals(LeiosPrototype.W36, LeiosPrototype.active());
    LeiosPrototype.resetForTesting();
    assertThrows(IllegalStateException.class, () -> LeiosPrototype.arm(LeiosPrototype.W42));
    assertEquals(LeiosPrototype.NONE, LeiosPrototype.active());
  }

  @Test
  void anUnarmedReaderIgnoresTheAssertionProperty() {
    System.setProperty(LeiosPrototype.PROPERTY, "w42");
    assertEquals(LeiosPrototype.NONE, LeiosPrototype.active());
    assertFalse(LeiosPrototype.active().atLeast(LeiosPrototype.W36));
    assertFalse(LeiosPrototype.active().atLeast(LeiosPrototype.W42));
  }
}
