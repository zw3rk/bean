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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (CN30): a run's {@code .dat} value bytes carry a CRC32C (index format v3) that is
 * verified at open, so a single flipped bit in a persisted TxOut is detected instead of served.
 * Older v1 (no trailer) and v2 (records CRC only) runs must keep opening, unverified and counted.
 * Reference: ouroboros-consensus {@code Storage/LedgerDB/V2/InMemory.hs} (CRC over the persisted
 * bytes; mismatch is a ReadSnapshot error).
 */
final class Regression_cn30_utxo_run_value_bytes_are_crc32c_verified {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final int HEADER_BYTES = 16;

  private static byte[] txId(int n) {
    byte[] id = new byte[32];
    id[31] = (byte) n;
    id[30] = (byte) (n >> 8);
    return id;
  }

  private static byte[] value(int n) {
    return new byte[] {(byte) n, 9, 9, 9, 1, 2, 3};
  }

  private static List<UtxoRun.Entry> entries(int count) {
    List<UtxoRun.Entry> out = new ArrayList<>();
    for (int n = 0; n < count; n++) {
      out.add(UtxoRun.Entry.of(txId(n), 0, value(n)));
    }
    out.add(UtxoRun.Entry.tombstone(txId(900), 0));
    return out;
  }

  /** Rewrite a v3 index as the v1 (no trailer) or v2 (records CRC only) one older nodes wrote. */
  private static void downgrade(Path idx, int version) throws Exception {
    byte[] bytes = Files.readAllBytes(idx);
    ByteBuffer.wrap(bytes).putInt(4, version);
    // v3 trailer is records CRC (4) + data CRC (4): v2 keeps the first word, v1 has none.
    int cut = version == 1 ? 8 : 4;
    Files.write(idx, Arrays.copyOf(bytes, bytes.length - cut));
  }

  /** + A clean v3 run round-trips, through every builder, and reopens verified. */
  @Test
  void aFreshRunIsVersionThreeAndRoundTrips(@TempDir Path dir) throws Exception {
    try (UtxoRun built = UtxoRun.build(dir, "r", entries(6).iterator(), BPK)) {
      assertEquals(7, built.size());
    }
    assertEquals(3, ByteBuffer.wrap(Files.readAllBytes(dir.resolve("r.idx"))).getInt(4));
    long unverifiedBefore = UtxoRun.unverifiedDataRunsOpened();
    try (UtxoRun reopened = UtxoRun.open(dir, "r")) {
      for (int n = 0; n < 6; n++) {
        assertArrayEquals(value(n), ((UtxoLookup.Present) reopened.get(txId(n), 0)).value());
      }
    }
    assertEquals(unverifiedBefore, UtxoRun.unverifiedDataRunsOpened(), "v3 is verified");
  }

  /** - A single flipped bit in the .dat is rejected at open, for every byte position. */
  @Test
  void aSingleBitFlipInTheDataFileIsDetected(@TempDir Path dir) throws Exception {
    try (UtxoRun built = UtxoRun.build(dir, "r", entries(5).iterator(), BPK)) {
      assertEquals(6, built.size());
    }
    Path dat = dir.resolve("r.dat");
    byte[] original = Files.readAllBytes(dat);
    for (int i = 0; i < original.length; i++) {
      byte[] bad = original.clone();
      bad[i] ^= 0x01;
      Files.write(dat, bad);
      StorageException e = assertThrows(StorageException.class, () -> UtxoRun.open(dir, "r"));
      assertTrue(e.getMessage().contains("value-byte CRC32C"), e.getMessage());
    }
    Files.write(dat, original);
    try (UtxoRun ok = UtxoRun.open(dir, "r")) {
      assertEquals(6, ok.size());
    }
  }

  /** - A truncated or extended .dat is detected too. */
  @Test
  void aTruncatedOrExtendedDataFileIsDetected(@TempDir Path dir) throws Exception {
    try (UtxoRun built = UtxoRun.build(dir, "r", entries(4).iterator(), BPK)) {
      assertEquals(5, built.size());
    }
    Path dat = dir.resolve("r.dat");
    byte[] original = Files.readAllBytes(dat);
    Files.write(dat, Arrays.copyOf(original, original.length - 1));
    assertThrows(StorageException.class, () -> UtxoRun.open(dir, "r"));
    Files.write(dat, Arrays.copyOf(original, original.length + 1));
    assertThrows(StorageException.class, () -> UtxoRun.open(dir, "r"));
  }

