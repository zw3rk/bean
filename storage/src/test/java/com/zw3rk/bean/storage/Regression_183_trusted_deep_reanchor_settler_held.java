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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * #183 / LF-2, made deterministic. The node-app methods {@code trustedDeepRollbackBypassesDepthBound}
 * and {@code trustedDeepReorgReanchorsOntoTheSeedBranch} raced the settler: once block 1 is below
 * the settled tip, {@code rollbackTo(hash, true)} and {@code switchToFork(hash, …, true)} correctly
 * return false (they bypass only {@code k}; they never truncate {@link ImmutableDb}).
 *
 * <p>{@link ChainDb.SettleAppender} is package-private, so the hold lives here. The first settle
 * blocks before {@code immutable.append(..., false)}. The trusted call runs on another thread and
 * is observed parked in {@link ChainDb}'s {@code awaitSettleQuiescent} before that latch opens. An
 * earlier release lets the settler drain block 1, and the assert fails again. {@link Thread#sleep}
 * is only the park poll from {@code Regression_197_chaindb_monitor_waits_carrier_pinning}.
 */
final class Regression_183_trusted_deep_reanchor_settler_held {

  private static final int K = 2;

  private record Held(ChainDb db, ImmutableDb immutable, CountDownLatch releaseAppend) {
    void release() {
      releaseAppend.countDown();
    }
  }

  private static byte[] hash32(int n) {
    byte[] b = new byte[32];
    b[0] = (byte) n;
    b[31] = (byte) 0xAB;
    return b;
  }

  private static ChainDb.Block block(int n) {
    return new ChainDb.Block(
        n,
        100L * n,
        hash32(n),
        n == 0 ? new byte[0] : hash32(n - 1),
        new byte[] {(byte) n},
        new byte[] {(byte) 0x02});
  }

  /**
   * Blocks 0..5, k = 2, settler inside the first append, immutable tip empty, block 1 still
   * volatile. The untrusted {@code rollbackTo} returns on this thread while that append is held,
   * so a wait on the settler would not return.
   */
  private static Held holdBeforeReanchor(Path dir) throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    CountDownLatch enteredAppend = new CountDownLatch(1);
    CountDownLatch releaseAppend = new CountDownLatch(1);
    ChainDb.SettleAppender latched =
        (blockNo, slotNo, hash, header, body) -> {
          enteredAppend.countDown();
          try {
            releaseAppend.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          immutable.append(blockNo, slotNo, hash, header, body, false);
        };
    ChainDb db = new ChainDb(immutable, K, latched);
    try {
      for (int n = 0; n <= 5; n++) {
        assertTrue(db.addBlock(block(n)), "block " + n + " links and is stored");
      }
      assertEquals(5, db.tip().orElseThrow().blockNo(), "tip is block 5 before any re-anchor");
      assertTrue(enteredAppend.await(5, TimeUnit.SECONDS), "settler is inside the first append");
      assertTrue(immutable.tip().isEmpty(), "nothing has settled while the append is held");
      assertTrue(db.get(hash32(1)).isPresent(), "block 1 is still in the volatile fragment");
      assertFalse(db.rollbackTo(hash32(1)), "a >k rollback is refused by default (#110)");
      assertEquals(5, db.tip().orElseThrow().blockNo(), "chain intact after the refused rollback");
      assertTrue(immutable.tip().isEmpty(), "the untrusted rollback did not wait for the settler");
      return new Held(db, immutable, releaseAppend);
    } catch (Throwable failure) {
      releaseAppend.countDown();
      db.close();
      throw failure;
    }
  }

  /**
   * Run {@code body} on another thread. Open the append latch only after that thread is parked in
   * {@code ChainDb.awaitSettleQuiescent}.
   */
  private static Boolean releaseAfterObservedSettleFence(Held held, Supplier<Boolean> body)
      throws Exception {
    AtomicReference<Boolean> result = new AtomicReference<>();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread reanchor =
        new Thread(
            () -> {
              try {
                result.set(body.get());
              } catch (Throwable thrown) {
                failure.set(thrown);
              }
            },
            "ws16b-deep-reanchor");
    reanchor.start();
    try {
      try {
        awaitParkedIn(reanchor, "awaitSettleQuiescent");
      } catch (AssertionError notParked) {
        if (failure.get() != null) {
          notParked.addSuppressed(failure.get());
        }
        throw notParked;
      }
      assertNull(result.get(), "re-anchor is still parked; the append latch is still held");
      if (failure.get() != null) {
        throw new AssertionError("re-anchor threw before the settle fence", failure.get());
      }
      assertTrue(held.immutable().tip().isEmpty(), "still nothing settled while the re-anchor is fenced");
      held.release();
      reanchor.join(10_000);
      assertFalse(reanchor.isAlive(), "re-anchor returned after the in-flight settle");
      if (failure.get() != null) {
        throw new AssertionError("re-anchor failed", failure.get());
      }
      return result.get();
    } finally {
      held.release();
      if (reanchor.isAlive()) {
        reanchor.join(5_000);
      }
    }
  }

  /** Poll until {@code waiter} is blocked inside {@code ChainDb.method}. Same park poll as #197. */
  private static void awaitParkedIn(Thread waiter, String method) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      Thread.State state = waiter.getState();
      if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) {
        for (StackTraceElement frame : waiter.getStackTrace()) {
          if (frame.getClassName().endsWith(".ChainDb") && frame.getMethodName().equals(method)) {
            return;
          }
        }
      }
      Thread.sleep(10);
    }
    throw new AssertionError(
        "re-anchor never parked in ChainDb." + method + " state=" + waiter.getState());
  }

  @Test
  @Timeout(60)
  void trustedDeepRollbackBypassesDepthBound(@TempDir Path dir) throws Exception {
    Held held = holdBeforeReanchor(dir);
    try {
      Boolean rolled =
          releaseAfterObservedSettleFence(
              held, () -> held.db().rollbackTo(hash32(1), /* allowDeepRollback= */ true));
      assertEquals(
          Boolean.TRUE,
          rolled,
          "a trusted re-anchor may roll back deeper than k to converge (#183)");
      assertEquals(1, held.db().tip().orElseThrow().blockNo(), "rolled back to the deep trusted anchor");
      assertEquals(
          0, held.immutable().tip().orElseThrow().blockNo(), "only the in-flight block 0 settled");
      assertTrue(held.db().get(hash32(1)).isPresent(), "block 1 is the new tip");
      assertTrue(held.db().get(hash32(2)).isEmpty(), "blocks after the anchor were dropped");
    } finally {
      held.release();
      held.db().close();
    }
  }

  @Test
  @Timeout(60)
  void trustedDeepReorgReanchorsOntoTheSeedBranch(@TempDir Path dir) throws Exception {
    Held held = holdBeforeReanchor(dir);
    try {
      ChainDb.Block altAtBlock2 =
          new ChainDb.Block(2, 250, hash32(0x33), hash32(1), new byte[] {0x33}, new byte[] {0x44});
      Boolean switched =
          releaseAfterObservedSettleFence(
              held,
              () ->
                  held.db()
                      .switchToFork(
                          hash32(1), List.of(altAtBlock2), /* allowDeepRollback= */ true));
      assertEquals(
          Boolean.TRUE,
          switched,
          "a trusted deep re-anchor bypasses the k depth-bound and adopts the seed's chain (#183)");
      assertEquals(
          2,
          held.db().tip().orElseThrow().blockNo(),
          "bean re-anchored: tip is now the trusted alt block 2");
      assertArrayEquals(
          hash32(0x33), held.db().tip().orElseThrow().hash(), "tip hash is the trusted branch's block");
      assertEquals(
          0, held.immutable().tip().orElseThrow().blockNo(), "only the in-flight block 0 settled");
    } finally {
      held.release();
      held.db().close();
    }
  }
}
