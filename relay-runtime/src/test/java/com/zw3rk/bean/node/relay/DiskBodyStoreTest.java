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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.follow.FollowBlock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link DiskBodyStore} — the off-heap (segment-file) body store: round-trip, reorg
 * removal, segment-unlink GC (bounded disk), large bodies, clear/close, and that {@link
 * WindowedChainReader} serves byte-exact through it.
 */
final class DiskBodyStoreTest {

  private static byte[] hash(int i) {
    byte[] h = new byte[32];
    h[0] = (byte) i;
    h[1] = (byte) 0x5a;
    return h;
  }

  private static byte[] body(int i) {
    return ("body-" + i).getBytes();
  }

  @Test
  void storesAndServesABodyOffHeap(@TempDir Path tmp) {
    try (DiskBodyStore store = new DiskBodyStore(tmp.resolve("bodies"))) {
      store.put(hash(1), body(1));
      assertArrayEquals(body(1), store.get(hash(1)).orElseThrow());
      assertTrue(store.get(hash(2)).isEmpty(), "unknown hash → empty");
    }
  }

  @Test
  void removeDropsTheBody(@TempDir Path tmp) {
    try (DiskBodyStore store = new DiskBodyStore(tmp.resolve("bodies"))) {
      store.put(hash(1), body(1));
      store.remove(hash(1));
      assertTrue(store.get(hash(1)).isEmpty());
      store.remove(hash(9)); // removing an absent hash is a no-op
    }
  }

  @Test
  void rePuttingTheSameHashKeepsTheLatest(@TempDir Path tmp) {
    try (DiskBodyStore store = new DiskBodyStore(tmp.resolve("bodies"))) {
      store.put(hash(1), "first".getBytes());
      store.put(hash(1), "second".getBytes());
      assertArrayEquals("second".getBytes(), store.get(hash(1)).orElseThrow());
    }
  }

  @Test
  void evictionUnlinksDeadSegmentsSoDiskStaysBounded(@TempDir Path tmp) {
    Path dir = tmp.resolve("bodies");
    // Tiny segments ⇒ each ~6-byte body lands in its own segment, so we can watch GC unlink them.
    try (DiskBodyStore store = new DiskBodyStore(dir, 10)) {
      for (int i = 0; i < 5; i++) {
        store.put(hash(i), body(i));
      }
      assertEquals(5, store.segmentCount(), "one segment per body at this segment size");

      // Remove the oldest four (window advancing): their sealed segments are unlinked.
      for (int i = 0; i < 4; i++) {
        store.remove(hash(i));
      }
      assertEquals(
          1, store.segmentCount(), "dead sealed segments GC'd; only the active one remains");
      assertArrayEquals(body(4), store.get(hash(4)).orElseThrow());
      for (int i = 0; i < 4; i++) {
        assertTrue(store.get(hash(i)).isEmpty(), "evicted body " + i + " gone");
      }
      // The on-disk segment files actually went away (not just the index).
      assertTrue(diskSegmentFiles(dir) <= 1, "at most the active segment file remains on disk");
    }
  }

  @Test
  void survivesAReorgRemoveThenReAdd(@TempDir Path tmp) {
    try (DiskBodyStore store = new DiskBodyStore(tmp.resolve("bodies"), 32)) {
      for (int i = 0; i <= 4; i++) {
        store.put(hash(i), body(i));
      }
      // Reorg: drop 3,4 and adopt a different fork 3',4'.
      store.remove(hash(3));
      store.remove(hash(4));
      store.put(hash(33), "fork-3".getBytes());
      store.put(hash(44), "fork-4".getBytes());

      assertArrayEquals("fork-3".getBytes(), store.get(hash(33)).orElseThrow());
      assertArrayEquals("fork-4".getBytes(), store.get(hash(44)).orElseThrow());
      assertTrue(store.get(hash(3)).isEmpty(), "old fork block dropped");
      assertArrayEquals(body(2), store.get(hash(2)).orElseThrow(), "common prefix retained");
    }
  }

  @Test
  void aBodyLargerThanASegmentStillFits(@TempDir Path tmp) {
    try (DiskBodyStore store = new DiskBodyStore(tmp.resolve("bodies"), 16)) {
      byte[] big = new byte[1000];
      Arrays.fill(big, (byte) 0x7e);
      store.put(hash(1), big);
      assertArrayEquals(
          big, store.get(hash(1)).orElseThrow(), "a >segment body gets its own segment");
    }
  }

  @Test
  void clearEmptiesAndCloseDeletesTheDir(@TempDir Path tmp) {
    Path dir = tmp.resolve("bodies");
    DiskBodyStore store = new DiskBodyStore(dir);
    store.put(hash(1), body(1));
    store.put(hash(2), body(2));
    store.clear();
    assertEquals(0, store.segmentCount());
    assertTrue(store.get(hash(1)).isEmpty(), "cleared");
    store.close();
    assertFalse(Files.exists(dir), "close deletes the (now empty) store dir");
  }

  @Test
  void aStaleStoreDirIsResetOnOpen(@TempDir Path tmp) throws Exception {
    Path dir = tmp.resolve("bodies");
    Files.createDirectories(dir);
    Files.writeString(dir.resolve("seg-00000000.dat"), "garbage from a prior run");
    try (DiskBodyStore store = new DiskBodyStore(dir)) {
      // The stale segment was deleted on open; nothing is served from it.
      assertTrue(store.get(hash(0)).isEmpty());
      assertEquals(0, store.segmentCount());
    }
  }

  // ---- end-to-end through the windowed reader ---------------------------------------------------

  @Test
  void theWindowedReaderServesByteExactThroughTheDiskStore(@TempDir Path tmp) {
    WindowedChainReader reader =
        new WindowedChainReader(10, new DiskBodyStore(tmp.resolve("bodies"), 64), null);
    try {
      for (int i = 0; i < 5; i++) {
        byte[] prev = i == 0 ? new byte[0] : hash(i - 1);
        assertTrue(
            reader.addBlock(
                new FollowBlock(i, 100L * i, hash(i), prev, ("h" + i).getBytes(), body(i))));
      }
      for (int i = 0; i < 5; i++) {
        assertArrayEquals(
            body(i),
            reader.block(Point.at(100L * i, hash(i))).orElseThrow(),
            "block " + i + " served byte-exact from disk");
      }
      // A rollback drops the orphaned bodies from disk too.
      assertTrue(reader.rollbackTo(Point.at(200L, hash(2))));
      assertTrue(
          reader.block(Point.at(300L, hash(3))).isEmpty(), "rolled-back body gone from disk");
      assertArrayEquals(body(2), reader.block(Point.at(200L, hash(2))).orElseThrow());
    } finally {
      reader.close();
    }
  }

  private static long diskSegmentFiles(Path dir) {
    try (var s = Files.newDirectoryStream(dir, "seg-*.dat")) {
      long n = 0;
      for (Path ignored : s) {
        n++;
      }
      return n;
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }
}
