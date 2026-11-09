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
package com.zw3rk.bean.testkit.ledgerrules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * ZD237: {@code Node.toU} threw a raw NullPointerException for a JSON null, crashing the fixture
 * load without the documented {@link FixtureFormatException} naming the fixture and path. (+) an
 * in-range integer converts. (-) null and an out-of-range integer are a {@link
 * FixtureFormatException} that names the fixture.
 */
final class Regression_zd237_node_null_integer_names_the_fixture {

  private static Node node() {
    return Node.of("fixture-7", "$.proposals", Map.of());
  }

  @Test
  void anInRangeIntegerConverts() {
    assertEquals(5L, node().toU("expires", 5L, 10));
  }

  @Test
  void aNullIsAFixtureFormatExceptionNamingTheFixture() {
    FixtureFormatException e =
        assertThrows(FixtureFormatException.class, () -> node().toU("expires", null, 10));
    assertTrue(e.getMessage().contains("fixture-7"), e.getMessage());
    assertTrue(e.getMessage().contains("expires"), e.getMessage());
  }

  @Test
  void anOutOfRangeIntegerStillFails() {
    assertThrows(FixtureFormatException.class, () -> node().toU("expires", 11L, 10));
  }
}
