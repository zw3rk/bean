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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * STO4-1 regression: {@link LsmUtxoStore#scanLive} must neither re-emit already-visited keys when a
 * concurrent compaction reclaims a run mid-scan, nor swallow an {@link IllegalStateException}
 * thrown by the caller's visitor.
 *
 * <p><b>The defect.</b> The retry loop restarted the k-way merge from the first key without
 * tracking the last emitted key, so any retry re-invoked {@code visitor.accept} for every live key
 * already emitted before the compaction exception. And {@code visitor.accept} ran inside the {@code
 * catch (IllegalStateException)} block, so a visitor {@code IllegalStateException} was mistaken for
 * a reclaimed-run race and retried 16 times.
 *
 * <p><b>Determinism.</b> No sleeps: the mid-scan compaction is driven synchronously from inside the
 * visitor itself (on the first emission), so the reclaim is guaranteed to land while the scan's
 * cursors still reference the now-closed runs.
 */
final class Regression_sto41_scanlive_retry_skips_emitted {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final int LIVE = 4;

  private static byte[] txId(int n) {
    byte[] id = new byte[32];
    id[0] = (byte) (n >>> 8);
    id[31] = (byte) n;
    return id;
  }

  private static byte[] value(int n) {
    return new byte[] {(byte) n, (byte) (n + 1), (byte) (n + 2)};
  }

  private static String hex(byte[] key) {
    return HexFormat.of().formatHex(key);
  }

  /** One live key per run, so a full compaction reclaims every run the scan is reading. */
  private static LsmUtxoStore fourRuns(LsmUtxoStore store) throws Exception {
    for (int i = 0; i < LIVE; i++) {
      store.put(txId(i), 0, value(i), i);
      store.flush(i);
    }
    assertEquals(LIVE, store.runCount(), "setup: one run per live key");
    return store;
  }

  @Test
  @Timeout(60)
  void midScanCompactionNeverReemitsVisitedKeys(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BPK)) {
      fourRuns(store);
      AtomicBoolean compacted = new AtomicBoolean();
      List<String> visited = new ArrayList<>();
      store.scanLive(
          (k, v) -> {
            visited.add(hex(k));
            if (compacted.compareAndSet(false, true)) {
              try {
                store.compactFully(); // reclaims every run the scan is still reading
              } catch (Exception e) {
                throw new UncheckedIOException(new java.io.IOException(e));
              }
            }
          });

      assertTrue(compacted.get(), "the mid-scan compaction must have run");
      TreeSet<String> distinct = new TreeSet<>(visited);
      TreeSet<String> expected = new TreeSet<>();
      for (int i = 0; i < LIVE; i++) {
        expected.add(hex(UtxoRun.key(txId(i), 0)));
      }
      assertEquals(expected, distinct, "the scan must report the whole live set");
      assertEquals(
          LIVE, visited.size(), "each live entry is visited exactly once across compaction retry");
    }
  }

  @Test
  @Timeout(60)
  void visitorIllegalStateExceptionPropagatesImmediately(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BPK)) {
      fourRuns(store);
      IllegalStateException boom = new IllegalStateException("visitor boom");
      AtomicInteger calls = new AtomicInteger();
      IllegalStateException thrown =
          assertThrows(
              IllegalStateException.class,
              () ->
                  store.scanLive(
                      (k, v) -> {
                        calls.incrementAndGet();
                        throw boom;
                      }));
      assertSame(boom, thrown, "the visitor's own exception must propagate unchanged");
      assertEquals(1, calls.get(), "a visitor failure must not be retried as a reclaimed run");
    }
  }

  /** Positive control: with no interleaving the same scan reports the same complete live set. */
  @Test
  @Timeout(60)
  void undisturbedScanReportsTheWholeLiveSetExactlyOnce(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BPK)) {
      fourRuns(store);
      List<String> visited = new ArrayList<>();
      store.scanLive((k, v) -> visited.add(hex(k)));

      TreeSet<String> expected = new TreeSet<>();
      for (int i = 0; i < LIVE; i++) {
        expected.add(hex(UtxoRun.key(txId(i), 0)));
      }
      assertEquals(expected, new TreeSet<>(visited), "run entries are all reported");
      assertEquals(LIVE, visited.size(), "no duplicates without any interleaving");
    }
  }
}
