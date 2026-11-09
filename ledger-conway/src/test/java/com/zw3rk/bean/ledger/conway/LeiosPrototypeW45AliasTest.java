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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * rc-2026w45 changes no genesis, wire or ledger rule (its CHANGELOG: "No resync, no respin"), so
 * {@code w45}, {@code 2026w45} and {@code rc-2026w45} are aliases for the W42 line, exactly like
 * the w44 names.
 */
final class LeiosPrototypeW45AliasTest {

  @AfterEach
  void clear() {
    System.clearProperty(LeiosPrototype.PROPERTY);
  }

  @Test
  void w45NamesResolveToTheW42Line() {
    for (String name : new String[] {"w45", "2026w45", "rc-2026w45", " W45 ", "RC-2026W45"}) {
      assertEquals(LeiosPrototype.W42, LeiosPrototype.resolveOverride(name).orElseThrow(), name);
    }
  }

  @Test
  void w45AgainstA24KeyGenesisBootsAndAgainstNoLeiosIsRefused() {
    System.setProperty(LeiosPrototype.PROPERTY, "rc-2026w45");
    assertDoesNotThrow(
        () -> LeiosPrototype.requireAssertionAgrees(LeiosPrototype.forDijkstraKeyCount(24)));
    assertThrows(
        IllegalStateException.class,
        () -> LeiosPrototype.requireAssertionAgrees(LeiosPrototype.NONE));
  }

  @Test
  void neighbouringNamesStillThrow() {
    for (String name : new String[] {"w45x", "w46", "2026w46", "rc-2026w45-1", "w41", "w36"}) {
      assertThrows(
          IllegalArgumentException.class, () -> LeiosPrototype.resolveOverride(name), name);
    }
  }
}
