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

import static org.junit.jupiter.api.Assertions.*;

import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Q28: the chunks a turbo run holds in memory are bounded in bytes, not only in count.
 *
 * <p>Bean-only tooling: the Haskell node has no chunk-mirror sync, so there is no rule to cite at
 * the pin (cardano-ledger a8202cd7f3) or at the relays' revision. With the oldest chunk slow, the
 * other fetchers must stop starting fetches once the budget is reserved.
 */
final class Regression_b127_q28_turbo_bounds_the_chunks_it_holds_in_bytes {

  static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);

  /** A linked chain of {@code n} empty-body Conway blocks, starting at the chain start. */
  static List<byte[]> chain(int n) {
    List<byte[]> out = new ArrayList<>();
    byte[] prev = new byte[0];
    for (int i = 0; i < n; i++) {
      byte[] b = SyntheticConwayChain.block(i, 10L + i, prev, 0x30 + i, ISSUER, 3);
      out.add(b);
      prev = SyntheticConwayChain.hashOf(b);
    }
    return out;
  }

  static byte[] chunkOf(List<byte[]> blocks) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    for (byte[] b : blocks) {
      o.writeBytes(b);
    }
    return o.toByteArray();
  }

  static ChunkSource source(byte[]... chunks) {
    return new ChunkSource() {
      @Override
      public long chunkCount() {
        return chunks.length;
      }

      @Override
      public byte[] fetchChunk(long index) {
        return chunks[(int) index];
      }
    };
  }

  @Test
  void aSlowOldestChunkDoesNotLetTheWindowFillPastTheByteBudget(@TempDir Path dir)
      throws Exception {
    List<byte[]> c = chain(12);
    byte[][] chunks = new byte[12][];
    int max = 0;
    for (int i = 0; i < 12; i++) {
      chunks[i] = chunkOf(List.of(c.get(i)));
      max = Math.max(max, chunks[i].length);
    }
    CountDownLatch oldest = new CountDownLatch(1);
    AtomicInteger othersFetched = new AtomicInteger();
    ChunkSource src =
        new ChunkSource() {
          @Override
          public long chunkCount() {
            return 12;
          }

          @Override
          public byte[] fetchChunk(long index) {
            if (index == 0) {
              try {
                oldest.await();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            } else {
              othersFetched.incrementAndGet();
            }
            return chunks[(int) index];
          }
        };
    try (ImmutableDb db = new ImmutableDb(dir.resolve("t.db"))) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      TurboChunkSync turbo = new TurboChunkSync(src, store, 4, (long) (max * 2.5), max);
      Thread t = new Thread(() -> turbo.run(0));
      t.start();
      Thread.sleep(700);
      assertTrue(
          othersFetched.get() <= 2,
          "fetches that finished while the oldest chunk is stalled: " + othersFetched.get());
      oldest.countDown();
      t.join(30_000);
      assertEquals(12, db.size(), "everything is stored once the oldest chunk arrives");
    }
  }

  @Test
  void smallChunksSyncUnderTheDefaultBudget(@TempDir Path dir) {
    List<byte[]> c = chain(6);
    ChunkSource src = source(chunkOf(c.subList(0, 3)), chunkOf(c.subList(3, 6)));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("t.db"))) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      assertEquals(2, new TurboChunkSync(src, store, 2).run(0).chunksApplied());
    }
  }

  /**
   * An HTTP body may weigh up to 256 MiB, so a run on a mirror must reserve that much per fetch
   * before the body is known; a local directory keeps the Mithril-sized assumption.
   */
  @Test
  void aMirrorRunAssumesTheLargestBodyTheSourceAccepts() {
    assertTrue(TurboChunkSyncMain.expectedChunkBytes(true) >= 256L << 20);
    assertEquals(
        TurboChunkSync.DEFAULT_EXPECTED_CHUNK_BYTES, TurboChunkSyncMain.expectedChunkBytes(false));
  }

  /** Bodies larger than the default assumption stay within the budget when it is pessimistic. */
  @Test
  void bodiesLargerThanTheDefaultAssumptionStayWithinTheBudget(@TempDir Path dir) throws Exception {
    List<byte[]> c = chain(8);
    byte[][] chunks = new byte[8][];
    long total = 0;
    for (int i = 0; i < 8; i++) {
      // pad each chunk body (trailing zero bytes are not a block) is not decodable, so use blocks
      chunks[i] = chunkOf(List.of(c.get(i)));
      total = Math.max(total, chunks[i].length);
    }
    CountDownLatch oldest = new CountDownLatch(1);
    AtomicInteger others = new AtomicInteger();
    long body = total;
    ChunkSource src =
        new ChunkSource() {
          @Override
          public long chunkCount() {
            return 8;
          }

          @Override
          public byte[] fetchChunk(long index) {
            if (index == 0) {
              try {
                oldest.await();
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
      // the assumption is the largest body: two bodies fit, so one other fetch may run
      TurboChunkSync turbo = new TurboChunkSync(src, store, 4, body * 2, body);
      Thread t = new Thread(() -> turbo.run(0));
      t.start();
      Thread.sleep(500);
      assertTrue(others.get() <= 1, "fetches past the oldest: " + others.get());
      oldest.countDown();
      t.join(30_000);
      assertEquals(8, db.size());
    }
  }
}
