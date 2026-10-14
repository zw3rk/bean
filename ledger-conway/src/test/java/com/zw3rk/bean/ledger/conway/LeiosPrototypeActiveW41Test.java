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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * LF4b (2): {@link LeiosPrototype#active()} must refuse an unarmed {@code w41} override exactly as
 * {@link LeiosPrototype#arm} does. The generation rules: cardano-ledger {@code 505fa722} {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:442-468} (eight more required keys)
 * against pin {@code a8202cd7f3} / relays {@code PParams.hs:361-379} / {@code :261-267}, which do
 * not know them: answering W41 from {@code active()} lets a caller that never armed run w41 rules
 * this build does not implement.
 */
final class LeiosPrototypeActiveW41Test {

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
    System.clearProperty(LeiosPrototype.PROPERTY);
  }

  /** (-) An unarmed w41 override is refused as "recognised, not yet supported". */
  @Test
  void anUnarmedW41OverrideIsRefused() {
    System.setProperty(LeiosPrototype.PROPERTY, "w41");
    IllegalStateException e = assertThrows(IllegalStateException.class, LeiosPrototype::active);
    assertTrue(e.getMessage().contains("recognised, not yet supported"), e.getMessage());
  }

  /** (+) An unarmed w36 override is still answered. */
  @Test
  void anUnarmedW36OverrideIsStillAnswered() {
    System.setProperty(LeiosPrototype.PROPERTY, "w36");
    assertEquals(LeiosPrototype.W36, LeiosPrototype.active());
  }
}
