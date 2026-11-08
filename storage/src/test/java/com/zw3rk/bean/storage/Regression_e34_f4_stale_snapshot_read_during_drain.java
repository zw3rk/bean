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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * E34-F4: {@code enterDrain} publishes a snapshot that shares the index with the one it replaces.
 * A reader that loaded the pre-drain snapshot can find an entry already moved into the drain file,
 * for which that snapshot has no channel. The read must not throw (pre-fix: a NullPointerException
 * out of {@code get()} into the fold resolver); it retries on the published snapshot and, if it is
 * still stale, reports "not held" so the caller re-acquires the closure.
 */
final class Regression_e34_f4_stale_snapshot_read_during_drain {

  @AfterEach
  void clear() {
    EbTxStore.usableSpaceForTest = null;
    System.clearProperty(EbTxStore.DRAIN_CHUNK_PROPERTY);
    System.setProperty(EbTxStore.COMPACT_MIN_FREE_PROPERTY, "0");
  }

  private static byte[] eb(int n) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) 0x11);
    h[31] = (byte) n;
    return h;
  }

  @Test
  void aReaderOnThePreDrainSnapshotDoesNotThrow(@TempDir Path dir) throws Exception {
    try (EbTxStore s = new EbTxStore(dir)) {
      for (int i = 0; i < 20; i++) {
        s.put(i, eb(i), List.of(new byte[40_000]));
        if (i % 2 == 0) {
          s.markCertified(i, eb(i));
        }
      }
      s.markCertifiedSetComplete();
      Field snap = EbTxStore.class.getDeclaredField("snapshot");
      snap.setAccessible(true);
      Object before = snap.get(s);
      // Survivors do not fit beside the file: drain in place, one chunk, then pause.
      System.setProperty(EbTxStore.COMPACT_MIN_FREE_PROPERTY, "1000000");
      System.setProperty(EbTxStore.DRAIN_CHUNK_PROPERTY, "100000");
      int[] calls = {0};
      EbTxStore.usableSpaceForTest = () -> ++calls[0] <= 2 ? 1_200_000L : 1_000_000L;
      s.pruneUncertifiedBelow(20);
      Object after = snap.get(s);

      Method index = before.getClass().getDeclaredMethod("index");
      index.setAccessible(true);
      @SuppressWarnings("unchecked")
      Map<Object, long[]> idx = (Map<Object, long[]>) index.invoke(before);
      long movedEntries = idx.values().stream().filter(l -> l.length == 3).count();
      assertTrue(movedEntries > 0, "the drain must have moved at least one certified record");

      // A reader still holding the pre-drain snapshot: every moved entry must read without a
      // throw (empty = "not held" is the resolver's re-acquire signal).
      snap.set(s, before);
      for (int i = 0; i < 20; i += 2) {
        int slot = i;
        assertDoesNotThrow(() -> s.get(slot, eb(slot)), "stale-snapshot read of slot " + slot);
      }
      // Back on the published snapshot every certified record reads in full.
      snap.set(s, after);
      for (int i = 0; i < 20; i += 2) {
        Optional<List<byte[]>> got = s.get(i, eb(i));
        assertTrue(got.isPresent(), "certified slot " + i + " must be held");
        assertEquals(40_000, got.get().get(0).length);
      }
    }
  }
}
