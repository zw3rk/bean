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
package com.zw3rk.bean.index.http;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.InMemoryIndex;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression for the latent off-monitor {@code OgmiosRpc.tip()} read (bean-index 100k-scaling, step
 * 1). {@code tip()} is called directly by the Ogmios health route and the WebSocket firehose, which
 * previously read {@code index.tip()} with no lock. It now reads under the index read lock, so a
 * concurrent write blocks it — this asserts that property (it would not hold against the old code).
 */
class OgmiosRpcLockTest {

  @Test
  @Timeout(10)
  void tipReadsUnderTheIndexLock() throws Exception {
    InMemoryIndex index = new InMemoryIndex();
    OgmiosRpc rpc = new OgmiosRpc(index, null, null);
    CountDownLatch writerHolding = new CountDownLatch(1);
    CountDownLatch releaseWriter = new CountDownLatch(1);
    AtomicBoolean tipReturned = new AtomicBoolean(false);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      pool.submit(
          () ->
              index.write(
                  () -> {
                    writerHolding.countDown();
                    awaitQuietly(releaseWriter);
                  }));
      assertTrue(writerHolding.await(5, TimeUnit.SECONDS), "writer should hold the index lock");
      Future<String> tip =
          pool.submit(
              () -> {
                String t = rpc.tip();
                tipReturned.set(true);
                return t;
              });
      Thread.sleep(250);
      assertFalse(
          tipReturned.get(), "tip() must block while a write holds the lock (it reads under it)");
      releaseWriter.countDown();
      assertNotNull(tip.get(2, TimeUnit.SECONDS));
      assertTrue(tipReturned.get(), "tip() should return once the write releases");
    } finally {
      pool.shutdownNow();
    }
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(5, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
