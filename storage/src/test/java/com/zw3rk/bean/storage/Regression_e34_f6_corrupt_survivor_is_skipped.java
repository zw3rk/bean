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

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * E34 review F6: {@code copyRecord} refused a survivor whose CRC did not match, so the drain threw
 * at that chunk on every tick and the store stayed in drain mode for good. A corrupt survivor
 * already reads as "not held" (the caller re-acquires the closure), so the rewrite or drain now
 * skips it with a WARNING, drops its index entry, counts it, and carries on.
 */
final class Regression_e34_f6_corrupt_survivor_is_skipped {

  private static final int RECORD_BYTES = 40_000;
  private static final int COUNT = 60;

  private String savedMinFree;
  private String savedChunk;
  private String savedRate;

  @BeforeEach
  void save() {
    savedMinFree = System.getProperty(EbTxStore.COMPACT_MIN_FREE_PROPERTY);
    savedChunk = System.getProperty(EbTxStore.DRAIN_CHUNK_PROPERTY);
    savedRate = System.getProperty(EbTxStore.COMPACT_RATE_PROPERTY);
  }

  @AfterEach
  void restore() {
    EbTxStore.usableSpaceForTest = null;
    put(EbTxStore.COMPACT_MIN_FREE_PROPERTY, savedMinFree);
    put(EbTxStore.DRAIN_CHUNK_PROPERTY, savedChunk);
    put(EbTxStore.COMPACT_RATE_PROPERTY, savedRate);
  }

  private static void put(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  private static byte[] eb(int n) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) 0x36);
    h[31] = (byte) n;
    return h;
  }

  private static List<byte[]> txs(int n) {
    byte[] body = new byte[RECORD_BYTES];
    Arrays.fill(body, (byte) (n + 1));
    return List.of(body);
  }

  /** Slots 0..59, one EB each, every even slot certified; armed. */
  private static EbTxStore populated(Path dir) {
    EbTxStore store = new EbTxStore(dir);
    for (int s = 0; s < COUNT; s++) {
      store.put(s, eb(s), txs(s));
      if (s % 2 == 0) {
        store.markCertified(s, eb(s));
      }
    }
    store.markCertifiedSetComplete();
    return store;
  }

  /** Flip one byte inside the body of the {@code n}-th record (all records are the same size). */
  private static void corrupt(Path dir, EbTxStore store, int n) throws IOException {
    long recordLen = store.dataFileLength() / COUNT;
    try (RandomAccessFile f =
        new RandomAccessFile(dir.resolve(EbTxStore.DATA_FILE).toFile(), "rw")) {
      long at = n * recordLen + recordLen / 2;
      f.seek(at);
      int b = f.read();
      f.seek(at);
      f.write(b ^ 0xFF);
    }
  }

  /** Force the drain path: survivors do not fit beside the file, but a chunk does. */
  private static int[] forceDrain() {
    System.setProperty(EbTxStore.COMPACT_MIN_FREE_PROPERTY, "1000000");
    System.setProperty(EbTxStore.DRAIN_CHUNK_PROPERTY, Long.toString(3L * RECORD_BYTES));
    System.setProperty(EbTxStore.COMPACT_RATE_PROPERTY, "0");
    int[] calls = {0};
    EbTxStore.usableSpaceForTest =
        () -> {
          calls[0]++;
          return 1_500_000L;
        };
    return calls;
  }

  private static void assertEvensIntactExcept(EbTxStore store, int bad) {
    for (int s = 0; s < 50; s += 2) {
      if (s == bad) {
        continue;
      }
      assertArrayEquals(
          txs(s).get(0), store.get(s, eb(s)).orElseThrow().get(0), "certified slot " + s);
    }
  }

  /** (+) One corrupt certified survivor does not stall the drain; everything else is kept. */
  @Test
  void aCorruptSurvivorIsSkippedAndTheDrainFinishes(@TempDir Path dir) throws Exception {
    EbTxStore store = populated(dir);
    corrupt(dir, store, 20); // certified; in an early chunk, so the drain reaches it mid-way
    assertTrue(store.get(20, eb(20)).isEmpty(), "a corrupt record already reads as not held");
    int[] calls = forceDrain();

    assertEquals(25, store.pruneUncertifiedBelow(50), "odd slots below 50 dropped");

    assertTrue(calls[0] > 1, "the drain path ran");
    assertFalse(Files.exists(dir.resolve(EbTxStore.DRAIN_FILE)), "the drain finished");
    assertEquals(1, store.corruptRecordsSkipped());
    assertTrue(store.get(20, eb(20)).isEmpty(), "the corrupt record reads empty");
    assertFalse(store.contains(20, eb(20)), "and its index entry is gone");
    assertEvensIntactExcept(store, 20);
    for (int s = 50; s < COUNT; s++) {
      assertArrayEquals(txs(s).get(0), store.get(s, eb(s)).orElseThrow().get(0), "slot " + s);
    }
    assertEquals(30 - 1 + 5, store.size(), "evens less the corrupt one, plus odd 51..59");
    store.close();

    EbTxStore reopened = new EbTxStore(dir);
    assertEquals(30 - 1 + 5, reopened.size(), "the survivors reopen clean");
    assertEvensIntactExcept(reopened, 20);
    assertEquals(0, reopened.corruptRecordsSkipped());
    reopened.close();
  }

  /** (+) The same rule in the non-drain rewrite (ample space: bulk copy and publish). */
  @Test
  void aCorruptSurvivorIsSkippedByThePlainRewrite(@TempDir Path dir) throws Exception {
    EbTxStore store = populated(dir);
    corrupt(dir, store, 20);
    System.setProperty(EbTxStore.COMPACT_MIN_FREE_PROPERTY, "0");
    System.setProperty(EbTxStore.COMPACT_RATE_PROPERTY, "0");

    assertEquals(25, store.pruneUncertifiedBelow(50));

    assertFalse(Files.exists(dir.resolve(EbTxStore.DRAIN_FILE)), "no drain");
    assertEquals(1, store.corruptRecordsSkipped(), "counted once, not once per phase");
    assertTrue(store.get(20, eb(20)).isEmpty());
    assertFalse(store.contains(20, eb(20)));
    assertEvensIntactExcept(store, 20);
    store.close();

    EbTxStore reopened = new EbTxStore(dir);
    assertEquals(30 - 1 + 5, reopened.size());
    assertEvensIntactExcept(reopened, 20);
    reopened.close();
  }

  /** (-) Control: with no corruption nothing is skipped, on both paths. */
  @Test
  void withoutCorruptionNothingIsSkipped(@TempDir Path dir) {
    EbTxStore store = populated(dir);
    forceDrain();
    assertEquals(25, store.pruneUncertifiedBelow(50));
    assertFalse(Files.exists(dir.resolve(EbTxStore.DRAIN_FILE)));
    assertEquals(0, store.corruptRecordsSkipped());
    assertEvensIntactExcept(store, -1);
    assertEquals(30 + 5, store.size());
    store.close();
  }
}
