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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * T122: {@link ChainDb#close}'s drain broke out on the first {@code false} from {@code
 * settleOldestBeyondK()}, but that {@code false} means both "drained to {@code <= k}" and "paused
 * by a re-anchor fence" — so a fence straddling {@code close()} ended the drain early with {@code >
 * k} blocks still volatile (and {@code persistVolatileFragment} misattributed it to a settle
 * failure). The drain must wait for the fence (bounded by the close deadline) and only warn
 * truthfully if the deadline expires while fenced.
 */
final class ChainDbCloseDrainFenceTest {

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) (n >> 8);
    return h;
  }

  private static ChainDb.Block block(int n) {
    byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
    return new ChainDb.Block(
        n, 100L * n, hash(n), prev, new byte[] {(byte) (n + 100)}, new byte[] {(byte) n});
  }

  /** Simulate a straddling re-anchor fence: hold (or release) {@code reanchorPauses}. */
  private static void setReanchorPauses(ChainDb db, int pauses) throws Exception {
    Field field = ChainDb.class.getDeclaredField("reanchorPauses");
    field.setAccessible(true);
    synchronized (db) {
      field.setInt(db, pauses);
      db.notifyAll();
    }
  }

  @Test
  @Timeout(60)
  void closeDrainWaitsForAStraddlingReanchorFence(@TempDir Path dir) throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    int k = 2;
    int n = 5;
    CountDownLatch enteredFirst = new CountDownLatch(1);
    CountDownLatch holdFirst = new CountDownLatch(1);
    // Park the settler inside the first append so the fragment is still past k at close().
    ChainDb.SettleAppender holdOnce =
        (bn, sl, h, hd, bd) -> {
          if (bn == 0) {
            enteredFirst.countDown();
            try {
              holdFirst.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              return;
            }
          }
          immutable.append(bn, sl, h, hd, bd);
        };
    ChainDb db = new ChainDb(immutable, k, holdOnce);
    Thread closer = null;
    try {
      for (int i = 0; i < n; i++) {
        assertTrue(db.addBlock(block(i)), "addBlock returns at once, without waiting on a settle");
      }
      assertTrue(enteredFirst.await(5, TimeUnit.SECONDS), "settler parked in the first append");

      // A trusted re-anchor fence straddles close(): the settler is paused with work remaining.
      setReanchorPauses(db, 1);

      AtomicReference<Throwable> closeFailure = new AtomicReference<>();
      closer =
          Thread.ofPlatform()
              .name("chaindb-close-drain-fence")
              .start(
                  () -> {
                    try {
                      db.close();
                    } catch (Throwable t) {
                      closeFailure.compareAndSet(null, t);
                    }
                  });
      // Let close() reach its settler join, then release the in-flight first append: the drain
      // now faces a fenced settler with 4 > k blocks volatile.
      Thread.sleep(200);
      holdFirst.countDown();
      Thread.sleep(500);
      assertTrue(closer.isAlive(), "close must wait out the straddling fence, not drain past it");
      assertEquals(
          0,
          immutable.tip().orElseThrow().blockNo(),
          "only the in-flight append lands while fenced — the drain must not break early");

      // The re-anchor finishes: the drain resumes and settles every beyond-k block.
      setReanchorPauses(db, 0);
      closer.join(15_000);
      assertFalse(closer.isAlive(), "close returned after the fence cleared");
      assertNull(closeFailure.get(), "close must not throw once the fence clears");

      assertEquals(
          n - 1 - k, immutable.tipNumber().orElseThrow(), "0..n-1-k settled in index on close");
      try (ImmutableDb reopened = new ImmutableDb(dir.resolve("immutable"))) {
        assertEquals(
            n - 1 - k, reopened.tip().orElseThrow().blockNo(), "0..n-1-k settled on close");
        for (int i = 0; i <= n - 1 - k; i++) {
          assertTrue(reopened.get(hash(i)).isPresent(), "block " + i + " is durable after close");
        }
      }
      assertFalse(db.isSettlerAlive(), "the settler thread must be stopped after close (no leak)");
    } finally {
      holdFirst.countDown(); // unblock the settler on any early failure
      try {
        setReanchorPauses(db, 0);
      } catch (Exception alreadyClosed) {
        // best effort: the db may already be closed
      }
      if (closer != null) {
        closer.join(15_000);
        if (closer.isAlive()) {
          fail("closer thread did not terminate");
        }
      } else {
        db.close();
      }
    }
  }
}
