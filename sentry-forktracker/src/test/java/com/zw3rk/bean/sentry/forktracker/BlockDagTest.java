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
package com.zw3rk.bean.sentry.forktracker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

final class BlockDagTest {

  private static byte[] h(int b) {
    byte[] out = new byte[32];
    Arrays.fill(out, (byte) b);
    return out;
  }

  @Test
  void secondChildOfAParentIsAFork() {
    BlockDag dag = new BlockDag("preview");
    byte[] parent = h(0x01);
    assertTrue(dag.addHeader(h(0x0A), parent, 100, 10).isEmpty(), "first child: no fork yet");

    Optional<ForkEvent> fork = dag.addHeader(h(0x0B), parent, 100, 10);
    assertTrue(fork.isPresent(), "a second distinct child of the same parent is a fork");
    assertEquals("preview", fork.get().network());
    assertEquals("fork_created", fork.get().kind());
    assertEquals("01".repeat(32), fork.get().anchorHash());
    assertEquals(2, fork.get().related().size());

    assertTrue(dag.addHeader(h(0x0C), parent, 100, 10).isEmpty(), "the fork is reported once");
  }

  @Test
  void duplicateSightingsAndGenesisDoNotFork() {
    BlockDag dag = new BlockDag("preview");
    byte[] parent = h(0x01);
    dag.addHeader(h(0x0A), parent, 100, 10);
    assertTrue(
        dag.addHeader(h(0x0A), parent, 100, 10).isEmpty(),
        "re-sighting the same block is not a fork");

    // Two genesis successors (empty parent) are not a fork.
    BlockDag genesis = new BlockDag("preview");
    genesis.addHeader(h(0x0A), new byte[0], 1, 0);
    assertTrue(genesis.addHeader(h(0x0B), new byte[0], 1, 0).isEmpty());
  }
}
