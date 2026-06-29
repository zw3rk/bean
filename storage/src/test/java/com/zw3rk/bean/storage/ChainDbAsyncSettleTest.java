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
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The async settler (announce ⊥ settle): {@link ChainDb#addBlock} links + announces the new tip
 * immediately, while a daemon thread settles the beyond-{@code k} backlog into the {@link
 * ImmutableDb} OFF the instance monitor. These tests pin the load-bearing properties:
 *
 * <ul>
 *   <li><b>announce-before-settle</b> — the tip/version/reads reflect a new block while its
 *       beyond-{@code k} settle is provably still in flight (latched mid disk write);
 *   <li><b>no gap, no duplicate</b> — a reader walking the chain across the volatile/immutable
 *       boundary sees contiguous blockNos while many settles flow through a slow store (the
 *       APPEND-THEN-REMOVE overlap is served from exactly one side);
 *   <li><b>close flushes</b> — {@link ChainDb#close} settles the whole beyond-{@code k} backlog
 *       durably and stops the settler (no thread leak);
 *   <li><b>concurrency</b> — many threads racing {@code addBlock} (forge + multi-peer adopt) yield
 *       exactly one valid contiguous chain, no lost/duplicated blocks;
 *   <li><b>depth invariant under backlog</b> — with the settler pinned shut (a fragment far past
 *       {@code k}, nothing on disk), a rollback/reorg deeper than {@code k} is refused WITHOUT
 *       awaiting any settle — the deep-reorg protection is depth-based, not fragment-membership.
 * </ul>
 */
final class ChainDbAsyncSettleTest {

  /**
   * A 32-byte hash encoding {@code n} across two bytes, so it stays unique well past 255 blocks.
   */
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

  /** A hash for a block off the canonical chain (a fork block), distinct from {@link #hash}. */
  private static byte[] forkHash(int n) {
    byte[] h = hash(n);
    h[0] = (byte) 0xAA;
    return h;
  }

  /** A fork block at height {@code n} linking to {@code prev} (off the canonical chain). */
  private static ChainDb.Block forkBlock(int n, byte[] prev) {
    return new ChainDb.Block(n, 100L * n, forkHash(n), prev, header(n), body(n));
  }

  /** A settle appender that adds a tiny sleep, widening the volatile/immutable overlap window. */
  private static ChainDb.SettleAppender slowAppender(ImmutableDb immutable, long micros) {
    return (bn, sl, h, hd, bd) -> {
      try {
        Thread.sleep(0, (int) (micros * 1_000));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      immutable.append(bn, sl, h, hd, bd);
    };
  }

  // ---- 1. announce-before-settle ----------------------------------------------------------------

  @Test
  @Timeout(30)
  void announceHappensBeforeTheSettleCompletes(@TempDir Path dir) throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    CountDownLatch enteredAppend = new CountDownLatch(1);
    CountDownLatch releaseAppend = new CountDownLatch(1);
    // A settle appender that blocks INSIDE the disk write, so the settle is provably mid-flight
    // while
    // we observe the announce. It signals on entry, then parks until the test releases it.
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
        assertTrue(
            db.addBlock(block(i)), "addBlock returns at once, without waiting on the settle");
      }
      // ANNOUNCE — visible the instant addBlock returned, with NO settle disk write completed.
      assertEquals(4, db.tip().orElseThrow().blockNo(), "the new tip is announced immediately");
      assertEquals(5, db.size(), "size spans both stores even before anything settled");
      assertEquals(5, db.tipVersion(), "each append bumped the tip version");

      // The settler is now blocked INSIDE the settle of the oldest block — the settle is in flight…
      assertTrue(
          enteredAppend.await(5, TimeUnit.SECONDS), "the settle must be running in parallel");
      // …and that block is NOT yet durable: the announce raced ahead of the (latched) settle.
      assertTrue(immutable.tip().isEmpty(), "nothing is durable while the settle is held");

      // Reads still serve the whole chain across the still-volatile boundary.
      assertArrayEquals(hash(0), db.get(hash(0)).orElseThrow().hash());
      assertEquals(3, db.next(hash(2)).orElseThrow().blockNo());

      // Release the settle; it completes and the beyond-k blocks become durable (eventually).
      releaseAppend.countDown();
      db.awaitSettled();
      assertEquals(2, immutable.tip().orElseThrow().blockNo(), "0,1,2 settled; 3,4 stay volatile");
      assertEquals(5, db.size(), "still five blocks, now split across the two stores");
    } finally {
      releaseAppend.countDown(); // ensure the settler unblocks even on an assertion failure
      db.close();
    }
  }

  // ---- 2. concurrent reader sees no gap / no duplicate ------------------------------------------

  @Test
  @Timeout(60)
  void aConcurrentReaderWalksTheChainWithoutGapOrDuplicate(@TempDir Path dir) throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    int n = 300;
    AtomicReference<Throwable> failure = new AtomicReference<>();
    try (ChainDb db = new ChainDb(immutable, 8, slowAppender(immutable, 150))) {
      AtomicBoolean writing = new AtomicBoolean(true);
      // Reader: repeatedly walk the WHOLE chain from origin via next(), asserting strictly
      // contiguous blockNos (0,1,2,…). A gap would skip a number; a duplicate would repeat one —
      // either breaks the forward walk. It keeps walking while writes flow, then does one final
      // pass.
      Thread reader =
          new Thread(
              () -> {
                try {
                  boolean lastPass = false;
                  while (true) {
                    boolean writingNow = writing.get();
                    long expected = 0;
                    byte[] cursor = null; // origin
                    Optional<StoredBlock> nb;
                    while ((nb = db.next(cursor)).isPresent()) {
                      StoredBlock b = nb.get();
                      assertEquals(expected, b.blockNo(), "contiguous cross-store walk");
                      expected++;
                      cursor = b.hash();
                    }
                    if (lastPass) {
                      break;
                    }
                    lastPass = !writingNow; // one full pass after writes stopped, then stop
                  }
                } catch (Throwable t) {
                  failure.compareAndSet(null, t);
                }
              });
      reader.start();
      for (int i = 0; i < n && failure.get() == null; i++) {
        assertTrue(db.addBlock(block(i)));
      }
      writing.set(false);
      reader.join();
      if (failure.get() != null) {
        throw new AssertionError("the concurrent reader saw a gap or duplicate", failure.get());
      }
      // Final consistency: one contiguous 0..n-1 chain across both stores.
      db.awaitSettled();
      assertEquals(n, db.size());
      long count = 0;
      byte[] c = null;
      Optional<StoredBlock> nb;
      while ((nb = db.next(c)).isPresent()) {
        assertEquals(count, nb.get().blockNo());
        count++;
        c = nb.get().hash();
      }
      assertEquals(n, count, "every block present exactly once, contiguous");
    }
  }

  // ---- 3. close flushes the beyond-k backlog and stops the settler ------------------------------

  @Test
  @Timeout(30)
  void closeFlushesTheBeyondKBacklogDurablyAndStopsTheSettler(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    ImmutableDb immutable = new ImmutableDb(store);
    int k = 3;
    int n = 60;
    ChainDb db = new ChainDb(immutable, k, slowAppender(immutable, 200));
    for (int i = 0; i < n; i++) {
      assertTrue(db.addBlock(block(i)));
    }
    // Close BEFORE the slow settler can have drained — it MUST flush the whole beyond-k backlog.
    db.close();
    assertFalse(db.isSettlerAlive(), "the settler thread must be stopped after close (no leak)");

    // Reopen the settled store and verify durability survived the close: blocks 0..n-1-k are
    // durable.
    try (ImmutableDb reopened = new ImmutableDb(store)) {
      assertEquals(
          n - 1 - k,
          reopened.tip().orElseThrow().blockNo(),
          "every block past k was settled durably on close");
      for (int i = 0; i <= n - 1 - k; i++) {
        assertTrue(reopened.get(hash(i)).isPresent(), "block " + i + " is durable after close");
      }
      assertTrue(
          reopened.get(hash(n - 1)).isEmpty(), "the last k blocks stayed volatile (not settled)");
    }
  }

  // ---- 5. depth invariant under a settle backlog (deep-reorg refusal regression) ----------------

  @Test
  @Timeout(30)
  void aReorgDeeperThanKIsRefusedWhileTheSettleBacklogHasNotDrained(@TempDir Path dir)
      throws Exception {
    // Pin the settle disk write SHUT so nothing reaches the immutable store — the whole chain piles
    // up in the volatile fragment, far past k. The >k rollback/reorg refusal (Ouroboros common
    // prefix — the deep-reorg / #52 protection) MUST still hold WITHOUT awaiting any settle: a
    // block
    // ≥k deep is logically immutable even though it is physically still in the (un-settled)
    // fragment.
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    CountDownLatch unpin = new CountDownLatch(1);
    ChainDb.SettleAppender pinned =
        (bn, sl, h, hd, bd) -> {
          try {
            unpin.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          immutable.append(bn, sl, h, hd, bd);
        };
    int k = 4;
    ChainDb db = new ChainDb(immutable, k, pinned);
    try {
      for (int i = 0; i <= 20; i++) {
        assertTrue(db.addBlock(block(i))); // recent grows ~17 past k while the settler is pinned
      }
      assertTrue(immutable.tip().isEmpty(), "the backlog never settled — the settler is pinned");
      assertEquals(
          20, db.tip().orElseThrow().blockNo(), "tip=20; the deep blocks are still volatile");

      // A roll/reorg to a block DEEPER than k is refused — NO awaitSettled. hash(15) is depth 5 >
      // 4.
      assertFalse(
          db.rollbackTo(hash(15)),
          "a >k-deep rollback is refused though the target is still in the un-settled fragment");
      assertEquals(
          20, db.tip().orElseThrow().blockNo(), "a refused rollback leaves the chain intact");
      assertFalse(
          db.switchToFork(hash(10), List.of(forkBlock(11, hash(10)))),
          "a >k-deep reorg (depth 10) is refused under backlog — the deep-reorg protection holds");
      assertEquals(20, db.tip().orElseThrow().blockNo());

      // The bound is exactly k: a roll within k is still permitted, also without any settling.
      assertTrue(db.rollbackTo(hash(16)), "a <=k-deep rollback (depth 4 == k) is still allowed");
      assertEquals(16, db.tip().orElseThrow().blockNo());
    } finally {
      unpin.countDown(); // let the settler drain so close() can join it
      db.close();
    }
  }

  // ---- 4. concurrency stress: many addBlock racers, one valid chain -----------------------------

  @Test
  @Timeout(60)
  void manyConcurrentAdoptersProduceExactlyOneValidContiguousChain(@TempDir Path dir)
      throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    int k = 16;
    int target = 500;
    AtomicReference<Throwable> failure = new AtomicReference<>();
    try (ChainDb db = new ChainDb(immutable, k)) {
      int threads = 6;
      Thread[] ts = new Thread[threads];
      for (int t = 0; t < threads; t++) {
        ts[t] =
            new Thread(
                () -> {
                  try {
                    while (failure.get() == null) {
                      StoredBlock tip = db.tip().orElse(null);
                      long nextNo = tip == null ? 0 : tip.blockNo() + 1;
                      if (nextNo >= target) {
                        break;
                      }
                      // Race to extend the current tip. Only the linking block wins; a colliding
                      // attempt (another thread already extended) returns false → reread + retry.
                      byte[] prev = tip == null ? new byte[0] : tip.hash();
                      db.addBlock(
                          new ChainDb.Block(
                              nextNo,
                              100L * nextNo,
                              hash((int) nextNo),
                              prev,
                              header((int) nextNo),
                              body((int) nextNo)));
                    }
                  } catch (Throwable e) {
                    failure.compareAndSet(null, e);
                  }
                });
      }
      for (Thread th : ts) {
        th.start();
      }
      for (Thread th : ts) {
        th.join();
      }
      if (failure.get() != null) {
        throw new AssertionError("a concurrent adopter failed", failure.get());
      }
      db.awaitSettled();

      // Exactly one valid, contiguous chain 0..target-1 — no lost, no duplicated block.
      assertEquals(target, db.size(), "no block lost or double-counted across the two stores");
      assertEquals(target - 1, db.tip().orElseThrow().blockNo());
      long count = 0;
      byte[] c = null;
      Optional<StoredBlock> nb;
      while ((nb = db.next(c)).isPresent()) {
        assertEquals(count, nb.get().blockNo(), "contiguous: no gap, no duplicate");
        count++;
        c = nb.get().hash();
      }
      assertEquals(target, count, "every block 0..target-1 present exactly once");
      assertEquals(
          target - 1 - k,
          immutable.tip().orElseThrow().blockNo(),
          "the deepest blocks settled; the last k remain volatile");
    }
  }
}
