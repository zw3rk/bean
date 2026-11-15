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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Coalesced settlement fsync (ADR-0034). Master already moves the settlement <em>append</em> off
 * the forge thread via the async settler ({@link ChainDb#settleOldestBeyondK}); this pins the next
 * step — the settler appends with {@code fsync=false} and a background daemon coalesces the
 * durability fsync on a cadence, so the settler drains a burst without an fsync per block (one
 * force flushes the whole file's pending appends).
 *
 * <p>The settling block is {@code k}-deep (final) and already on the network, so a crash losing the
 * un-synced tail is recoverable — {@link Segment#scan()} drops the torn tail on reopen (covered by
 * {@code ImmutableDbTest}) and {@link ChainDb#close()} force-syncs as the backstop.
 *
 * <p>Unlike the inline-settle predecessor, settlement is asynchronous. {@link
 * ChainDb#awaitSettled()} crosses both the append and coalesced-force barriers for deterministic
 * callers.
 */
final class ChainDbDeferredFsyncTest {

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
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
  void settlementDefersTheFsync_thenAwaitSettledForces_andSurvivesReopen(@TempDir Path dir)
      throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    try (ChainDb db = new ChainDb(immutable, 2, null, null, immutable::sync, 60_000)) {
      db.addBlock(block(0));
      db.addBlock(block(1));
      db.addBlock(
          block(2)); // volatile window shrinks to {1,2}; block 0 settles into the ImmutableDb
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (db.immutable().size() == 0 && System.nanoTime() < deadline) {
        Thread.sleep(1);
      }

      assertEquals(1, db.immutable().size(), "block 0 settled out of the k=2 volatile window");
      assertEquals(
          0,
          db.immutable().fsyncCount(),
          "settlement must append fsync=false — the settler cannot force each block");

      db.awaitSettled();
      assertEquals(1, db.immutable().fsyncCount(), "awaitSettled() issues the deferred force");
      assertEquals(0, db.settledTip().orElseThrow().blockNo());
    }
    // Durable across a clean reopen (we synced before close; close() also force-syncs as backstop).
    try (ChainDb db = open(dir, 2)) {
      assertTrue(db.immutable().atNumber(0).isPresent(), "settled block is durable after reopen");
    }
  }

  @Test
  void failedForceKeepsThePendingSignalForRetry(@TempDir Path dir) throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    AtomicInteger attempts = new AtomicInteger();
    try (ChainDb db =
        new ChainDb(
            immutable,
            1,
            null,
            null,
            () -> {
              if (attempts.incrementAndGet() == 1) {
                throw new StorageException("injected force failure");
              }
              immutable.sync();
            },
            60_000)) {
      assertTrue(db.addBlock(block(0)));
      assertTrue(db.addBlock(block(1)));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (immutable.tipNumber().isEmpty() && System.nanoTime() < deadline) {
        Thread.sleep(1);
      }

      assertThrows(StorageException.class, db::sync);
      assertTrue(db.settledTip().isEmpty(), "a failed force cannot publish a durable frontier");

      db.sync();
      assertEquals(2, attempts.get(), "the retained signal drives the retry");
      assertEquals(0, db.settledTip().orElseThrow().blockNo());
    }
  }

  @Test
  void blockedForceHidesTheDurableFrontierWithoutBlockingAdoption(@TempDir Path dir)
      throws Exception {
    Path store = dir.resolve("immutable");
    ImmutableDb immutable = new ImmutableDb(store);
    CountDownLatch forceEntered = new CountDownLatch(1);
    CountDownLatch releaseForce = new CountDownLatch(1);
    ChainDb db =
        new ChainDb(
            immutable,
            1,
            null,
            null,
            () -> {
              forceEntered.countDown();
              try {
                releaseForce.await();
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new StorageException("test force interrupted", interrupted);
              }
              immutable.sync();
            },
            60_000);
    // Own threads for the held force and the adoption: on a 2-core CI runner the common pool has
    // one worker, which the held force occupies, so a common-pool adoption would never start.
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      assertTrue(db.addBlock(block(0)));
      assertTrue(db.addBlock(block(1)));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (immutable.tipNumber().isEmpty() && System.nanoTime() < deadline) {
        Thread.sleep(1);
      }
      assertEquals(0, immutable.tipNumber().orElseThrow(), "block 0 was appended without force");
      assertTrue(db.settledTip().isEmpty(), "checkpoint frontier is hidden before the force");
      assertTrue(immutable.tipSlot().isEmpty(), "durable slot is hidden before the force");

      CompletableFuture<Void> force = CompletableFuture.runAsync(db::sync, pool);
      assertTrue(forceEntered.await(5, TimeUnit.SECONDS), "the coalesced force must start");
      assertFalse(force.isDone(), "the force remains held by the test latch");

      CompletableFuture<Boolean> adoption =
          CompletableFuture.supplyAsync(() -> db.addBlock(block(2)), pool);
      assertTrue(adoption.get(2, TimeUnit.SECONDS), "adoption is independent of force latency");
      assertEquals(2, db.tip().orElseThrow().blockNo());
      assertTrue(db.settledTip().isEmpty(), "no checkpoint can pass a force still in progress");

      releaseForce.countDown();
      force.get(5, TimeUnit.SECONDS);
      db.awaitSettled();
      assertTrue(db.settledTip().isPresent());
      assertTrue(immutable.tipSlot().isPresent());
    } finally {
      releaseForce.countDown();
      pool.shutdownNow();
      db.close();
    }

    try (ImmutableDb reopened = new ImmutableDb(store)) {
      assertTrue(reopened.durableTip().isPresent(), "the forced frontier survives reopen");
    }
  }
}
