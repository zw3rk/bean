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
 * w41 batch 0: a rule that a generation introduced and its successors kept is tested with {@link
 * LeiosPrototype#atLeast}, never with {@code == W36}, because an equality test reads every later
 * generation as w35 ({@code reports/leios-w41-delta.md} §6.3). The order is the release order of
 * the upstream prototype tags ({@code prototype-2026w35}, then the {@code prototype-2026w36} respin
 * line that rc-2026w41 continues: cardano-ledger {@code 505fa722} keeps the w36 rules this
 * predicate guards, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Epoch.hs} and
 * {@code TxBody.hs} against {@code d93c6546}).
 */
final class LeiosPrototypeAtLeastTest {

  /** (+) The respin line answers for itself; w36 also answers for w35's place in the order. */
  @Test
  void aGenerationIsAtLeastItselfAndEveryEarlierOne() {
    for (LeiosPrototype p : LeiosPrototype.values()) {
      assertTrue(p.atLeast(p), p + " is at least itself");
      if (p == LeiosPrototype.NONE) {
        assertFalse(p.atLeast(LeiosPrototype.W35), "NONE is not a Leios generation");
        assertFalse(p.atLeast(LeiosPrototype.W36));
        assertFalse(p.atLeast(LeiosPrototype.W42));
      } else {
        assertTrue(p.atLeast(LeiosPrototype.W35), p + " is at least the first generation");
      }
    }
    assertTrue(LeiosPrototype.W36.atLeast(LeiosPrototype.W36));
    assertFalse(LeiosPrototype.W36.atLeast(LeiosPrototype.W42));
    assertTrue(LeiosPrototype.W42.atLeast(LeiosPrototype.W36));
    assertTrue(LeiosPrototype.W42.atLeast(LeiosPrototype.W42));
  }

  /** (−) w35 is not of the respin line: every w36 rule stays off for it. */
  @Test
  void w35IsNotAtLeastW36() {
    assertFalse(LeiosPrototype.W35.atLeast(LeiosPrototype.W36));
  }

  @Test
  void aNullGenerationIsRefused() {
    assertThrows(NullPointerException.class, () -> LeiosPrototype.W36.atLeast(null));
  }
}