  /** Regression: a v1 and a v2 run still open and read, unverified and counted. */
  @Test
  void legacyV1AndV2RunsStillOpenUnverified(@TempDir Path dir) throws Exception {
    for (int version : new int[] {1, 2}) {
      String name = "legacy-" + version;
      try (UtxoRun built = UtxoRun.build(dir, name, entries(5).iterator(), BPK)) {
        assertEquals(6, built.size());
      }
      downgrade(dir.resolve(name + ".idx"), version);
      // A flipped data byte is NOT detectable in a legacy run: that is the documented compromise.
      byte[] dat = Files.readAllBytes(dir.resolve(name + ".dat"));
      dat[dat.length - 1] ^= 0x01;
      Files.write(dir.resolve(name + ".dat"), dat);

      long before = UtxoRun.unverifiedDataRunsOpened();
      try (UtxoRun legacy = UtxoRun.open(dir, name)) {
        assertEquals(6, legacy.size());
        assertArrayEquals(value(2), ((UtxoLookup.Present) legacy.get(txId(2), 0)).value());
        assertInstanceOf(legacy.get(txId(900), 0));
      }
      assertEquals(before + 1, UtxoRun.unverifiedDataRunsOpened(), "v" + version + " is counted");
    }
  }

  private static void assertInstanceOf(UtxoLookup l) {
    assertTrue(l instanceof UtxoLookup.Tombstone);
  }

  /** Regression: v1, v2 and v3 runs coexist in one directory. */
  @Test
  void mixedVersionRunSetsOpenTogether(@TempDir Path dir) throws Exception {
    for (String name : List.of("a", "b", "c")) {
      try (UtxoRun built = UtxoRun.build(dir, name, entries(3).iterator(), BPK)) {
        assertEquals(4, built.size());
      }
    }
    downgrade(dir.resolve("a.idx"), 1);
    downgrade(dir.resolve("b.idx"), 2);
    try (UtxoRun a = UtxoRun.open(dir, "a");
        UtxoRun b = UtxoRun.open(dir, "b");
        UtxoRun c = UtxoRun.open(dir, "c")) {
      for (UtxoRun run : List.of(a, b, c)) {
        assertArrayEquals(value(1), ((UtxoLookup.Present) run.get(txId(1), 0)).value());
      }
    }
    // The v3 member still catches corruption while the legacy ones open.
    byte[] dat = Files.readAllBytes(dir.resolve("c.dat"));
    dat[0] ^= 0x10;
    Files.write(dir.resolve("c.dat"), dat);
    assertThrows(StorageException.class, () -> UtxoRun.open(dir, "c"));
    try (UtxoRun a = UtxoRun.open(dir, "a")) {
      assertEquals(4, a.size());
    }
  }

  /** The streaming builders (flush/compaction path) write v3 and verify as well. */
  @Test
  void streamingBuildersWriteVerifiedRuns(@TempDir Path dir) throws Exception {
    List<UtxoRun.Entry> sorted = new ArrayList<>();
    for (int n = 0; n < 5; n++) {
      sorted.add(UtxoRun.Entry.of(txId(n), 0, value(n)));
    }
    try (UtxoRun built = UtxoRun.buildSorted(dir, "s", sorted.iterator(), 5, BPK)) {
      assertEquals(5, built.size());
    }
    try (UtxoRun reopened = UtxoRun.open(dir, "s")) {
      assertEquals(5, reopened.size());
    }
    byte[] dat = Files.readAllBytes(dir.resolve("s.dat"));
    dat[HEADER_BYTES % dat.length] ^= 0x01;
    Files.write(dir.resolve("s.dat"), dat);
    assertThrows(StorageException.class, () -> UtxoRun.open(dir, "s"));
  }

  /** Regression: runs written by flush and compaction (LsmUtxoStore) reopen verified. */
  @Test
  void flushedAndCompactedRunsReopenVerified(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BPK, 2)) {
      for (int n = 0; n < 6; n++) {
        store.put(txId(n), 0, value(n), 5);
      }
      store.flush(5);
      for (int n = 6; n < 12; n++) {
        store.put(txId(n), 0, value(n), 6);
      }
      store.flush(6);
      assertTrue(store.compactOnce());
    }
    try (LsmUtxoStore reopened = LsmUtxoStore.open(dir, BPK, 2)) {
      for (int n = 0; n < 12; n++) {
        assertArrayEquals(value(n), reopened.get(txId(n), 0).orElseThrow());
      }
    }
  }
}
