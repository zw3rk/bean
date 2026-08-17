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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression: {@link LsmUtxoStore#scanLive} must capture its two merge sources in the mirror image
 * of {@link LsmUtxoStore#flush}'s publication order, or a flush landing between the captures makes
 * the just-flushed live entries invisible to the <b>whole</b> scan.
 *
 * <p><b>The defect.</b> {@code scanLive} used to read {@code runs.get()} first and snapshot the
 * memtable second, while {@code flush} publishes the new run first and drops the settled keys from
 * the memtable second — opposite orders. A flush completing in that capture gap therefore published
 * its run after the run list was taken (so the run is not scanned) and dropped the keys before the
 * memtable was snapshotted (so the memtable no longer has them): the entries are in neither source.
 * Nothing throws — {@code scanLive}'s 16-attempt retry only engages on the {@link
 * IllegalStateException} of a reclaimed run — so the N2C {@code GetUTxOByAddress} query silently
 * returns an <i>incomplete</i> UTxO set to the client.
 *
 * <p><b>Determinism.</b> The interleaving is driven through {@code
 * setScanLiveCaptureGapHookForTest}, a seam invoked at exactly the point between the two captures,
 * not a sleep — so the flush is guaranteed to land in the window under test. The flush runs on
 * (and is joined from) a separate thread, so the shared state the scan then reads is exactly what a
 * concurrent flusher would have left. The hook sits at the same textual position for either capture
 * order, so this test fails with the inverted order and passes with the fixed one.
 */
final class Regression_scanlive_flush_capture_gap {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final int LIVE = 8;
  private static final long SETTLED_SLOT = 10;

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

  /** The 40-byte merged-scan keys of the whole live set, as the scan must report them. */
  private static Set<String> expectedKeys() {
    Set<String> keys = new TreeSet<>();
    for (int i = 0; i < LIVE; i++) {
      keys.add(hex(UtxoRun.key(txId(i), 0)));
    }
    return keys;
  }

  /** Flush on a foreign thread and wait for it — a whole concurrent flush inside the gap. */
  private static void flushOnAnotherThread(LsmUtxoStore store) {
    Thread flusher =
        new Thread(
            () -> {
              try {
                store.flush(SETTLED_SLOT);
              } catch (IOException e) {
                throw new UncheckedIOException(e);
              }
            },
            "capture-gap-flusher");
    flusher.start();
    try {
      flusher.join();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted waiting for the interleaved flush", interrupted);
    }
  }

  @Test
  @Timeout(60)
  void aFlushLandingInTheCaptureGapNeverHidesALiveEntry(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BPK)) {
      for (int i = 0; i < LIVE; i++) {
        store.put(txId(i), 0, value(i), SETTLED_SLOT);
      }
      assertEquals(0, store.runCount(), "nothing is on disk yet — the whole live set is unflushed");

      AtomicInteger gaps = new AtomicInteger();
      store.setScanLiveCaptureGapHookForTest(
          () -> {
            if (gaps.getAndIncrement() == 0) {
              flushOnAnotherThread(store); // completes entirely inside the capture gap
            }
          });

      List<String> visited = new ArrayList<>();
      store.scanLive((k, v) -> visited.add(hex(k)));
      store.setScanLiveCaptureGapHookForTest(null);

      assertTrue(gaps.get() >= 1, "the capture-gap seam must have been exercised");
      assertEquals(1, store.runCount(), "the interleaved flush did publish its run");
      assertEquals(
          expectedKeys(),
          new TreeSet<>(visited),
          "a flush inside scanLive's capture gap must not hide any live entry from the scan");
      assertEquals(
          LIVE, visited.size(), "each live entry is visited exactly once (same-key dedup holds)");
    }
  }

  /** Positive control: with no interleaving the same scan reports the same complete live set. */
  @Test
  @Timeout(60)
  void theUndisturbedScanReportsTheWholeLiveSet(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BPK)) {
      for (int i = 0; i < LIVE; i++) {
        store.put(txId(i), 0, value(i), SETTLED_SLOT);
      }
      store.flush(SETTLED_SLOT); // half the sources on disk, memtable empty
      store.put(txId(LIVE), 0, value(LIVE), SETTLED_SLOT + 1); // one unflushed entry on top

      List<String> visited = new ArrayList<>();
      store.scanLive((k, v) -> visited.add(hex(k)));

      Set<String> expected = expectedKeys();
      expected.add(hex(UtxoRun.key(txId(LIVE), 0)));
      assertEquals(expected, new TreeSet<>(visited), "run entries plus the unflushed tail");
      assertEquals(LIVE + 1, visited.size(), "no duplicates across the memtable/run boundary");
    }
  }
}
