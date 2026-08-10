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

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Regression: closing ChainDb must not interrupt a durability force already in progress. */
final class Regression_chaindb_close_does_not_interrupt_inflight_sync {

  private static ChainDb.Block block() {
    return new ChainDb.Block(
        0, 0, new byte[32], new byte[0], new byte[] {(byte) 0x80}, new byte[] {1});
  }

  private static void awaitCloseJoining(Thread closer, AtomicBoolean syncInterrupted)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      if (syncInterrupted.get()) {
        return; // RED: old close interrupted the action before joining the syncer
      }
      for (StackTraceElement frame : closer.getStackTrace()) {
        if (frame.getClassName().equals(ChainDb.class.getName())
            && frame.getMethodName().equals("stopSyncer")) {
          return; // GREEN: close is specifically waiting for the syncer to return
        }
      }
      Thread.sleep(1);
    }
    fail("close neither interrupted the sync action nor reached its syncer join");
  }

  private static void awaitImmutableAppend(ImmutableDb immutable) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (immutable.tipNumber().isEmpty() && System.nanoTime() < deadline) {
      Thread.sleep(1);
    }
  }

  @RepeatedTest(100)
  @Timeout(10)
  void closeWakesButDoesNotInterruptInflightDurabilitySync(@TempDir Path dir) throws Exception {
    CountDownLatch syncEntered = new CountDownLatch(1);
    CountDownLatch releaseSync = new CountDownLatch(1);
    AtomicBoolean syncInterrupted = new AtomicBoolean();
    AtomicBoolean closerInterruptRestored = new AtomicBoolean();
    AtomicReference<Throwable> closeFailure = new AtomicReference<>();
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    ChainDb db =
        new ChainDb(
            immutable,
            0,
            null,
            null,
            () -> {
              syncEntered.countDown();
              boolean interrupted = false;
              while (true) {
                try {
                  releaseSync.await();
                  break;
                } catch (InterruptedException caught) {
                  interrupted = true;
                  syncInterrupted.set(true);
                }
              }
              if (interrupted) {
                Thread.currentThread().interrupt();
              }
            },
            1);
    Thread closer = null;
    try {
      assertTrue(db.addBlock(block()), "k=0 makes the block eligible to settle");
      awaitImmutableAppend(immutable);
      assertTrue(syncEntered.await(5, TimeUnit.SECONDS), "background durability sync entered");

      closer =
          Thread.ofPlatform()
              .name("chaindb-close-regression")
              .start(
                  () -> {
                    try {
                      db.close();
                    } catch (Throwable failure) {
                      closeFailure.set(failure);
                    } finally {
                      closerInterruptRestored.set(Thread.currentThread().isInterrupted());
                    }
                  });
      awaitCloseJoining(closer, syncInterrupted);

      assertFalse(
          syncInterrupted.get(),
          "close must wake a sleeping syncer without interrupting an in-flight file force");
      assertTrue(closer.isAlive(), "close waits for the in-flight durability sync to finish");

      closer.interrupt(); // caller interruption during the join must be deferred until close ends
      releaseSync.countDown();
      closer.join(TimeUnit.SECONDS.toMillis(5));
      assertFalse(closer.isAlive(), "close finishes after the durability sync returns");
      assertNull(closeFailure.get(), "close completes without a storage failure");
      assertTrue(
          closerInterruptRestored.get(),
          "an interrupt received during the syncer join is restored after final channel close");
    } finally {
      releaseSync.countDown();
      if (closer == null) {
        db.close();
      } else {
        closer.join(TimeUnit.SECONDS.toMillis(5));
      }
    }
  }

  @Test
  @Timeout(10)
  void interruptedCallerStillCompletesCloseThenGetsItsInterruptBack(@TempDir Path dir)
      throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    ChainDb db = new ChainDb(immutable, 0);
    AtomicBoolean interruptRestored = new AtomicBoolean();
    AtomicReference<Throwable> closeFailure = new AtomicReference<>();
    Thread closer =
        Thread.ofPlatform()
            .name("chaindb-interrupted-close-regression")
            .start(
                () -> {
                  Thread.currentThread().interrupt();
                  try {
                    db.close();
                  } catch (Throwable failure) {
                    closeFailure.set(failure);
                  } finally {
                    interruptRestored.set(Thread.currentThread().isInterrupted());
                  }
                });
    try {
      closer.join(TimeUnit.SECONDS.toMillis(5));
      assertFalse(closer.isAlive(), "close completes despite the caller's pending interrupt");
      assertNull(closeFailure.get(), "caller interruption must not abandon close halfway through");
      assertTrue(
          interruptRestored.get(), "close restores the caller's interrupt after channel I/O");
    } finally {
      if (closer.isAlive()) {
        closer.interrupt();
        closer.join(TimeUnit.SECONDS.toMillis(5));
      }
      if (closeFailure.get() != null) {
        db.close();
      }
    }
  }

  @Test
  @Timeout(15)
  void closeWakesSleepingSyncerWithoutRunningDurabilityAction(@TempDir Path dir) throws Exception {
    AtomicInteger durabilitySyncs = new AtomicInteger();
    AtomicReference<Throwable> closeFailure = new AtomicReference<>();
    ChainDb db =
        new ChainDb(
            new ImmutableDb(dir.resolve("immutable")),
            0,
            null,
            null,
            durabilitySyncs::incrementAndGet,
            TimeUnit.SECONDS.toMillis(5));
    Thread closer = null;
    try {
      long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (db.syncerStateForTest() != Thread.State.TIMED_WAITING
          && System.nanoTime() < waitDeadline) {
        Thread.sleep(1);
      }
      assertEquals(
          Thread.State.TIMED_WAITING,
          db.syncerStateForTest(),
          "syncer reached its long-cadence monitor wait");

      closer =
          Thread.ofPlatform()
              .name("chaindb-sleeping-syncer-close-regression")
              .start(
                  () -> {
                    try {
                      db.close();
                    } catch (Throwable failure) {
                      closeFailure.set(failure);
                    }
                  });
      closer.join(TimeUnit.SECONDS.toMillis(1));
      assertFalse(closer.isAlive(), "monitor notification wakes the sleeping syncer promptly");
      assertNull(closeFailure.get(), "close completes without a storage failure");
      assertEquals(
          0, durabilitySyncs.get(), "shutdown wake does not run unrequested durability work");
    } finally {
      if (closer == null) {
        db.close();
      } else if (closer.isAlive()) {
        closer.join(TimeUnit.SECONDS.toMillis(6));
        assertFalse(closer.isAlive(), "finite test cadence prevents a wedged test worker");
      }
    }
  }

  @Test
  @Timeout(10)
  void closeWaitsBeyondFormerTimeoutWithoutClosingImmutableChannel(@TempDir Path dir)
      throws Exception {
    CountDownLatch syncEntered = new CountDownLatch(1);
    CountDownLatch releaseSync = new CountDownLatch(1);
    AtomicReference<Throwable> closeFailure = new AtomicReference<>();
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    ChainDb db =
        new ChainDb(
            immutable,
            0,
            null,
            null,
            () -> {
              syncEntered.countDown();
              try {
                releaseSync.await();
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
              }
            },
            1);
    Thread closer = null;
    try {
      assertTrue(db.addBlock(block()), "k=0 makes the block eligible to settle");
      awaitImmutableAppend(immutable);
      assertTrue(syncEntered.await(5, TimeUnit.SECONDS), "background durability sync entered");
      closer =
          Thread.ofPlatform()
              .name("chaindb-timeout-close-regression")
              .start(
                  () -> {
                    try {
                      db.close();
                    } catch (Throwable failure) {
                      closeFailure.set(failure);
                    }
                  });

      closer.join(2500);
      assertTrue(closer.isAlive(), "close keeps waiting for an in-flight force beyond two seconds");
      assertNull(closeFailure.get(), "close does not fail merely because the force is slow");
      immutable.sync(); // still succeeds: close did not close the channel under the live syncer
      releaseSync.countDown();
      closer.join(TimeUnit.SECONDS.toMillis(5));
      assertFalse(closer.isAlive(), "close finishes after the durability sync returns");
      assertNull(closeFailure.get(), "close completes without a storage failure");
    } finally {
      releaseSync.countDown();
      if (closer != null) {
        closer.join(TimeUnit.SECONDS.toMillis(5));
      }
      if (closer == null || closeFailure.get() != null) {
        db.close();
      }
    }
  }
}
