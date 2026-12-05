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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * R4-S5-1: a batch containing a Byron epoch-boundary block (EBB) holds more blocks than slots —
 * the EBB shares its successor's slot — so the slot-span heuristic ({@link
 * BlockFetchClient#maxBlocksFor}) under-counts it. Production batch callers thread the known batch
 * size into the explicit-{@code maxBlocks} overload; these tests pin both sides of that contract:
 * the batch-count path accepts the EBB batch, and anything over {@code maxBlocks} still fails
 * closed with {@link ProtocolException}.
 */
final class BlockFetchByronEbbBatchCountTest {

  /** A message source draining a fixed queue (then failing loudly if over-drained). */
  private static Supplier<BlockFetchMessage> source(List<BlockFetchMessage> messages) {
    Deque<BlockFetchMessage> q = new ArrayDeque<>(messages);
    return () -> {
      if (q.isEmpty()) {
        throw new AssertionError("collectBatch read past the supplied messages");
      }
      return q.removeFirst();
    };
  }

  /**
   * The EBB and its successor share slot 100: {@code batch.size() == 2} but {@code to.slot -
   * from.slot + 1 == 1}. The slot-span heuristic allows only one block, while the batch-count path
   * ({@code maxBlocks == 2}, what a caller holding two headers passes) accepts both blocks in
   * order.
   */
  @Test
  void ebbBatchSucceedsOnTheBatchCountPath() {
    Point from = Point.at(100, new byte[] {1});
    Point to = Point.at(100, new byte[] {2});
    assertEquals(
        1,
        BlockFetchClient.maxBlocksFor(from, to),
        "the slot-span heuristic under-counts an EBB batch to one block");

    List<BlockFetchMessage> batch =
        List.of(
            new BlockFetchMessage.StartBatch(),
            new BlockFetchMessage.Block(new byte[] {(byte) 0xEB, (byte) 0xBB}),
            new BlockFetchMessage.Block(new byte[] {0x01}),
            new BlockFetchMessage.BatchDone());
    List<byte[]> got = BlockFetchClient.collectBatch(source(batch), 2);

    assertEquals(2, got.size(), "the batch-count path must accept the two-block EBB batch");
    assertEquals((byte) 0xEB, got.get(0)[0]);
    assertEquals((byte) 0x01, got.get(1)[0]);
  }

  /** Anything over {@code maxBlocks} still fails closed — the bound is a cap, not a hint. */
  @Test
  void exceedingMaxBlocksStillFailsClosed() {
    List<BlockFetchMessage> batch =
        List.of(
            new BlockFetchMessage.StartBatch(),
            new BlockFetchMessage.Block(new byte[] {1}),
            new BlockFetchMessage.Block(new byte[] {2}),
            new BlockFetchMessage.Block(new byte[] {3}));
    ProtocolException ex =
        assertThrows(
            ProtocolException.class, () -> BlockFetchClient.collectBatch(source(batch), 2));
    assertTrue(ex.getMessage().contains("exceeds the requested range"), ex.getMessage());
  }
}
