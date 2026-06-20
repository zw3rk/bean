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
package com.zw3rk.bean.sentry.coordinator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

final class PendingClaimsTest {

  @Test
  void onlyTheFirstClaimerWinsUntilCleared() {
    PendingClaims pending = new PendingClaims();
    assertTrue(pending.tryClaim("k", 60_000), "first claim wins");
    assertFalse(pending.tryClaim("k", 60_000), "second is blocked while pending");
    pending.clear("k");
    assertTrue(pending.tryClaim("k", 60_000), "re-offered after clear");
  }

  @Test
  void expiredClaimIsReOffered() throws InterruptedException {
    PendingClaims pending = new PendingClaims();
    assertTrue(pending.tryClaim("k", 1)); // 1 ms TTL
    Thread.sleep(5);
    assertTrue(pending.tryClaim("k", 60_000), "a dead claimer's slot is re-offered after the TTL");
  }

  @Test
  void concurrentClaimsYieldExactlyOneWinner() throws InterruptedException {
    PendingClaims pending = new PendingClaims();
    AtomicInteger wins = new AtomicInteger();
    int threads = 32;
    var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
    var start = new java.util.concurrent.CountDownLatch(1);
    for (int i = 0; i < threads; i++) {
      pool.submit(
          () -> {
            try {
              start.await();
            } catch (InterruptedException e) {
              return;
            }
            if (pending.tryClaim("hot", 60_000)) {
              wins.incrementAndGet();
            }
          });
    }
    start.countDown();
    pool.shutdown();
    pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS);
    assertEquals(1, wins.get(), "exactly one of 32 racing claimers uploads");
  }
}
