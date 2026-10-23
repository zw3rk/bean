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
 * LeiosPrototype#atLeast}, never with {@code == W36}, so W42 still answers a W36 rule. The order is
 * {@code NONE}, then {@code W36}, then {@code W42}. {@code NONE} is below both.
 */
final class LeiosPrototypeAtLeastTest {

  /** (+) W36 answers for itself. W42 answers for W36 and for itself. NONE answers for neither. */
  @Test
  void aGenerationIsAtLeastItselfAndEveryEarlierOne() {
    for (LeiosPrototype p : LeiosPrototype.values()) {
      assertTrue(p.atLeast(p), p + " is at least itself");
      if (p == LeiosPrototype.NONE) {
        assertFalse(p.atLeast(LeiosPrototype.W36), "NONE is not a Leios generation");
        assertFalse(p.atLeast(LeiosPrototype.W42));
      } else {
        assertTrue(p.atLeast(LeiosPrototype.W36), p + " is at least W36");
      }
    }
    assertTrue(LeiosPrototype.W36.atLeast(LeiosPrototype.W36));
    assertFalse(LeiosPrototype.W36.atLeast(LeiosPrototype.W42));
    assertTrue(LeiosPrototype.W42.atLeast(LeiosPrototype.W36));
    assertTrue(LeiosPrototype.W42.atLeast(LeiosPrototype.W42));
  }

  /** (−) A non-Leios node is not on the respin line: every W36 rule stays off. */
  @Test
  void nonLeiosIsNotAtLeastW36() {
    assertFalse(LeiosPrototype.NONE.atLeast(LeiosPrototype.W36));
  }

  @Test
  void aNullGenerationIsRefused() {
    assertThrows(NullPointerException.class, () -> LeiosPrototype.W36.atLeast(null));
  }
}
