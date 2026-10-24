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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * A rule that a generation introduced and its successors kept is tested with {@link
 * LeiosPrototype#atLeast}, never with {@code == W42}. The order is {@code NONE}, then {@code W42}.
 * {@code NONE} is below it.
 */
final class LeiosPrototypeAtLeastTest {

  /** (+) W42 answers for itself. NONE answers for nothing. */
  @Test
  void aGenerationIsAtLeastItselfAndEveryEarlierOne() {
    for (LeiosPrototype p : LeiosPrototype.values()) {
      assertTrue(p.atLeast(p), p + " is at least itself");
      if (p == LeiosPrototype.NONE) {
        assertFalse(p.atLeast(LeiosPrototype.W42), "NONE is not a Leios generation");
      } else {
        assertTrue(p.atLeast(LeiosPrototype.W42), p + " is at least W42");
      }
    }
    assertTrue(LeiosPrototype.W42.atLeast(LeiosPrototype.W42));
  }

  /** (−) A non-Leios node is not on the respin line: every W42 rule stays off. */
  @Test
  void nonLeiosIsNotAtLeastW42() {
    assertFalse(LeiosPrototype.NONE.atLeast(LeiosPrototype.W42));
  }

  @Test
  void aNullGenerationIsRefused() {
    assertThrows(NullPointerException.class, () -> LeiosPrototype.W42.atLeast(null));
  }
}
