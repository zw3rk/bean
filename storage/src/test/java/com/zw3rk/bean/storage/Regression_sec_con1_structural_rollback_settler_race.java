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

import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for SECURITY CON-1: {@link ChainDb#settleOldestBeyondK} appends the beyond-{@code k}
 * front to the {@link ImmutableDb} <em>off the monitor</em>, while a <b>structural</b> rollback to
 * the settled tip ({@code rollbackTo(hash)} with {@code allowDeepRollback=false}) used to run
 * straight through: it relied on the depth bound ({@code rollbackDepthExceedsK}), which measures
 * from the <em>current</em> mutable tip. With {@code k = 4}, settled tip 5 and fragment {@code
 * 6..10}, a first legal structural rollback {@code rollbackTo(hash(6))} (depth {@code 10 - 6 = 4 <=
 * k}) truncates the fragment to {@code [6]} while block 6's settle is still in flight; a second
 * legal structural rollback {@code rollbackTo(hash(5))} (depth {@code 6 - 5 = 1 <= k}, matching the
 * settled tip) then clears the fragment — and the in-flight
 * {@code settleAppender.append(block_6)} commits the abandoned block 6 into {@code ImmutableDb}
 * (while {@code fragment.removeSettledFront} silently returns {@code false}), permanently wedging
 * {@code addBlockLocked} against the honest chain's next block at height 6.
 *
 * <p>The fix fences the settled-tip clear (and only the clear — an in-fragment rollback truncates
 * only the tail and can never displace the settling front, so it stays prompt): a structural
 * rollback past the volatile fragment pauses the settler and drains the in-flight settle via {@code
 * beginReanchor} / {@code awaitSettleQuiescent} before clearing.
 */
final class Regression_sec_con1_structural_rollback_settler_race {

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
    byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
    return new ChainDb.Block(n, 100L * n, hash(n), prev, header(n), body(n));
  }

  private static ChainDb.Block continuation(StoredBlock tip) {
    long n = tip.blockNo() + 1;
    byte[] h = hash((int) n);
    h[0] = (byte) 0xCC;
    return new ChainDb.Block(n, 100L * n, h, tip.hash(), header((int) n), body((int) n));
  }

  private static byte[] forkHash(int n) {
    byte[] h = hash(n);
    h[0] = (byte) 0xAA;
    return h;
  }

  @Test
  @Timeout(60)
  void aTwoStepStructuralRollbackCannotSettleARolledBackBlock(@TempDir Path dir) throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    int k = 4;

    // Latch the settle of block 6 exactly ONCE, holding the disk write open.
    CountDownLatch enteredBlock6Append = new CountDownLatch(1);
    CountDownLatch releaseBlock6Append = new CountDownLatch(1);
    AtomicBoolean armed = new AtomicBoolean(true);
    ChainDb.SettleAppender latched =
        (bn, sl, h, hd, bd) -> {
          if (bn == 6 && armed.compareAndSet(true, false)) {
            enteredBlock6Append.countDown();
            try {
              releaseBlock6Append.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
          immutable.append(bn, sl, h, hd, bd);
        };

    ChainDb db = new ChainDb(immutable, k, latched);
    try {
      for (int i = 0; i <= 10; i++) {
        assertTrue(db.addBlock(block(i)));
      }
      assertTrue(
          enteredBlock6Append.await(10, TimeUnit.SECONDS),
          "the settler must be inside block 6's off-monitor append");
      assertEquals(10, db.tip().orElseThrow().blockNo());
      assertEquals(
          5, immutable.tipNumber().orElseThrow(), "blocks 0..5 settled; block 6 in flight");

      // Step 1: structural rollback to block 6 (depth 10 - 6 = 4 <= k). The target is still in
      // the fragment, so this truncates only the tail — prompt on both code paths.
      assertTrue(db.rollbackTo(hash(6)), "rollback to block 6 stays legal");
      assertEquals(6, db.tip().orElseThrow().blockNo());

      // Step 2: structural rollback to the settled tip 5. The fragment no longer holds it, so
      // the fixed code fences the clear against the in-flight settle of block 6 and blocks
      // here; the buggy code clears immediately mid-append. Run it off the test thread.
      AtomicBoolean done = new AtomicBoolean(false);
      AtomicReference<Boolean> outcome = new AtomicReference<>(null);
      Thread rollback =
          new Thread(
              () -> {
                outcome.set(db.rollbackTo(hash(5)));
                done.set(true);
              },
              "structural-rollback-to-settled-tip");
      rollback.start();
      rollback.join(2000);
      assertFalse(
          done.get(),
          "a structural rollback past the volatile fragment must wait for the in-flight settle"
              + " instead of clearing mid-append (CON-1)");

      releaseBlock6Append.countDown();
      rollback.join(10_000);
      assertTrue(done.get(), "the fenced rollback completes once the settle drains");

      // Block 6 settled before the clear ran: settled tip 6, empty volatile fragment, and no
      // abandoned-fork block under a live fork. The chain extends from the settled tip.
      assertEquals(6, immutable.tipNumber().orElseThrow());
      assertEquals(6, db.tip().orElseThrow().blockNo());
      assertArrayEquals(hash(6), db.atNumber(6).orElseThrow().hash());
      assertTrue(db.isSettlerAlive(), "the settler must survive the fenced rollback");
      StoredBlock tip = db.tip().orElseThrow();
      assertTrue(db.addBlock(continuation(tip)), "extending the settled tip must link");
    } finally {
      releaseBlock6Append.countDown();
      db.close();
    }
  }

  @Test
  @Timeout(60)
  void aStructuralForkSwitchAtTheSettledTipWaitsForTheInFlightSettle(@TempDir Path dir)
      throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    int k = 2;

    // Latch the settle of block 2 exactly ONCE, holding the disk write open.
    CountDownLatch enteredBlock2Append = new CountDownLatch(1);
    CountDownLatch releaseBlock2Append = new CountDownLatch(1);
    AtomicBoolean armed = new AtomicBoolean(true);
    ChainDb.SettleAppender latched =
        (bn, sl, h, hd, bd) -> {
          if (bn == 2 && armed.compareAndSet(true, false)) {
            enteredBlock2Append.countDown();
            try {
              releaseBlock2Append.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
          immutable.append(bn, sl, h, hd, bd);
        };

    ChainDb db = new ChainDb(immutable, k, latched);
    try {
      for (int i = 0; i <= 3; i++) {
        assertTrue(db.addBlock(block(i)));
      }
      db.awaitSettled();
      assertEquals(1, immutable.tipNumber().orElseThrow(), "blocks 0,1 settled");
      assertTrue(db.addBlock(block(4)));
      assertTrue(
          enteredBlock2Append.await(10, TimeUnit.SECONDS),
          "the settler must be inside block 2's off-monitor append");

      // Structural fork-switch re-anchoring at the settled tip 1 while block 2's settle is in
      // flight. The fixed code fences the clear and blocks; the buggy code mutates the fragment
      // mid-append. Run it off the test thread.
      AtomicBoolean done = new AtomicBoolean(false);
      AtomicReference<Boolean> outcome = new AtomicReference<>(null);
      Thread forkSwitch =
          new Thread(
              () -> {
                outcome.set(
                    db.switchToFork(
                        hash(1),
                        List.of(
                            new ChainDb.Block(2, 200, forkHash(2), hash(1), header(2), body(2)),
                            new ChainDb.Block(
                                3, 300, forkHash(3), forkHash(2), header(3), body(3)))));
                done.set(true);
              },
              "structural-fork-switch-at-settled-tip");
      forkSwitch.start();
      forkSwitch.join(2000);
      assertFalse(
          done.get(),
          "a structural fork-switch at the settled tip must wait for the in-flight settle"
              + " instead of mutating the fragment mid-append (CON-1)");

      releaseBlock2Append.countDown();
      forkSwitch.join(10_000);
      assertTrue(done.get(), "the fenced fork-switch completes once the settle drains");

      // The fence drained block 2's settle first, burying the named ancestor (block 1) below
      // the settled tip — so the switch is cleanly refused and the adopted chain is intact:
      // settled 0,1,2 adopted, volatile [3,4], no fork block adopted, settler alive.
      assertEquals(Boolean.FALSE, outcome.get(), "the buried ancestor refuses the switch");
      assertEquals(2, immutable.tipNumber().orElseThrow());
      assertEquals(4, db.tip().orElseThrow().blockNo());
      assertArrayEquals(hash(2), db.atNumber(2).orElseThrow().hash());
      assertTrue(db.get(forkHash(2)).isEmpty(), "the fork block was not adopted");
      assertTrue(db.isSettlerAlive(), "the settler must survive the fenced fork-switch");
    } finally {
      releaseBlock2Append.countDown();
      db.close();
    }
  }
}
