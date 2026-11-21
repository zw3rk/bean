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

import static com.zw3rk.bean.storage.Regression_lsm_reclaimed_run_leaves_a_reader_interrupted.churn;
import static com.zw3rk.bean.storage.Regression_lsm_reclaimed_run_leaves_a_reader_interrupted.seedId;
import static com.zw3rk.bean.storage.Regression_lsm_reclaimed_run_leaves_a_reader_interrupted.seeded;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The run leases of {@link LsmUtxoStore} on its other read paths ({@code scanLive}, {@code
 * contains}) and around {@link LsmUtxoStore#close}: no reader is left interrupted, no lease
 * outlives its read (a throwing visitor included), a close waits for a running scan, and a read
 * after the close fails naming the closed store.
 */
final class LsmUtxoStoreLeaseTest {

  private static final int SEEDS = Regression_lsm_reclaimed_run_leaves_a_reader_interrupted.KEYS;
  private static final int SEED_BYTES =
      Regression_lsm_reclaimed_run_leaves_a_reader_interrupted.VALUE.length;

  /** Seed keys a scan saw with the seed value, as a bit set (all four = 0b1111). */
  private static int seedsSeen(byte[] key, byte[] value, int seen) {
    for (int i = 0; i < SEEDS; i++) {
      if (Arrays.equals(key, 0, 32, seedId(i), 0, 32) && value.length == SEED_BYTES) {
        return seen | (1 << i);
      }
    }
    return seen;
  }

  private static int leased(LsmUtxoStore store) {
    int n = 0;
    for (UtxoRun run : store.runsForTest()) {
      n += run.leasedReaders();
    }
    return n;
  }

  @Test
  void scansAndProbesRacingCompactionLeaveNoInterruptAndNoLease(@TempDir Path dir)
      throws Exception {
    try (LsmUtxoStore store = seeded(dir)) {
      AtomicBoolean stop = new AtomicBoolean();
      AtomicLong interrupted = new AtomicLong();
      AtomicLong incomplete = new AtomicLong();
      AtomicLong scans = new AtomicLong();
      AtomicLong probes = new AtomicLong();
      List<Thread> threads = new ArrayList<>();
      for (int t = 0; t < 2; t++) {
        threads.add(
            Thread.ofPlatform()
                .start(
                    () -> {
                      while (!stop.get()) {
                        int[] seen = {0};
                        store.scanLive((k, v) -> seen[0] = seedsSeen(k, v, seen[0]));
                        if (seen[0] != (1 << SEEDS) - 1) {
                          incomplete.incrementAndGet();
                        }
                        scans.incrementAndGet();
                        if (Thread.interrupted()) {
                          interrupted.incrementAndGet();
                        }
                      }
                    }));
        threads.add(
            Thread.ofPlatform()
                .start(
                    () -> {
                      while (!stop.get()) {
                        for (int i = 0; i < SEEDS; i++) {
                          if (!store.contains(seedId(i), 0)) {
                            incomplete.incrementAndGet();
                          }
                          probes.incrementAndGet();
                          if (Thread.interrupted()) {
                            interrupted.incrementAndGet();
                          }
                        }
                      }
                    }));
      }
      try {
        churn(store, 2, 300);
      } finally {
        stop.set(true);
        for (Thread t : threads) {
          t.join();
        }
      }
      assertTrue(scans.get() > 10 && probes.get() > 100, scans + " scans, " + probes + " probes");
      assertEquals(0, incomplete.get(), "a scan missed a seed key or a probe missed one");
      assertEquals(0, interrupted.get(), "a scan or probe left its thread interrupted");
      assertEquals(0, leased(store), "a lease outlived its read");
    }
  }

  @Test
  void aCloseDuringAScanKeepsTheMappingUntilTheScanEnds(@TempDir Path dir) throws Exception {
    LsmUtxoStore store = seeded(dir);
    CountDownLatch inside = new CountDownLatch(1);
    CountDownLatch proceed = new CountDownLatch(1);
    AtomicInteger seen = new AtomicInteger();
    AtomicReferenceHolder failure = new AtomicReferenceHolder();
    Thread scan =
        Thread.ofPlatform()
            .start(
                () -> {
                  try {
                    store.scanLive(
                        (k, v) -> {
                          if (inside.getCount() > 0) {
                            inside.countDown();
                            try {
                              proceed.await();
                            } catch (InterruptedException e) {
                              throw new IllegalStateException(e);
                            }
                          }
                          seen.set(seedsSeen(k, v, seen.get()));
                        });
                  } catch (RuntimeException e) {
                    failure.value = e;
                  }
                });
    assertTrue(inside.await(30, TimeUnit.SECONDS), "the scan reached its first entry");
    List<UtxoRun> captured = store.runsForTest();
    assertFalse(captured.isEmpty());
    store.close();
    for (UtxoRun run : captured) {
      assertFalse(run.mappingClosed(), "close released a mapping the scan is inside");
    }
    proceed.countDown();
    scan.join();
    assertEquals(null, failure.value, "the scan failed");
    assertEquals((1 << SEEDS) - 1, seen.get(), "the scan saw every seed key");
    for (UtxoRun run : captured) {
      assertTrue(run.mappingClosed(), "the scan's last release closed the retired run");
    }
  }

  @Test
  void aThrowingVisitorReleasesEveryLease(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seeded(dir)) {
      IllegalArgumentException thrown =
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  store.scanLive(
                      (k, v) -> {
                        throw new IllegalArgumentException("visitor");
                      }));
      assertEquals("visitor", thrown.getMessage());
      assertEquals(0, leased(store), "a lease outlived the scan");
    }
  }

  /** Review F3: after {@code close} a read fails fast, naming the closed store, with a stack. */
  @Test
  void aReadAfterCloseFailsNamingTheClosedStore(@TempDir Path dir) throws Exception {
    LsmUtxoStore store = seeded(dir);
    store.close();
    IllegalStateException first =
        assertThrows(IllegalStateException.class, () -> store.get(seedId(0), 0));
    IllegalStateException second =
        assertThrows(IllegalStateException.class, () -> store.get(seedId(0), 0));
    IllegalStateException probe =
        assertThrows(IllegalStateException.class, () -> store.contains(seedId(0), 0));
    IllegalStateException scan =
        assertThrows(IllegalStateException.class, () -> store.scanLive((k, v) -> {}));
    for (IllegalStateException e : List.of(first, second, probe, scan)) {
      assertEquals("LSM UTxO store is closed", e.getMessage());
      assertTrue(e.getStackTrace().length > 0, "the failure carries a stack");
    }
    assertNotSame(first, second, "each failure is a fresh exception");
  }

  /** A mutable slot for a failure seen on another thread. */
  private static final class AtomicReferenceHolder {
    volatile RuntimeException value;
  }
}
