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

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.InMemoryIndex;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression: {@code submitTransaction} must not run under the index read lock (bean-index
 * 100k-scaling, step 1). It forwards to the node over a blocking N2C round-trip, so holding the read
 * lock across it would stall the ingest writer. Proof: a submit reaches the node submitter even
 * while a write holds the index lock — which is impossible if the submit were under the read lock
 * (the write lock would block it). Fails against the old "whole dispatch under read()".
 */
class OgmiosSubmitLockTest {

  private static final String SUBMIT_BODY =
      "{\"jsonrpc\":\"2.0\",\"method\":\"submitTransaction\","
          + "\"params\":{\"transaction\":{\"cbor\":\"a0\"}},\"id\":1}";

  @Test
  @Timeout(10)
  void submitTransactionDoesNotHoldTheIndexReadLock() throws Exception {
    InMemoryIndex index = new InMemoryIndex();
    CountDownLatch submitterCalled = new CountDownLatch(1);
    OgmiosRpc rpc =
        new OgmiosRpc(
            index,
            null,
            genTx -> {
              submitterCalled.countDown();
              return Optional.of(new byte[0]); // reject → no txId computation on the test bytes
            });

    CountDownLatch writerHolding = new CountDownLatch(1);
    CountDownLatch releaseWriter = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      // An in-flight block apply holds the exclusive write lock.
      pool.submit(
          () ->
              index.write(
                  () -> {
                    writerHolding.countDown();
                    awaitQuietly(releaseWriter);
                  }));
      assertTrue(writerHolding.await(5, TimeUnit.SECONDS), "writer should hold the index lock");

      Future<String> response = pool.submit(() -> rpc.handleRequest(SUBMIT_BODY));
      assertTrue(
          submitterCalled.await(2, TimeUnit.SECONDS),
          "submitTransaction must reach the node submitter while a write holds the index lock"
              + " (i.e. it does not run under the read lock)");

      releaseWriter.countDown();
      assertNotNull(response.get(2, TimeUnit.SECONDS));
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
