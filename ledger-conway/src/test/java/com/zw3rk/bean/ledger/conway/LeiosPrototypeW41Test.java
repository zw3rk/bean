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
 * LF4a (w41 batch 1): rc-2026w41 is a recognised generation that this build refuses to run.
 *
 * <p>The genesis rule: cardano-ledger {@code 505fa72260632fca6df33e18e18719730bf9a460} {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:442-468} requires the nine Leios keys
 * AND eight more ({@code :460-467}); {@code d93c6546} {@code :361-379} (and bean's pin {@code
 * a8202cd7f3}, same lines) requires the nine and none of the eight. Until the w41 wire, header and
 * ledger rules exist (the delta's batches 2-8), arming W41 stops the process: a node that read w41
 * and ran w36 would fork off the network on its first Leios message.
 */
final class LeiosPrototypeW41Test {

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  /** (−) The genesis with both groups declares W42, the 24-key shape. */
  @Test
  void bothParameterGroupsDeclareW42() {
    assertEquals(LeiosPrototype.W42, LeiosPrototype.forDijkstraGenesis(true, true));
  }

  /** (+) The neighbours: the nine alone are W36, none is W35, as before. */
  @Test
  void theW36AndW35ShapesAreUnchanged() {
    assertEquals(LeiosPrototype.W36, LeiosPrototype.forDijkstraGenesis(true, false));
    assertEquals(LeiosPrototype.W35, LeiosPrototype.forDijkstraGenesis(false, false));
    assertEquals(LeiosPrototype.W36, LeiosPrototype.forDijkstraGenesis(true));
    assertEquals(LeiosPrototype.W35, LeiosPrototype.forDijkstraGenesis(false));
  }

  /** (−) The w41 group without the Leios group is no generation's genesis. */
  @Test
  void theW41GroupWithoutTheLeiosGroupIsRefused() {
    assertThrows(
        IllegalArgumentException.class, () -> LeiosPrototype.forDijkstraGenesis(false, true));
  }

  /** (+) The override names w41 in the delta's spellings. */
  @Test
  void theOverrideReadsW41() {
    assertEquals(LeiosPrototype.W41, LeiosPrototype.resolveOverride("w41").orElseThrow());
    assertEquals(LeiosPrototype.W41, LeiosPrototype.resolveOverride(" W41 ").orElseThrow());
    assertEquals(LeiosPrototype.W41, LeiosPrototype.resolveOverride("rc-2026w41").orElseThrow());
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.resolveOverride("w42"));
    assertTrue(e.getMessage().contains("w41"), e.getMessage());
  }

  /** (−) Arming W41 is refused with the operator's message, and nothing is armed. */
  @Test
  void armingW41IsRefusedAsRecognisedNotYetSupported() {
    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> LeiosPrototype.arm(LeiosPrototype.W41));
    assertTrue(e.getMessage().contains("recognised, not yet supported"), e.getMessage());
    assertEquals(LeiosPrototype.NONE, LeiosPrototype.active(), "a refused arm arms nothing");
  }

  /** (−) Arming W42 is refused the same way, and nothing is armed. */
  @Test
  void armingW42IsRefusedAsRecognisedNotYetSupported() {
    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> LeiosPrototype.arm(LeiosPrototype.W42));
    assertTrue(e.getMessage().contains("recognised, not yet supported"), e.getMessage());
    assertTrue(e.getMessage().contains("W42"), e.getMessage());
    assertEquals(LeiosPrototype.NONE, LeiosPrototype.active(), "a refused arm arms nothing");
    assertFalse(LeiosPrototype.active().atLeast(LeiosPrototype.W36));
    assertFalse(LeiosPrototype.active().atLeast(LeiosPrototype.W42));
  }

  /** (+) W35 and W36 still arm. */
  @Test
  void w35AndW36StillArm() {
    LeiosPrototype.arm(LeiosPrototype.W36);
    assertEquals(LeiosPrototype.W36, LeiosPrototype.active());
    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W35);
    assertEquals(LeiosPrototype.W35, LeiosPrototype.active());
  }

  /** W41 is of the respin line: every rule w36 introduced and w41 kept answers for it. */
  @Test
  void w41IsAtLeastW36() {
    assertTrue(LeiosPrototype.W41.atLeast(LeiosPrototype.W36));
    assertTrue(LeiosPrototype.W41.atLeast(LeiosPrototype.W41));
    assertFalse(LeiosPrototype.W36.atLeast(LeiosPrototype.W41));
  }
}
