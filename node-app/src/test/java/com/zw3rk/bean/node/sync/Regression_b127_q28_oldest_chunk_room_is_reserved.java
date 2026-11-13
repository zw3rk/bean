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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * b127 (the release-checklist flake of {@code Regression_b127_q28_turbo_bounds_the_chunks_it_holds_
 * in_bytes}): the next chunk to apply is always admitted, even over the byte budget. A fetcher of a
 * LATER chunk that reached the budget first therefore spent the room the oldest chunk was about to
 * take, and the run held one body more than the budget allows. Which fetcher reaches the budget
 * first is a scheduler race, so the original test, which assumed the oldest chunk's fetcher goes
 * first, failed whenever the suite's load reordered them.
 *
 * <p>This test makes the bad order deterministic with the {@code beforeAdmission} seam: the oldest
 * chunk's fetcher is held back until two other chunks have been fetched, or for 500 ms. The other
 * fetchers must leave room for the oldest chunk, so only one of them is admitted.
 */
final class Regression_b127_q28_oldest_chunk_room_is_reserved {

  @Test
  @Timeout(60)
  void otherFetchersLeaveRoomForTheOldestChunkEvenWhenTheyReachTheBudgetFirst(@TempDir Path dir)
      throws Exception {
    List<byte[]> c = Regression_b127_q28_turbo_bounds_the_chunks_it_holds_in_bytes.chain(8);
    byte[][] chunks = new byte[8][];
    int max = 0;
    for (int i = 0; i < 8; i++) {
      chunks[i] = Regression_b127_q28_turbo_bounds_the_chunks_it_holds_in_bytes.chunkOf(List.of(c.get(i)));
      max = Math.max(max, chunks[i].length);
    }
    CountDownLatch oldestStalled = new CountDownLatch(1);
    CountDownLatch oldestEntered = new CountDownLatch(1);
    AtomicInteger others = new AtomicInteger();
    ChunkSource src =
        new ChunkSource() {
          @Override
          public long chunkCount() {
            return 8;
          }

          @Override
          public byte[] fetchChunk(long index) {
            if (index == 0) {
              oldestEntered.countDown();
              try {
                oldestStalled.await();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            } else {
              others.incrementAndGet();
            }
            return chunks[(int) index];
          }
        };
    try (ImmutableDb db = new ImmutableDb(dir.resolve("t.db"))) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      // Budget for two bodies; the assumption for an unfetched chunk is the largest body.
      TurboChunkSync turbo =
          new TurboChunkSync(
              src,
              store,
              4,
              (long) max * 2,
              max,
              idx -> {
                if (idx == 0) {
                  long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
                  while (others.get() < 2 && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                  }
                }
              });
      Thread t = new Thread(() -> turbo.run(0));
      t.start();
      assertTrue(oldestEntered.await(30, TimeUnit.SECONDS), "the oldest chunk is admitted");
      Thread.sleep(300); // the others had their chance to start once the oldest held its share
      assertTrue(others.get() <= 1, "fetches that ran while the oldest chunk is stalled: " + others.get());
      oldestStalled.countDown();
      t.join(30_000);
      assertEquals(8, db.size(), "everything is stored once the oldest chunk arrives");
    }
  }
}
