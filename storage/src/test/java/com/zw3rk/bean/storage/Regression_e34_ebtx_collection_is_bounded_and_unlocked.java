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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * E34 (darwin-2, 2026-11-05): the first uncertified-EB collection on the producer rewrites a 54 GB
 * file with ~13.8 GB free. Two properties the old rewrite lacked:
 *
 * <ul>
 *   <li><b>It must never fill the disk.</b> The rewrite needs the survivors' bytes of extra space
 *       until its rename frees the old file. When that would leave less than the configured
 *       headroom it is deferred, and nothing is dropped.
 *   <li><b>It must not hold the writers.</b> The old rewrite ran under the store monitor, so every
 *       {@code put} — including the live fold's write-through — waited for the whole multi-GB copy.
 *       The bulk copy now runs unlocked; a put lands meanwhile and survives, and so does a record
 *       marked certified while the copy runs.
 * </ul>
 */
final class Regression_e34_ebtx_collection_is_bounded_and_unlocked {

  private static final int RECORD_BYTES = 40_000;

  @AfterEach
  void clearOverrides() {
    EbTxStore.usableSpaceForTest = null;
    System.clearProperty(EbTxStore.COMPACT_RATE_PROPERTY);
    System.clearProperty(EbTxStore.COMPACT_MIN_FREE_PROPERTY);
  }

  private static byte[] eb(int n) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) 0x34);
    h[30] = (byte) (n >> 8);
    h[31] = (byte) n;
    return h;
  }

  private static List<byte[]> txs(int n) {
    byte[] body = new byte[RECORD_BYTES];
    Arrays.fill(body, (byte) n);
    return List.of(body);
  }

  /** Slots 0..count-1, one EB each; every even slot certified; armed. */
  private static EbTxStore populated(Path dir, int count) {
    EbTxStore store = new EbTxStore(dir);
    for (int s = 0; s < count; s++) {
      store.put(s, eb(s), txs(s));
      if (s % 2 == 0) {
        store.markCertified(s, eb(s));
      }
    }
    store.markCertifiedSetComplete();
    return store;
  }

  private static void assertHeld(EbTxStore store, int slot) {
    assertArrayEquals(
        txs(slot).get(0),
        store.get(slot, eb(slot)).orElseThrow().get(0),
        "EB at slot " + slot + " is held and reads back");
  }

  /** (-) Not enough free space for the survivors plus headroom: deferred, nothing dropped. */
  @Test
  void aRewriteThatWouldFillTheDiskIsDeferred(@TempDir Path dir) {
    EbTxStore store = populated(dir, 20);
    long before = store.dataFileLength();
    System.setProperty(EbTxStore.COMPACT_MIN_FREE_PROPERTY, "1000000");
    // 10 certified survivors ≈ 400 kB; 1.2 MB free leaves < 1 MB headroom after writing them.
    EbTxStore.usableSpaceForTest = () -> 1_200_000L;

    assertEquals(0, store.pruneUncertifiedBelow(20), "deferred");
    assertEquals(20, store.size(), "nothing is dropped from the index");
    assertEquals(before, store.dataFileLength(), "nor from disk");
    assertFalse(Files.exists(dir.resolve(EbTxStore.COMPACTING_FILE)), "no staging file left");

    EbTxStore.usableSpaceForTest = () -> 10_000_000L; // the operator freed space
    assertEquals(10, store.pruneUncertifiedBelow(20), "the next tick runs it");
    assertTrue(store.dataFileLength() < before / 2 + RECORD_BYTES);
    for (int s = 0; s < 20; s += 2) {
      assertHeld(store, s);
    }
    store.close();
  }

  /**
   * (+) The bulk copy holds no lock: a put during it returns while the copy is still running, and
   * both that record and one marked certified mid-copy survive the publish and a reopen.
   */
  @Test
  void writersAreNotHeldByTheBulkCopy(@TempDir Path dir) throws Exception {
    EbTxStore store = populated(dir, 60);
    // 30 survivors × 40 kB ≈ 1.2 MB at 300 kB/s: the bulk copy takes ~4 s.
    System.setProperty(EbTxStore.COMPACT_RATE_PROPERTY, "300000");
    AtomicLong removed = new AtomicLong(-1);
    AtomicReference<Throwable> failed = new AtomicReference<>();
    Thread collector =
        Thread.ofPlatform()
            .start(
                () -> {
                  try {
                    removed.set(store.pruneUncertifiedBelow(50));
                  } catch (Throwable t) {
                    failed.set(t);
                  }
                });
    Path staging = dir.resolve(EbTxStore.COMPACTING_FILE);
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (!Files.exists(staging) && System.nanoTime() < deadline) {
      Thread.sleep(5);
    }
    assertTrue(Files.exists(staging), "the bulk copy started");

    store.put(70, eb(70), txs(70)); // a writer during the bulk copy
    store.markCertified(41, eb(41)); // an odd (doomed) record certified mid-copy
    assertTrue(collector.isAlive(), "the put returned while the bulk copy was still running");

    collector.join(30_000);
    assertFalse(collector.isAlive());
    if (failed.get() != null) {
      throw new AssertionError("the collection failed", failed.get());
    }
    // Odd slots below 50 are uncertified: 25, less 41 which was marked mid-copy.
    assertEquals(24, removed.get());
    assertHeld(store, 70);
    assertHeld(store, 41);
    assertFalse(store.contains(43, eb(43)));
    store.close();

    EbTxStore reopened = new EbTxStore(dir);
    assertEquals(30 + 1 + 5 + 1, reopened.size(), "30 even, 41, odd 51..59, 70");
    assertHeld(reopened, 70);
    assertHeld(reopened, 41);
    for (int s = 0; s < 60; s += 2) {
      assertHeld(reopened, s);
    }
    for (int s = 50; s < 60; s++) {
      assertHeld(reopened, s);
    }
    reopened.put(80, eb(80), txs(80)); // the cursor follows the published file
    assertHeld(reopened, 80);
    reopened.close();
  }

  /** (-) A re-put of a bulk-copied key during the copy resolves to one record, also on reopen. */
  @Test
  void aRePutDuringTheBulkCopyStaysOneRecord(@TempDir Path dir) throws Exception {
    EbTxStore store = populated(dir, 40);
    System.setProperty(EbTxStore.COMPACT_RATE_PROPERTY, "300000");
    Thread collector = Thread.ofPlatform().start(() -> store.pruneUncertifiedBelow(40));
    Path staging = dir.resolve(EbTxStore.COMPACTING_FILE);
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (!Files.exists(staging) && System.nanoTime() < deadline) {
      Thread.sleep(5);
    }
    store.put(2, eb(2), txs(2)); // identical closure, appended past the cut
    collector.join(30_000);
    assertEquals(20, store.size());
    assertHeld(store, 2);
    store.close();
    EbTxStore reopened = new EbTxStore(dir);
    assertEquals(20, reopened.size());
    assertHeld(reopened, 2);
    reopened.close();
  }
}
