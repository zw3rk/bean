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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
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

  /**
   * AR4-09a, made testable (A3 of the de-static plan): the process-wide budget used to be two
   * private statics, unreachable from a test. Over a PRIVATE {@link FetchInflightBudget} instead: a
   * batch that holds a 60-byte reservation open blocks a concurrent second batch's own 60-byte
   * reservation from fitting a 100-byte budget (60+60 > 100) — the second must throw with the EXACT
   * message a log-grep may key on. Once the first batch finishes (releasing its 60 bytes), a THIRD
   * sequential 60-byte batch must succeed — proving a batch that throws still releases.
   */
  @Test
  @org.junit.jupiter.api.Timeout(15)
  void concurrentBatchesShareOneBudgetAndAThrownBatchStillReleases() throws InterruptedException {
    FetchInflightBudget budget = new FetchInflightBudget(100);
    CountDownLatch firstReserved = new CountDownLatch(1);
    CountDownLatch releaseFirst = new CountDownLatch(1);

    // A source that hands over a 60-byte block, then — once collectBatch asks for the NEXT
    // message (i.e. only after the block above is already reserved) — signals firstReserved and
    // parks until told to finish, holding its 60-byte reservation open the whole time.
    Supplier<BlockFetchMessage> heldOpen =
        new Supplier<>() {
          private int step;

          @Override
          public BlockFetchMessage get() {
            return switch (step++) {
              case 0 -> new BlockFetchMessage.StartBatch();
              case 1 -> new BlockFetchMessage.Block(new byte[60]);
              case 2 -> {
                firstReserved.countDown();
                try {
                  if (!releaseFirst.await(10, TimeUnit.SECONDS)) {
                    throw new AssertionError("releaseFirst never signalled");
                  }
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  throw new AssertionError(e);
                }
                yield new BlockFetchMessage.BatchDone();
              }
              default -> throw new AssertionError("collectBatch read past the supplied messages");
            };
          }
        };
    Thread first =
        new Thread(() -> BlockFetchClient.collectBatch(heldOpen, 10, budget), "held-open-batch");
    first.start();
    try {
      assertEquals(
          true, firstReserved.await(10, TimeUnit.SECONDS), "the first batch never reserved");

      // (-) A second, concurrent 60-byte batch cannot fit alongside the first's still-open 60-byte
      // reservation (60 + 60 > 100) and must be rejected with the exact message a log-grep keys on.
      ProtocolException ex =
          assertThrows(
              ProtocolException.class,
              () ->
                  BlockFetchClient.collectBatch(
                      source(
                          List.of(
                              new BlockFetchMessage.StartBatch(),
                              new BlockFetchMessage.Block(new byte[60]))),
                      10,
                      budget));
      assertEquals(
          "block-fetch batches exceed the global in-flight byte budget across peers",
          ex.getMessage());
    } finally {
      releaseFirst.countDown();
      first.join(10_000);
    }

    // (+) The first batch's release freed its 60 bytes, and the second batch's own rejected
    // reservation must have rolled itself back too — a THIRD sequential 60-byte batch now fits.
    List<byte[]> third =
        BlockFetchClient.collectBatch(
            source(
                List.of(
                    new BlockFetchMessage.StartBatch(),
                    new BlockFetchMessage.Block(new byte[60]),
                    new BlockFetchMessage.BatchDone())),
            10,
            budget);
    assertEquals(1, third.size());
  }
}
