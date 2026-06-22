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
package com.zw3rk.bean.sentry.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.sentry.event.BloomFilter;
import com.zw3rk.bean.sentry.event.RawObject;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

final class BodyCaptureCoordinatorTest {

  private static byte[] id(int b) {
    byte[] x = new byte[32];
    Arrays.fill(x, (byte) b);
    return x;
  }

  @Test
  void globalDedupPolicyGatesFetchOnTheBloom() {
    KnownSet known = new KnownSet();
    known.update("preview", BloomFilter.builder(4096, 5, 1L).add(id(0xAA)).build());
    SeenCache seen = new SeenCache(1024);
    CapturePolicy policy = CapturePolicy.globalDedup();

    assertFalse(
        policy.fetchBody("preview", id(0xAA), seen, known), "in the fleet bloom ⇒ don't fetch");
    assertTrue(policy.fetchBody("preview", id(0xBB), seen, known), "new + not in bloom ⇒ fetch");
    assertFalse(policy.fetchBody("preview", id(0xBB), seen, known), "already fetched by us ⇒ skip");
  }

  @Test
  void capturedOnceSkippedAcrossSentries() {
    StubCoordinatorClient coordinator = new StubCoordinatorClient(); // shared "fleet" coordinator

    // Sentry A fetched body 0xAA (its bloom missed) and submits it.
    try (BodyCaptureCoordinator a = new BodyCaptureCoordinator(coordinator, 256, 64)) {
      a.submit("preview", RawObject.Kind.TX, id(0xAA), new byte[] {1, 2, 3});
      assertEquals(1, a.drainBatch());
      assertEquals(1, a.uploadedCount(), "first sighting fleet-wide ⇒ uploaded");
      assertEquals(1, coordinator.puts.size(), "exactly one R2 PUT");
    }

    // Sentry B independently fetched the SAME body and submits it.
    try (BodyCaptureCoordinator b = new BodyCaptureCoordinator(coordinator, 256, 64)) {
      b.submit("preview", RawObject.Kind.TX, id(0xAA), new byte[] {1, 2, 3});
      assertEquals(1, b.drainBatch());
      assertEquals(0, b.uploadedCount(), "already in R2 ⇒ B uploads nothing");
      assertEquals(1, b.skippedCount());
      assertEquals(1, coordinator.puts.size(), "still exactly one R2 PUT fleet-wide");
    }
  }

  @Test
  void uploadsEveryBodyInABatchExactlyOnce() {
    StubCoordinatorClient coordinator = new StubCoordinatorClient();
    try (BodyCaptureCoordinator c = new BodyCaptureCoordinator(coordinator, 256, 64)) {
      for (int i = 0; i < 20; i++) {
        c.submit("preview", RawObject.Kind.TX, id(i), new byte[] {(byte) i});
      }
      assertEquals(20, c.drainBatch());
      assertEquals(20, c.uploadedCount(), "all 20 uploaded (parallel fan-out joined)");
      assertEquals(20, coordinator.puts.size(), "20 distinct R2 PUTs, exactly once each");
      assertEquals(0, c.droppedCount());
    }
  }

  @Test
  void boundsTheQueueByBytesDroppingOldest() {
    StubCoordinatorClient coordinator = new StubCoordinatorClient();
    // Large count capacity but a tiny 300-byte budget: only 3 of the 100-byte bodies fit (R1).
    try (BodyCaptureCoordinator c = new BodyCaptureCoordinator(coordinator, 1024, 64, 300)) {
      byte[] body = new byte[100];
      for (int i = 0; i < 10; i++) {
        c.submit("preview", RawObject.Kind.TX, id(i), body);
      }
      assertEquals(300, c.queuedBytes(), "queued bytes pinned at the byte budget");
      assertEquals(7, c.droppedCount(), "the 7 oldest bodies shed to honour the budget");
      assertEquals(
          7, c.droppedBackpressureCount(), "all 7 are backpressure drops (egress can't keep up)");
      assertEquals(0, c.droppedCoordinatorCount(), "none are coordinator drops");
    }
  }

