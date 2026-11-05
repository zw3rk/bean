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
package com.zw3rk.bean.network.protocols.chainsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * Pins the Conway and Dijkstra header estimate. Both eras take the Shelley sum (overhead 7 +
 * encodeListLen 1 + header size + declared body size) plus the hard-fork combinator's 2.
 */
class BlockSizeEstimateTest {

  @Test
  void conwayVector() {
    assertEquals(7 + 1 + 84 + 1_000 + 2, BlockSizeEstimate.conwayOrDijkstra(84, 1_000));
  }

  @Test
  void dijkstraVector() {
    assertEquals(7 + 1 + 120 + 50 + 2, BlockSizeEstimate.conwayOrDijkstra(120, 50));
  }

  @Test
  void rejectsANegativeSize() {
    assertThrows(IllegalArgumentException.class, () -> BlockSizeEstimate.conwayOrDijkstra(-1, 0));
  }
}
