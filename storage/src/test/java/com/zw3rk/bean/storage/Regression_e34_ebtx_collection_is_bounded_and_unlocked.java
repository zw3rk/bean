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
import org.junit.jupiter.api.BeforeEach;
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

  private static final String[] PROPERTIES = {
    EbTxStore.COMPACT_RATE_PROPERTY,
    EbTxStore.COMPACT_MIN_FREE_PROPERTY,
    EbTxStore.DRAIN_CHUNK_PROPERTY,
    EbTxStore.COMPACT_GARBAGE_RATIO_PROPERTY
  };

  private final String[] saved = new String[PROPERTIES.length];

  @BeforeEach
  void saveProperties() {
    for (int i = 0; i < PROPERTIES.length; i++) {
      saved[i] = System.getProperty(PROPERTIES[i]);
    }
  }

  /** Restore, not clear: the build sets the free-space floor to 0 for every other test. */
  @AfterEach
  void restoreProperties() {
    EbTxStore.usableSpaceForTest = null;
    for (int i = 0; i < PROPERTIES.length; i++) {
      if (saved[i] == null) {
        System.clearProperty(PROPERTIES[i]);
      } else {
        System.setProperty(PROPERTIES[i], saved[i]);
      }
    }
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
    assertFalse(Files.exists(dir.resolve(EbTxStore.DRAIN_FILE)), "no drain started either");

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

  private static long filesBytes(Path dir) throws java.io.IOException {
    long total = Files.size(dir.resolve(EbTxStore.DATA_FILE));
    Path drain = dir.resolve(EbTxStore.DRAIN_FILE);
    return Files.exists(drain) ? total + Files.size(drain) : total;
  }

  /**
   * (+) darwin-2's first collection: the survivors do not fit beside the file, so it drains in
   * place. Never more than one chunk of extra disk, no staging copy, the file shrinks, and every
   * survivor reads back — also after a reopen.
   */
  @Test
  void survivorsThatDoNotFitAreDrainedInPlace(@TempDir Path dir) throws Exception {
    EbTxStore store = populated(dir, 60);
    long before = filesBytes(dir);
    long chunk = 3 * RECORD_BYTES;
    System.setProperty(EbTxStore.COMPACT_MIN_FREE_PROPERTY, "1000000");
    System.setProperty(EbTxStore.DRAIN_CHUNK_PROPERTY, Long.toString(chunk));
    System.setProperty(EbTxStore.COMPACT_RATE_PROPERTY, "0");
    // 30 survivors ≈ 1.2 MB; 1.5 MB free leaves 0.3 MB < 1 MB headroom, but a chunk fits.
    long[] peak = {0};
    int[] probes = {0};
    boolean[] drainFileSeen = {false};
    EbTxStore.usableSpaceForTest =
        () -> {
          probes[0]++;
          try {
            peak[0] = Math.max(peak[0], filesBytes(dir));
          } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
          }
          drainFileSeen[0] |= Files.exists(dir.resolve(EbTxStore.DRAIN_FILE));
          return 1_500_000L;
        };

    assertEquals(25, store.pruneUncertifiedBelow(50), "odd slots below 50");

    // The drain path actually ran. A rewrite that never consults the disk guard (the pre-E34
    // code) leaves probes at 0, peak at 0 and no drain file ever existing, so the bounded-peak
    // check below would pass vacuously.
    // 1 guard check + 1 per chunk: 60 records of ~40 kB in 3-record chunks, from slot 49 down.
    assertTrue(probes[0] >= 10, "the disk guard was consulted per chunk, saw " + probes[0]);
    assertTrue(drainFileSeen[0], "a drain file existed while the drain ran");
    assertTrue(peak[0] >= before, "the probe measured the files");

    assertFalse(Files.exists(dir.resolve(EbTxStore.COMPACTING_FILE)), "no full staging copy");
    assertFalse(Files.exists(dir.resolve(EbTxStore.DRAIN_FILE)), "the drain finished");
    assertTrue(peak[0] <= before + chunk + RECORD_BYTES, "extra disk bounded by one chunk");
    assertTrue(filesBytes(dir) < before * 2 / 3, "the file shrinks");
    for (int s = 0; s < 60; s += 2) {
      assertHeld(store, s);
    }
    for (int s = 51; s < 60; s += 2) {
      assertHeld(store, s);
    }
    assertFalse(store.contains(49, eb(49)));
    store.put(70, eb(70), txs(70));
    store.close();

    EbTxStore reopened = new EbTxStore(dir);
    assertEquals(30 + 5 + 1, reopened.size());
    assertHeld(reopened, 70);
    assertHeld(reopened, 0);
    assertHeld(reopened, 59);
    reopened.close();
  }

  /**
   * (-) A drain that runs out of headroom pauses with both files live; puts keep landing, nothing
   * is lost across a crash, and the restarted (re-armed) store finishes the drain.
   */
  @Test
  void aPausedDrainSurvivesACrashAndFinishesAfterTheRestart(@TempDir Path dir) throws Exception {
    EbTxStore store = populated(dir, 60);
    System.setProperty(EbTxStore.COMPACT_MIN_FREE_PROPERTY, "1000000");
    // Four whole records per chunk (each record carries ~50 bytes of framing beyond its body).
    System.setProperty(EbTxStore.DRAIN_CHUNK_PROPERTY, Long.toString(4 * RECORD_BYTES + 1000));
    System.setProperty(EbTxStore.COMPACT_RATE_PROPERTY, "0");
    int[] calls = {0};
    // One check to start the drain, then five chunks (slots 40..59), then the headroom is gone.
    EbTxStore.usableSpaceForTest = () -> ++calls[0] <= 6 ? 1_500_000L : 1_000_000L;

    assertEquals(5, store.pruneUncertifiedBelow(50), "41..49 odd, then paused");
    assertTrue(Files.exists(dir.resolve(EbTxStore.DRAIN_FILE)), "both files live");
    store.put(70, eb(70), txs(70)); // lands in the drain file
    for (int s = 0; s < 60; s += 2) {
      assertHeld(store, s);
    }
    assertHeld(store, 70);
    assertHeld(store, 1); // not reached yet: still held
    // No close: the process dies here.

    EbTxStore reopened = new EbTxStore(dir);
    for (int s = 0; s < 60; s += 2) {
      assertHeld(reopened, s);
    }
    assertHeld(reopened, 70);
    assertHeld(reopened, 59);
    assertEquals(0, reopened.pruneUncertifiedBelow(50), "unarmed after the restart: no drain");
    EbTxStore.usableSpaceForTest = () -> 1_500_000L;
    for (int s = 0; s < 60; s += 2) {
      reopened.markCertified(s, eb(s));
    }
    reopened.markCertified(70, eb(70));
    reopened.markCertifiedSetComplete();
    reopened.pruneUncertifiedBelow(50);
    assertFalse(Files.exists(dir.resolve(EbTxStore.DRAIN_FILE)), "the resumed drain finished");
    assertEquals(30 + 5 + 1, reopened.size(), "evens, odd 51..59, 70");
    reopened.close();
    EbTxStore again = new EbTxStore(dir);
    assertEquals(30 + 5 + 1, again.size());
    assertHeld(again, 70);
    assertFalse(again.contains(1, eb(1)));
    again.close();
  }

  /** (-) Below the garbage ratio a tick rewrites nothing; past it, it collects. */
  @Test
  void aTickBelowTheGarbageRatioRewritesNothing(@TempDir Path dir) {
    EbTxStore store = new EbTxStore(dir);
    for (int s = 0; s < 40; s++) {
      store.put(s, eb(s), txs(s));
      if (s != 3) {
        store.markCertified(s, eb(s));
      }
    }
    store.markCertifiedSetComplete();
    System.setProperty(EbTxStore.COMPACT_GARBAGE_RATIO_PROPERTY, "0.10");
    long before = store.dataFileLength();
    assertEquals(0, store.pruneUncertifiedBelow(40), "1 of 40 records is 2.5 %: wait");
    assertEquals(before, store.dataFileLength());
    System.setProperty(EbTxStore.COMPACT_GARBAGE_RATIO_PROPERTY, "0.02");
    assertEquals(1, store.pruneUncertifiedBelow(40), "past the ratio: collected");
    store.close();
  }
}
