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

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link EbTxStore}: the durable, keyed-by-slot Endorser-Block transaction-body sidecar (#193). The
 * from-genesis boot re-fold reads it to fold EB-carried delegation / pool / stake certs that live
 * only in an Endorser Block (never a ranking block) — so they survive a restart instead of being
 * silently dropped (the RCA #189 defect). These tests pin the round-trip, reopen, defensive-copy,
 * overwrite, and torn-tail-recovery behaviours the boot path relies on.
 */
final class EbTxStoreTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void writeReopenReadsBackByteIdentical(@TempDir Path dir) {
    Path store = dir.resolve("eb-txs");
    byte[] a = filled(40, 0xAB);
    byte[] b = filled(7, 0xCD);
    byte[] c = filled(120, 0x01);
    // Run 1: persist EB tx bodies at two slots, then close (simulating a live node folding EBs).
    try (EbTxStore w = new EbTxStore(store)) {
      w.put(100L, List.of(a, b));
      w.put(250L, List.of(c));
      assertEquals(2L, w.size(), "two distinct slots stored");
      assertTrue(w.contains(100L));
      assertTrue(w.contains(250L));
      assertFalse(w.contains(999L));
    }
    // Run 2: reopen from disk (a restart) and read the bodies back byte-for-byte, in order.
    try (EbTxStore r = new EbTxStore(store)) {
      assertEquals(2L, r.size(), "the reopened store recovers both slots");
      Optional<List<byte[]>> s100 = r.get(100L);
      assertTrue(s100.isPresent(), "slot 100 recovered");
      assertEquals(2, s100.get().size());
      assertArrayEquals(a, s100.get().get(0), "first body byte-identical after reopen");
      assertArrayEquals(b, s100.get().get(1), "second body byte-identical after reopen");
      Optional<List<byte[]>> s250 = r.get(250L);
      assertTrue(s250.isPresent());
      assertArrayEquals(c, s250.get().get(0));
      assertTrue(r.get(999L).isEmpty(), "an unknown slot yields empty");
    }
  }

  @Test
  void putIsDefensiveOnInputAndOutput(@TempDir Path dir) {
    Path store = dir.resolve("eb-txs");
    byte[] mutableInput = filled(16, 0x11);
    try (EbTxStore w = new EbTxStore(store)) {
      w.put(5L, List.of(mutableInput));
      Arrays.fill(mutableInput, (byte) 0x99); // mutate the caller's array AFTER put
      List<byte[]> got = w.get(5L).orElseThrow();
      assertArrayEquals(
          filled(16, 0x11), got.get(0), "stored bytes are a defensive copy of the input");
      Arrays.fill(got.get(0), (byte) 0x77); // mutate the returned array
      assertArrayEquals(
          filled(16, 0x11),
          w.get(5L).orElseThrow().get(0),
          "mutating a returned body does not corrupt the store (each get reads fresh from disk)");
    }
  }

  @Test
  void overwriteKeepsTheLatestRecordForASlot(@TempDir Path dir) {
    Path store = dir.resolve("eb-txs");
    try (EbTxStore w = new EbTxStore(store)) {
      w.put(42L, List.of(filled(8, 0x01)));
      w.put(42L, List.of(filled(8, 0x02), filled(8, 0x03))); // same slot, new content
      assertEquals(1L, w.size(), "the slot count does not grow on overwrite");
      List<byte[]> got = w.get(42L).orElseThrow();
      assertEquals(2, got.size(), "the latest record wins");
      assertArrayEquals(filled(8, 0x02), got.get(0));
    }
    // The latest record must also win after a reopen (scan resolves last-write-wins per slot).
    try (EbTxStore r = new EbTxStore(store)) {
      assertEquals(1L, r.size());
      assertEquals(2, r.get(42L).orElseThrow().size(), "reopen resolves the latest record");
    }
  }

  @Test
  void emptyTxListIsStorableAndReadableAsEmpty(@TempDir Path dir) {
    Path store = dir.resolve("eb-txs");
    try (EbTxStore w = new EbTxStore(store)) {
      w.put(3L, List.of()); // an anchored EB with no txs — still a valid record
      assertTrue(w.contains(3L));
      assertTrue(w.get(3L).orElseThrow().isEmpty());
    }
    try (EbTxStore r = new EbTxStore(store)) {
      assertTrue(r.get(3L).isPresent(), "the empty record is recovered");
      assertTrue(r.get(3L).orElseThrow().isEmpty());
    }
  }

  @Test
  void tornTailIsDroppedAndEarlierRecordsSurvive(@TempDir Path dir) throws Exception {
    // NEGATIVE: a crash mid-append leaves a partially-written trailing record. The reopen must drop
    // the torn tail (scan stops at the last complete record) and still recover the good prefix.
    Path store = dir.resolve("eb-txs");
    long goodLen;
    try (EbTxStore w = new EbTxStore(store)) {
      w.put(1L, List.of(filled(32, 0x10)));
      goodLen = w.dataFileLength(); // the durable, complete length after the first record
      w.put(2L, List.of(filled(32, 0x20)));
    }
    // Corrupt the tail: truncate the file mid-second-record (keep only the first record + a few
    // bytes of the second), simulating a torn write.
    Path data = store.resolve(EbTxStore.DATA_FILE);
    try (FileChannel ch = FileChannel.open(data, StandardOpenOption.WRITE)) {
      ch.truncate(goodLen + 5); // 5 stray bytes of a half-written second record
    }
    try (EbTxStore r = new EbTxStore(store)) {
      assertEquals(1L, r.size(), "only the complete first record survives the torn tail");
      assertTrue(r.get(1L).isPresent());
      assertArrayEquals(filled(32, 0x10), r.get(1L).orElseThrow().get(0));
      assertTrue(r.get(2L).isEmpty(), "the half-written second record is dropped");
      // The torn tail is truncated away on open, so a subsequent append lands cleanly and reopens.
      r.put(3L, List.of(filled(16, 0x30)));
    }
    try (EbTxStore r2 = new EbTxStore(store)) {
      assertEquals(2L, r2.size(), "slot 1 (survivor) + slot 3 (clean re-append) after recovery");
      assertArrayEquals(filled(16, 0x30), r2.get(3L).orElseThrow().get(0));
    }
    // Sanity: the on-disk file is the store's directory layout.
    assertTrue(Files.exists(data));
  }
}
