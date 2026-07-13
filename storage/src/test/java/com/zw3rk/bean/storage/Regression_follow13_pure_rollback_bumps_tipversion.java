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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * FOLLOW-13 — a pure {@link ChainDb#rollbackTo} (no subsequent append) must advance {@code
 * tipVersion} and wake {@link ChainDb#awaitTipChange} waiters.
 *
 * <p>{@code addBlock} bumps {@code tipVersion} + {@code notifyAll}, but {@code rollbackTo} changed
 * the tip silently. A rollback WITHOUT a following append — the {@code ReorgCoordinator} mid-apply
 * failure recovery (it rolls chain+sinks back and rethrows) is exactly this — therefore left parked
 * ChainSync responders asleep: they did not emit the RollBackward until the next append or their
 * poll timeout. The fix signals the tip change on any rollback that actually moves the tip.
 */
final class Regression_follow13_pure_rollback_bumps_tipversion {

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    return h;
  }

  private static ChainDb.Block block(int n) {
    byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
    return new ChainDb.Block(
        n, 100L * n, hash(n), prev, new byte[] {(byte) (n + 100)}, new byte[] {(byte) n});
  }

  private static ChainDb open(Path dir, int k) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), k);
  }

  @Test
  @Timeout(15)
  void aPureRollbackAdvancesTipVersionAndWakesAWaiter(@TempDir Path dir) throws Exception {
    try (ChainDb db = open(dir, 4)) {
      for (int i = 0; i <= 4; i++) {
        db.addBlock(block(i)); // tip is block 4; blocks 1..4 in the volatile fragment
      }
      long before = db.tipVersion();

      // A responder parks on the current version — a pure rollback (no following append) must wake
      // it, not leave it to time out.
      var woke = new CompletableFuture<Long>();
      Thread waiter =
          Thread.ofVirtual()
              .start(
                  () -> {
                    db.awaitTipChange(before, Duration.ofSeconds(10));
                    woke.complete(db.tipVersion());
                  });
      Thread.sleep(50);
      assertFalse(woke.isDone(), "the waiter is blocked until the tip actually moves");

      assertTrue(db.rollbackTo(hash(2)), "rollback to an in-fragment ancestor succeeds");
      assertTrue(
          db.tipVersion() > before, "a pure rollback advances tipVersion (FOLLOW-13)");
      assertEquals(
          db.tipVersion(),
          woke.get(3, TimeUnit.SECONDS),
          "the waiter wakes on the rollback event, well within its 10 s timeout");
      waiter.join();
      assertArrayEquals(hash(2), db.tip().orElseThrow().hash(), "the tip rolled back to block 2");
    }
  }

  @Test
  @Timeout(15)
  void aNoOpRollbackToTheCurrentTipDoesNotBumpTheVersion(@TempDir Path dir) {
    try (ChainDb db = open(dir, 4)) {
      for (int i = 0; i <= 4; i++) {
        db.addBlock(block(i));
      }
      long before = db.tipVersion();
      assertTrue(db.rollbackTo(hash(4)), "rolling back to the current tip is a no-op success");
      assertEquals(
          before,
          db.tipVersion(),
          "a rollback that drops nothing must not bump the version (no spurious wake)");
    }
  }
}
