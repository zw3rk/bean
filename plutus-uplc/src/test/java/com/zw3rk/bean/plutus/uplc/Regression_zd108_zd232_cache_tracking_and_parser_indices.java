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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BytesKey;
import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.Test;

/**
 * ZD108: a cache install that missed the eviction lock was left untracked forever (never counted,
 * never evicted). ZD232: a text-UPLC numeric variable must be a 1-based de Bruijn index, never a
 * silently reinterpreted name.
 */
class Regression_zd108_zd232_cache_tracking_and_parser_indices {

  private static ProgramKey keyOf(int n) {
    byte[] hash = new byte[28];
    hash[0] = (byte) n;
    hash[1] = (byte) (n >>> 8);
    return new ProgramKey(
        BytesKey.of(hash),
        CostModelParamOrder.PlutusLanguage.PLUTUS_V3,
        12,
        PlutusRules.DIJKSTRA_1_71);
  }

  private static ReentrantLock evictLock() throws Exception {
    Field f = PlutusProgramCache.class.getDeclaredField("EVICT");
    f.setAccessible(true);
    return (ReentrantLock) f.get(null);
  }

  /** (-) Winners that missed the lock are tracked by the next install, and then evictable. */
  @Test
  void installsThatMissedTheEvictionLockAreTrackedLater() throws Exception {
    PlutusProgramCache.clear();
    try {
      ReentrantLock lock = evictLock();
      CountDownLatch held = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      Thread holder =
          new Thread(
              () -> {
                lock.lock();
                held.countDown();
                try {
                  release.await();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                } finally {
                  lock.unlock();
                }
              });
      holder.start();
      held.await();

      long expected = 0;
      int n = 5;
      for (int i = 0; i < n; i++) {
        byte[] flat = new byte[1000];
        flat[0] = (byte) i;
        PlutusProgramCache.install(keyOf(i), new PlutusProgramCache.DecodeFailed(flat, "x"));
        expected += 1000 + PlutusProgramCache.FAILURE_WEIGHT;
      }
      assertEquals(0L, PlutusProgramCache.weightBytes(), "all missed the lock: not yet tracked");
      release.countDown();
      holder.join();

      PlutusProgramCache.install(
          keyOf(99), new PlutusProgramCache.DecodeFailed(new byte[] {9}, "x"));
      expected += 1 + PlutusProgramCache.FAILURE_WEIGHT;
      assertEquals(expected, PlutusProgramCache.weightBytes(), "every winner is now tracked");
    } finally {
      PlutusProgramCache.clear();
    }
  }

  /** (+) Uncontended installs are tracked at once. */
  @Test
  void uncontendedInstallIsTrackedImmediately() {
    PlutusProgramCache.clear();
    try {
      PlutusProgramCache.install(
          keyOf(1), new PlutusProgramCache.DecodeFailed(new byte[] {1}, "x"));
      assertEquals(1 + PlutusProgramCache.FAILURE_WEIGHT, PlutusProgramCache.weightBytes());
    } finally {
      PlutusProgramCache.clear();
    }
  }

  @Test
  void deBruijnIndexMustBeInIntRange() {
    assertThrows(
        IllegalArgumentException.class,
        () -> UplcParser.parse("(program 1.1.0 (lam x 99999999999))"));
    assertTrue(UplcParser.parse("(program 1.1.0 (lam x 1))") != null);
  }

  /** (-) Variables are 1-based (upstream checkScope: {@code i > 0}): index 0 is refused. */
  @Test
  void deBruijnIndexZeroIsRefused() {
    assertThrows(
        IllegalArgumentException.class, () -> UplcParser.parse("(program 1.1.0 (lam x 0))"));
  }

  /** (-) A negative literal is refused as well. */
  @Test
  void negativeDeBruijnIndexIsRefused() {
    assertThrows(
        IllegalArgumentException.class, () -> UplcParser.parse("(program 1.1.0 (lam x -1))"));
  }
}
