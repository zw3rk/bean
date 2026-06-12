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
package com.zw3rk.bean.network.protocols.blockfetch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * N2N-2: the BlockFetch client must not collect an unbounded batch. A malicious peer answering a
 * single-block {@code RequestRange} with {@code StartBatch} + an endless stream of {@code Block}s
 * would otherwise grow the heap without bound; the client caps the batch at the requested range's
 * slot span (Praos: ≤1 block/slot) and a byte budget.
 */
final class BlockFetchClientTest {

  /** A message source draining a fixed queue (then failing loudly if over-drained). */
  private static java.util.function.Supplier<BlockFetchMessage> source(
      List<BlockFetchMessage> messages) {
    Deque<BlockFetchMessage> q = new ArrayDeque<>(messages);
    return () -> {
      if (q.isEmpty()) {
        throw new AssertionError("collectBatch read past the supplied messages");
      }
      return q.removeFirst();
    };
  }

  private static byte[] block(int n) {
    return new byte[] {(byte) n};
  }

  @Test
  void singleSlotRangeAllowsExactlyOneBlock() {
    // from == to → span 1 → at most one block.
    assertEquals(
        1, BlockFetchClient.maxBlocksFor(Point.at(100, new byte[32]), Point.at(100, new byte[32])));
    List<byte[]> got =
        BlockFetchClient.collectBatch(
            source(
                List.of(
                    new BlockFetchMessage.StartBatch(),
                    new BlockFetchMessage.Block(block(1)),
                    new BlockFetchMessage.BatchDone())),
            1);
    assertEquals(1, got.size());
  }

  @Test
  void rejectsMoreBlocksThanTheRequestedRangeCanHold() {
    // A hostile peer streams a second block on a single-block request → ProtocolException.
    ProtocolException ex =
        assertThrows(
            ProtocolException.class,
            () ->
                BlockFetchClient.collectBatch(
                    source(
                        List.of(
                            new BlockFetchMessage.StartBatch(),
                            new BlockFetchMessage.Block(block(1)),
                            new BlockFetchMessage.Block(block(2)))),
                    1));
    assertEquals(true, ex.getMessage().contains("exceeds the requested range"), ex.getMessage());
  }

  @Test
  void slotSpanBoundsTheBatch() {
    // [100, 103] → span 4 → at most four blocks.
    assertEquals(
        4, BlockFetchClient.maxBlocksFor(Point.at(100, new byte[32]), Point.at(103, new byte[32])));
  }

  @Test
  void noBlocksYieldsEmptyBatch() {
    assertEquals(
        List.of(),
        BlockFetchClient.collectBatch(source(List.of(new BlockFetchMessage.NoBlocks())), 1));
  }
}
