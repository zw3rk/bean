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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for LOWLVL-3 (deep-review E5): the {@link ChainDb} settler appends the beyond-{@code k}
 * front to the {@link ImmutableDb} <em>off the monitor</em> (re-checking the front only afterwards),
 * so a <b>trusted deep re-anchor</b> — {@code rollbackTo(hash, true)} / {@code switchToFork(...,
 * true)} (#183) — could clear the volatile fragment <em>mid-append</em>. That durably settled the
 * abandoned fork's block (the #52 hazard); then the new fork's same-height block later threw {@code
 * out-of-order append} out of the un-try/catch'd settle loop, <b>killing the settler daemon</b> —
 * after which the fragment grows until every {@code addBlock} parks forever (a silent node wedge).
 *
 * <p>Both properties are pinned here, made deterministic through the {@link ChainDb.SettleAppender}
 * test seam (latching the settle mid disk-write to hold the race window open — the structural race
 * is otherwise too timing-sensitive to force):
 *
 * <ol>
 *   <li><b>the race is safe</b> — a deep re-anchor fired while a settle is in flight leaves a single
 *       consistent settled chain (no abandoned-fork block durably settled under the new fork's
 *       height) and a <em>live</em> settler (no wedge);
 *   <li><b>an appender exception never kills the settler</b> — an injected settle failure is logged
 *       and retried; the daemon survives and drains once the transient failure clears.
 * </ol>
 */
final class Regression_lowlvl3_deep_rollback_settler_race {

  // ---- fixtures (mirroring ChainDbAsyncSettleTest) ----------------------------------------------

  /** A 32-byte hash encoding {@code n} across two bytes. */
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

  /** A canonical (fork-A) block at height {@code n}. */
  private static ChainDb.Block block(int n) {
    byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
    return new ChainDb.Block(n, 100L * n, hash(n), prev, header(n), body(n));
  }

  /** A hash for a fork block at height {@code n}, distinct from {@link #hash} (0xAA prefix). */
  private static byte[] forkHash(int n) {
    byte[] h = hash(n);
    h[0] = (byte) 0xAA;
    return h;
  }

  /** A fork-B block at height {@code n} linking to {@code prev}. */
  private static ChainDb.Block forkBlock(int n, byte[] prev) {
    return new ChainDb.Block(n, 100L * n, forkHash(n), prev, header(n), body(n));
  }

  /** A continuation block (fresh 0xCC hash namespace) extending {@code tip}. */
  private static ChainDb.Block continuation(StoredBlock tip) {
    long n = tip.blockNo() + 1;
    byte[] h = hash((int) n);
    h[0] = (byte) 0xCC;
    return new ChainDb.Block(n, 100L * n, h, tip.hash(), header((int) n), body((int) n));
  }

  // ---- 1. deep re-anchor racing an in-flight settle -> consistent tip, live settler --------------

  @Test
  @Timeout(60)
  void aDeepReanchorDuringAnInFlightSettleLeavesAConsistentTipAndALiveSettler(@TempDir Path dir)
      throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    int k = 2;

    // Latch the settle of fork-A's block 2 exactly ONCE, holding the disk write open so the deep
    // re-anchor can (attempt to) clear the fragment while block 2's settle is provably in flight.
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
      // Blocks 0..3: the settler settles 0,1 (immutable tip -> block 1), leaving recent=[2,3].
      for (int i = 0; i <= 3; i++) {
        assertTrue(db.addBlock(block(i)));
      }
      pollUntil(Duration.ofSeconds(10), () -> immutable.tipNumber().orElse(-1) == 1);
      assertEquals(1, immutable.tipNumber().orElseThrow(), "blocks 0,1 settled; block 2 not yet");

      // Pushing block 4 takes the fragment past k, so the settler peeks block 2 and enters its
      // (latched) off-monitor append. The settle of fork-A block 2 is now in flight.
      assertTrue(db.addBlock(block(4)));
      assertTrue(
          enteredBlock2Append.await(10, TimeUnit.SECONDS),
          "the settler must be inside block 2's off-monitor append");

      // Fire the trusted deep re-anchor to fork B (common ancestor = the settled tip, block 1). On
      // the BUGGY code this clears recent=[2,3,4] and installs [2',3'] while block 2's settle is
      // still in flight; the fix serializes it against the in-flight settle. Run it on its own
      // thread: the fix legitimately BLOCKS it until the settle completes, so it must not be on the
      // test thread.
      Thread reanchor =
          new Thread(
              () ->
                  db.switchToFork(
                      hash(1),
                      List.of(forkBlock(2, hash(1)), forkBlock(3, forkHash(2))),
                      /* allowDeepRollback= */ true),
              "deep-reanchor");
      reanchor.start();
      // Give the (buggy) synchronous re-anchor time to complete its mid-settle fragment clear; the
      // fixed re-anchor stays blocked here (block 2 is still latched), which is exactly the point.
      reanchor.join(2000);

      // Release block 2's settle and let everything quiesce. Wait until block 2 is durable (true on
      // BOTH paths — the in-flight settle always commits block 2), then extend whatever tip won with
      // continuation blocks to drive further settling past the (potential) collision point.
      releaseBlock2Append.countDown();
      reanchor.join();
      pollUntil(Duration.ofSeconds(10), () -> immutable.tipNumber().orElse(-1) >= 2);

      for (int i = 0; i < 4; i++) {
        StoredBlock tip = db.tip().orElseThrow();
        assertTrue(db.addBlock(continuation(tip)), "extending the winning tip must link");
      }

      // Let the settler drain the beyond-k backlog, OR die (the bug). Poll so a dead settler never
      // hangs the test on awaitSettled.
      pollUntil(
          Duration.ofSeconds(15),
          () -> !db.isSettlerAlive() || quiescent(db, immutable, k));

      // (a) NO WEDGE: the settler daemon survived the race.
      assertTrue(
          db.isSettlerAlive(),
          "the settler must survive a deep re-anchor racing an in-flight settle (no wedge)");

      // (b) CONSISTENT SETTLED TIP: no abandoned-fork block durably settled under the new fork's
      // height (the #52 hazard) — the settled store + volatile fragment are one consistent fork.
      assertConsistentSingleForkChain(db);
    } finally {
      releaseBlock2Append.countDown(); // ensure the settler unblocks even on an assertion failure
      db.close();
    }
  }

  // ---- 2. an injected appender exception must not kill the settler -------------------------------

  @Test
  @Timeout(30)
  void anInjectedAppenderExceptionIsRetriedAndDoesNotKillTheSettler(@TempDir Path dir)
      throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    int k = 2;

    // Fail the first two settle attempts (both on the oldest block), then let every append through.
    AtomicInteger failuresLeft = new AtomicInteger(2);
    ChainDb.SettleAppender flaky =
        (bn, sl, h, hd, bd) -> {
          if (failuresLeft.getAndUpdate(x -> x > 0 ? x - 1 : 0) > 0) {
            throw new StorageException("injected transient settle failure at block " + bn);
          }
          immutable.append(bn, sl, h, hd, bd);
        };

    try (ChainDb db = new ChainDb(immutable, k, flaky)) {
      for (int i = 0; i <= 5; i++) {
        assertTrue(db.addBlock(block(i)));
      }
      // The settler must retry the failed block rather than dying. Wait until the first block
      // becomes durable, or the settler dies (the bug), or we time out.
      pollUntil(
          Duration.ofSeconds(15),
          () -> !db.isSettlerAlive() || immutable.tipNumber().isPresent());

      assertTrue(
          db.isSettlerAlive(),
          "an injected appender exception must be logged + retried, never kill the settler");

      db.awaitSettled();
      assertEquals(
          3,
          immutable.tipNumber().orElseThrow(),
          "after the transient failure clears, blocks 0..3 settle (k=2 over six blocks)");
      // Every settled block is present and correct — the retry re-appended the SAME oldest block.
      for (int i = 0; i <= 3; i++) {
        assertArrayEquals(hash(i), immutable.get(hash(i)).orElseThrow().hash());
      }
    }
  }

  // ---- helpers ----------------------------------------------------------------------------------

  /** True once the fragment is back to <= k with nothing in flight (the settler has caught up). */
  private static boolean quiescent(ChainDb db, ImmutableDb immutable, int k) {
    return db.size() - immutable.size() <= k;
  }

  /**
   * Assert one consistent fork across the settle frontier. The in-flight settle always commits
   * fork-A's block 2 at height 2 (on both code paths — the settle had committed to it before the
   * re-anchor). A consistent chain therefore holds fork-A's block 3 at height 3 as well. The bug
   * instead leaves fork-B's block at height 3 sitting <em>above</em> the fork-A-settled height 2 —
   * an abandoned-fork block durably settled under the new fork's height (the #52 hazard), a chain
   * whose two sides do not link. ({@code StoredBlock} carries no {@code prevHash}, so fork identity
   * is checked by hash namespace: fork A = {@link #hash}, fork B = {@link #forkHash}.)
   */
  private static void assertConsistentSingleForkChain(ChainDb db) {
    assertArrayEquals(
        hash(2), db.atNumber(2).orElseThrow().hash(), "height 2 durably settled as fork A");
    assertArrayEquals(
        hash(3),
        db.atNumber(3).orElseThrow().hash(),
        "height 3 must extend the SAME fork as the settled height 2 (no abandoned-fork settle)");
    assertTrue(
        db.get(forkHash(2)).isEmpty() && db.get(forkHash(3)).isEmpty(),
        "fork B must not have been adopted");
    // The whole chain from origin is gapless: contiguous blockNos across the settle frontier.
    long expectedNo = 0;
    byte[] cursor = null;
    Optional<StoredBlock> nb;
    while ((nb = db.next(cursor)).isPresent()) {
      StoredBlock b = nb.get();
      assertEquals(expectedNo, b.blockNo(), "contiguous blockNo across the settle frontier");
      expectedNo++;
      cursor = b.hash();
    }
    assertTrue(expectedNo > 4, "the chain spans at least the disputed heights");
  }

  /** Poll {@code cond} until true or {@code timeout} elapses. */
  private static void pollUntil(Duration timeout, BooleanSupplierEx cond) throws Exception {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (System.nanoTime() < deadline) {
      if (cond.getAsBoolean()) {
        return;
      }
      Thread.sleep(10);
    }
  }

  @FunctionalInterface
  private interface BooleanSupplierEx {
    boolean getAsBoolean() throws Exception;
  }
}