  /**
   * A coordinator that always returns UPLOAD and runs {@code onPut} for each PUT (to fault-inject).
   */
  private static CoordinatorClient uploadClient(Runnable onPut) {
    return new CoordinatorClient() {
      @Override
      public java.util.Optional<BloomFilter> fetchBloom(String n, long g) {
        return java.util.Optional.empty();
      }

      @Override
      public com.zw3rk.bean.sentry.event.ClaimResponse claim(
          com.zw3rk.bean.sentry.event.ClaimRequest r) {
        var results =
            new java.util.ArrayList<com.zw3rk.bean.sentry.event.ClaimResponse.ClaimResult>();
        for (var item : r.items()) {
          results.add(
              new com.zw3rk.bean.sentry.event.ClaimResponse.ClaimResult(
                  item.id(),
                  com.zw3rk.bean.sentry.event.ClaimResponse.Decision.UPLOAD,
                  "stub://put",
                  9_999_999_999L));
        }
        return new com.zw3rk.bean.sentry.event.ClaimResponse(results);
      }

      @Override
      public void putBody(String url, byte[] body) {
        onPut.run();
      }
    };
  }

  @Test
  void retriesAFailedPutThenSucceeds() {
    java.util.concurrent.atomic.AtomicInteger attempts =
        new java.util.concurrent.atomic.AtomicInteger();
    CoordinatorClient flaky =
        uploadClient(
            () -> {
              if (attempts.incrementAndGet() < 3) {
                throw new RuntimeException("transient R2 error");
              }
            });
    try (BodyCaptureCoordinator c = new BodyCaptureCoordinator(flaky, 256, 64)) {
      c.submit("preview", RawObject.Kind.TX, id(1), new byte[] {9});
      c.drainBatch();
      assertEquals(1, c.uploadedCount(), "succeeds on the 3rd attempt (after 2 retries)");
      assertEquals(0, c.droppedCount(), "not dropped — the retry recovered it");
      assertEquals(3, attempts.get());
    }
  }

  @Test
  void dropsAfterPutRetriesExhausted() {
    java.util.concurrent.atomic.AtomicInteger attempts =
        new java.util.concurrent.atomic.AtomicInteger();
    CoordinatorClient down =
        uploadClient(
            () -> {
              attempts.incrementAndGet();
              throw new RuntimeException("R2 unavailable");
            });
    try (BodyCaptureCoordinator c = new BodyCaptureCoordinator(down, 256, 64)) {
      c.submit("preview", RawObject.Kind.TX, id(1), new byte[] {9});
      c.drainBatch();
      assertEquals(0, c.uploadedCount());
      assertEquals(1, c.droppedUploadCount(), "dropped only after exhausting the retries");
      assertEquals(3, attempts.get(), "1 initial + 2 retries");
    }
  }

  @Test
  void coordinatorOutageDropsBodiesWithoutThrowing() {
    CoordinatorClient down =
        new CoordinatorClient() {
          @Override
          public java.util.Optional<BloomFilter> fetchBloom(String n, long g) {
            return java.util.Optional.empty();
          }

          @Override
          public com.zw3rk.bean.sentry.event.ClaimResponse claim(
              com.zw3rk.bean.sentry.event.ClaimRequest r) {
            throw new RuntimeException("coordinator down");
          }

          @Override
          public void putBody(String url, byte[] body) {}
        };
    try (BodyCaptureCoordinator c = new BodyCaptureCoordinator(down, 256, 64)) {
      c.submit("preview", RawObject.Kind.TX, id(1), new byte[] {9});
      assertEquals(1, c.drainBatch(), "processed (best-effort) without throwing");
      assertEquals(0, c.uploadedCount());
      assertEquals(1, c.droppedCount());
      assertEquals(1, c.droppedCoordinatorCount(), "tagged as a coordinator-unreachable drop");
      assertEquals(0, c.droppedBackpressureCount(), "not backpressure");
    }
  }
}
