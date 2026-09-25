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
 * Regression (S-LSM-RUNCRC): the LSM run index and the MANIFEST must carry a checksum.
 *
 * <p><b>The defect.</b> Neither file had one. {@code Manifest.write} used {@code writeAtomicRaw}
 * rather than the CRC32C {@code writeAtomic} that sits right beside it, and a run's {@code .idx}
 * had nothing but its 16-byte header. The only integrity guard was the ascending-order scan in
 * {@link UtxoRun}'s constructor — and that sees a key flip only when the flip happens to break the
 * ordering against a neighbour, which for sparse 40-byte keys means the low-order bytes are
 * unguarded; the per-record {@code offset} and {@code len} fields are not covered at all, so a
 * flipped offset silently returns some other UTxO's bytes. Every sibling store verifies content:
 * the snapshot base is SHA-256'd on every open, the volatile fragment sidecar likewise, {@code
 * EbTxStore} carries CRC-32, and the settled store now verifies block content on read.
 *
 * <p><b>What this covers and what it does not.</b> The index (keys, offsets, lengths) and the
 * manifest are checksummed; the {@code .dat} value bytes are <em>not</em>. Checksumming those would
 * mean reading the whole data file at open — the data file is mapped and read on demand precisely
 * so that it is not — and that is a separate decision with its own cost, exactly as the in-code note
 * at {@code UtxoRun#get} describes. A flipped byte inside a stored {@code TxOut} is still
 * undetected here.
 *
 * <p>Both formats are versioned, so a store written by the previous release still opens.
 */
final class Regression_s_lsm_runcrc_run_index_and_manifest_are_checksummed {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final int HEADER_BYTES = 16; // magic ‖ version ‖ count
  private static final int RECORD_BYTES = 52; // key(40) ‖ offset(8) ‖ len(4)

  private static byte[] txId(int n) {
    byte[] id = new byte[32];
    id[31] = (byte) n;
    id[30] = (byte) (n >> 8);
    return id;
  }

  private static byte[] value(int n) {
    return new byte[] {(byte) n, 9, 9, 9};
  }

  private static List<UtxoRun.Entry> entries(int count) {
    List<UtxoRun.Entry> out = new ArrayList<>();
    for (int n = 0; n < count; n++) {
      out.add(UtxoRun.Entry.of(txId(n), 0, value(n)));
    }
    return out;
  }

  private static void flipByteAt(Path file, long offset) throws Exception {
    byte[] bytes = Files.readAllBytes(file);
    bytes[(int) offset] ^= 0x40;
    Files.write(file, bytes);
  }

  /** Rewrite a version-2 file as the version-1 one the previous release wrote. */
  private static void downgradeToVersionOne(Path file, int trailerBytes) throws Exception {
    byte[] bytes = Files.readAllBytes(file);
    ByteBuffer.wrap(bytes).putInt(4, 1); // version field
    Files.write(file, Arrays.copyOf(bytes, bytes.length - trailerBytes));
  }

  /**
   * A flip in a record's OFFSET field — invisible to the ascending-order scan, and the one that
   * silently returns another entry's bytes.
   */
  @Test
  void aFlippedByteInARunIndexIsRejectedOnOpen(@TempDir Path dir) throws Exception {
    try (UtxoRun built = UtxoRun.build(dir, "run-a", entries(8).iterator(), BPK)) {
      assertEquals(8, built.size());
    }
    Path idx = dir.resolve("run-a.idx");
    // Record 4's offset field: past the header, past four records, past the 40-byte key.
    flipByteAt(idx, HEADER_BYTES + 4L * RECORD_BYTES + 40 + 7);

    StorageException rejected =
        assertThrows(StorageException.class, () -> UtxoRun.open(dir, "run-a"));
    assertTrue(
        rejected.getMessage().contains("checksum"),
        "the run index must fail its checksum, was: " + rejected.getMessage());
  }

  /** And a flip in a key's low-order bytes, which the ordering scan can miss. */
  @Test
  void aFlippedKeyByteThatKeepsTheOrderingIsAlsoRejected(@TempDir Path dir) throws Exception {
    try (UtxoRun built = UtxoRun.build(dir, "run-b", entries(8).iterator(), BPK)) {
      assertEquals(8, built.size());
    }
    // The ix half of record 2's key (bytes 32..39): flipping it cannot reorder 40-byte keys whose
    // txIds already differ, so the ascending scan passes and only a checksum catches it.
    flipByteAt(dir.resolve("run-b.idx"), HEADER_BYTES + 2L * RECORD_BYTES + 36);
    assertThrows(StorageException.class, () -> UtxoRun.open(dir, "run-b"));
  }

  /** A run written by the previous release (no trailer, version 1) still opens and reads. */
  @Test
  void aLegacyVersionOneRunStillOpens(@TempDir Path dir) throws Exception {
    try (UtxoRun built = UtxoRun.build(dir, "run-c", entries(5).iterator(), BPK)) {
      assertEquals(5, built.size());
    }
    downgradeToVersionOne(dir.resolve("run-c.idx"), 4);

    try (UtxoRun legacy = UtxoRun.open(dir, "run-c")) {
      assertEquals(5, legacy.size(), "a version-1 run index is still readable");
      assertArrayEquals(value(3), ((UtxoLookup.Present) legacy.get(txId(3), 0)).value());
    }
  }

  /** A flipped MANIFEST byte is rejected rather than driving the store off the wrong run set. */
  @Test
  void aFlippedByteInTheManifestIsRejectedOnOpen(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BPK)) {
      store.put(txId(1), 0, value(1), 5);
      store.flush(5);
    }
    // highestFlushedSlot, at offset 12 — otherwise entirely undetectable.
    flipByteAt(dir.resolve("MANIFEST"), 19);

    StorageException rejected =
        assertThrows(StorageException.class, () -> LsmUtxoStore.open(dir, BPK));
    assertTrue(
        rejected.getMessage().contains("checksum"),
        "the manifest must fail its checksum, was: " + rejected.getMessage());
  }

  /** A MANIFEST written by the previous release still opens. */
  @Test
  void aLegacyVersionOneManifestStillOpens(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BPK)) {
      store.put(txId(1), 0, value(1), 5);
      store.flush(5);
    }
    downgradeToVersionOne(dir.resolve("MANIFEST"), 4);

    try (LsmUtxoStore legacy = LsmUtxoStore.open(dir, BPK)) {
      assertEquals(1, legacy.runCount(), "a version-1 manifest is still readable");
      assertArrayEquals(value(1), legacy.get(txId(1), 0).orElseThrow());
    }
  }

  /** A clean store round-trips through both new formats, including after a compaction. */
  @Test
  void aChecksummedStoreRoundTrips(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BPK, 2)) {
      for (int n = 0; n < 6; n++) {
        store.put(txId(n), 0, value(n), 5);
      }
      store.flush(5);
      for (int n = 6; n < 12; n++) {
        store.put(txId(n), 0, value(n), 6);
      }
      store.flush(6);
      assertTrue(store.compactOnce(), "the compacted run is written through the streaming builder");
    }
    try (LsmUtxoStore reopened = LsmUtxoStore.open(dir, BPK, 2)) {
      assertEquals(1, reopened.runCount());
      for (int n = 0; n < 12; n++) {
        assertArrayEquals(value(n), reopened.get(txId(n), 0).orElseThrow(), "key " + n);
      }
    }
  }
}
