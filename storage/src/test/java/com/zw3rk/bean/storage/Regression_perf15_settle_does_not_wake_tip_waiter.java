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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (2026-07-13 deep review, PERF-15): a followed/forged block woke <em>all</em> parked
 * ChainSync responders through the instance-monitor {@code notifyAll} herd — the same monitor that
 * serialises block adoption, settling and every volatile-fragment read — so the responder wake
 * queued behind (and contended with) the adoption path. The #169 fast path only covers forged
 * blocks.
 *
 * <p>The fix parks responders ({@code awaitTipChange}) on a <b>dedicated tip-change condition</b>,
 * signalled only on a real forward append/rollback ({@code signalTipChanged}), decoupled from the
 * {@code this} monitor. Two properties must hold and are pinned here: settle activity that does not
 * change the tip <b>must not</b> wake a parked responder (previously any settle-path {@code
 * notifyAll} under backlog pressure woke the whole herd), yet a real tip change <b>must</b> still
 * wake it promptly (announce latency preserved). The behaviour-preservation trio (wake-on-append,
 * idle-timeout, close-wake) lives in {@code ChainDbTest}; rollback-wake in {@code
 * Regression_follow13_pure_rollback_bumps_tipversion}.
 */
final class Regression_perf15_settle_does_not_wake_tip_waiter {

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) (n >> 8);
    return h;
  }

  private static byte[] header(int n) {
    return new byte[] {(byte) (n + 100), (byte) (n >> 8)};
  }

  private static byte[] body(int n) {
    return new byte[] {(byte) n, (byte) (n >> 8)};
  }

  private static ChainDb.Block block(int n) {
    return new ChainDb.Block(
        n, 100L * n, hash(n), n == 0 ? new byte[0] : hash(n - 1), header(n), body(n));
  }

  @Test
  @Timeout(30)
  void inFlightAndCompletingSettlesDoNotWakeATipWaiterButARealTipChangeDoes(@TempDir Path dir)
      throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    CountDownLatch enteredAppend = new CountDownLatch(1);
    CountDownLatch releaseAppend = new CountDownLatch(1);
    // The settler blocks INSIDE the disk write of the oldest block, so a settle is provably
    // mid-flight
    // (with a backlog held) while a responder is parked. After release it drains the rest fast.
    ChainDb.SettleAppender latched =
        (bn, sl, h, hd, bd) -> {
          enteredAppend.countDown();
          try {
            releaseAppend.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          immutable.append(bn, sl, h, hd, bd);
        };
    ChainDb db = new ChainDb(immutable, 2, latched); // k=2 ⇒ blocks 0,1,2 must settle
    try {
      for (int i = 0; i < 5; i++) {
        assertTrue(db.addBlock(block(i)), "addBlock " + i);
      }
      long version = db.tipVersion(); // the tip is now block 4; nothing more will change it
      assertTrue(enteredAppend.await(5, TimeUnit.SECONDS), "a settle must be running in parallel");

      // Park a responder at the current tip version — exactly what a ChainSync server does at tip.
      CompletableFuture<Long> woke = new CompletableFuture<>();
      Thread responder =
          Thread.ofVirtual()
              .start(
                  () -> {
                    db.awaitTipChange(version, Duration.ofSeconds(15));
                    woke.complete(db.tipVersion());
                  });

      // (1) A settle is in flight (backlog held) — the responder must stay parked (no tip change).
      Thread.sleep(150);
      assertFalse(woke.isDone(), "an in-flight settle must not wake a parked tip waiter");

      // (2) Release the held settle; the whole beyond-k backlog drains (settle churn, still no tip
      // change) — the responder must STILL stay parked.
      releaseAppend.countDown();
      db.awaitSettled();
      Thread.sleep(50);
      assertFalse(woke.isDone(), "completing settles (no tip change) must not wake a tip waiter");
      assertEquals(version, db.tipVersion(), "settling never bumped the tip version");

      // (3) A real forward append changes the tip — the dedicated condition must wake the responder
      // promptly (the announce latency the relay depends on).
      assertTrue(db.addBlock(block(5)), "block 5 extends the chain");
      assertEquals(
          version + 1,
          woke.get(2, TimeUnit.SECONDS),
          "a real tip change wakes the parked responder at once");
      responder.join();
    } finally {
      releaseAppend.countDown(); // never leave the settler latched, even on an assertion failure
      db.close();
    }
  }
}
