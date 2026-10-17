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
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression: {@link ChainDb#next(byte[]) next(null)} — "give me the chain's FIRST block", the answer
 * a from-origin ChainSync peer starts from — must never skip block 0.
 *
 * <p><b>The defect.</b> {@code next(null)} read the settled store first and fell back to the
 * volatile front, the one cross-store read that ran <em>against</em> the module's APPEND-THEN-REMOVE
 * reading direction. During the first-ever settle (settled store still empty, the fragment having
 * just exceeded {@code k}) a reader could sample the empty settled store, have the settler append
 * block 0 and remove it from {@code recent}, and then read {@code recent.peekFirst()} — the SECOND
 * block. A from-origin peer then received a block whose {@code prevHash} it cannot resolve. The
 * window is one-shot per store lifetime, which is exactly why it needs a test rather than luck.
 *
 * <p><b>Determinism.</b> The interleaving is driven through {@code
 * setFirstBlockOverlapHookForTest}, a seam invoked at the exact point between the two cross-store
 * reads, so the settle is guaranteed to land inside the window (no sleeps). The settler is a real
 * background settler doing a real {@link ImmutableDb} append; the hook only releases it and waits
 * for {@link ChainDb#awaitSettled()}.
 *
 * <p>{@link ChainDb#atNumber} already handled the same overlap by re-consulting the settled store
 * after a volatile miss; the fix makes {@code next(null)} do the same.
 */
final class Regression_chaindb_next_origin_first_settle {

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

  @Test
  @Timeout(60)
  void theFirstEverSettleLandingInsideNextNullStillYieldsBlockZero(@TempDir Path dir)
      throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    CountDownLatch enteredAppend = new CountDownLatch(1);
    CountDownLatch releaseAppend = new CountDownLatch(1);
    AtomicBoolean firstAppend = new AtomicBoolean(true);
    // The first settle parks INSIDE the disk write, so the settled store is provably still empty
    // when next(null) samples it; later settles run straight through.
    ChainDb.SettleAppender latched =
        (bn, sl, h, hd, bd) -> {
          if (firstAppend.compareAndSet(true, false)) {
            enteredAppend.countDown();
            try {
              releaseAppend.await();
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              throw new IllegalStateException("interrupted in the latched settle", interrupted);
            }
          }
          immutable.append(bn, sl, h, hd, bd);
        };
    ChainDb db = new ChainDb(immutable, 2, latched); // k=2 ⇒ block 0 must settle once block 2 lands
    try {
      db.addBlock(block(0));
      db.addBlock(block(1));
      db.addBlock(block(2));
      assertTrue(enteredAppend.await(30, java.util.concurrent.TimeUnit.SECONDS));
      assertEquals(
          Optional.empty(), immutable.tip(), "the settled store is still empty at the sample point");

      AtomicBoolean interleaved = new AtomicBoolean();
      db.setFirstBlockOverlapHookForTest(
          () -> {
            if (interleaved.compareAndSet(false, true)) {
              releaseAppend.countDown();
              db.awaitSettled(); // block 0 is appended AND removed from `recent` before we read it
            }
          });

      Optional<StoredBlock> first = db.next(null);
      db.setFirstBlockOverlapHookForTest(null);

      assertTrue(interleaved.get(), "the first-settle window must have been exercised");
      assertTrue(first.isPresent(), "the chain's first block is never missing");
      assertEquals(
          0,
          first.get().blockNo(),
          "next(null) must return block 0 even when the first settle lands mid-read");
      assertArrayEquals(hash(0), first.get().hash(), "and it is block 0's bytes, not block 1's");
    } finally {
      releaseAppend.countDown();
      db.close();
    }
  }

  /** Positive control: the undisturbed from-origin read yields block 0 from either store. */
  @Test
  @Timeout(60)
  void nextNullYieldsBlockZeroBeforeAndAfterTheFirstSettle(@TempDir Path dir) throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    try (ChainDb db = new ChainDb(immutable, 2)) { // ChainDb.close() closes the settled store
      db.addBlock(block(0));
      db.addBlock(block(1));
      Optional<StoredBlock> volatileOnly = db.next(null);
      assertTrue(volatileOnly.isPresent(), "wholly-volatile chain: block 0 comes from the fragment");
      assertEquals(0, volatileOnly.get().blockNo());

      db.addBlock(block(2));
      db.addBlock(block(3));
      db.awaitSettled();
      assertTrue(immutable.tip().isPresent(), "blocks past k have settled");
      Optional<StoredBlock> settled = db.next(null);
      assertTrue(settled.isPresent(), "settled chain: block 0 comes from the settled store");
      assertEquals(0, settled.get().blockNo());
      assertArrayEquals(hash(0), settled.get().hash());
      // And the successor walk still steps 0 → 1 across the boundary.
      Optional<StoredBlock> second = db.next(hash(0));
      assertTrue(second.isPresent());
      assertEquals(1, second.get().blockNo());
    }
  }

  @Test
  @Timeout(60)
  void theFirstEverSettleLandingInsideNextHeaderNullStillYieldsBlockZero(@TempDir Path dir)
      throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    CountDownLatch enteredAppend = new CountDownLatch(1);
    CountDownLatch releaseAppend = new CountDownLatch(1);
    AtomicBoolean firstAppend = new AtomicBoolean(true);
    ChainDb.SettleAppender latched =
        (bn, sl, h, hd, bd) -> {
          if (firstAppend.compareAndSet(true, false)) {
            enteredAppend.countDown();
            try {
              releaseAppend.await();
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              throw new IllegalStateException("interrupted in the latched settle", interrupted);
            }
          }
          immutable.append(bn, sl, h, hd, bd);
        };
    ChainDb db = new ChainDb(immutable, 2, latched);
    try {
      db.addBlock(block(0));
      db.addBlock(block(1));
      db.addBlock(block(2));
      assertTrue(enteredAppend.await(30, java.util.concurrent.TimeUnit.SECONDS));
      assertEquals(
          Optional.empty(),
          immutable.tipHeader(),
          "the settled store is still empty at the sample point");

      AtomicBoolean interleaved = new AtomicBoolean();
      db.setFirstBlockOverlapHookForTest(
          () -> {
            if (interleaved.compareAndSet(false, true)) {
              releaseAppend.countDown();
              db.awaitSettled();
            }
          });

      Optional<ImmutableDb.StoredHeader> first = db.nextHeader(null);
      db.setFirstBlockOverlapHookForTest(null);

      assertTrue(interleaved.get(), "the first-settle window must have been exercised");
      assertTrue(first.isPresent(), "the chain's first block header is never missing");
      assertEquals(
          0,
          first.get().blockNo(),
          "nextHeader(null) must return block 0 even when the first settle lands mid-read");
      assertArrayEquals(hash(0), first.get().hash());
      assertArrayEquals(header(0), first.get().header());
      assertEquals(0L, immutable.bodyReadCount(), "nextHeader(null) must not read any block body");
    } finally {
      releaseAppend.countDown();
      db.close();
    }
  }
}
