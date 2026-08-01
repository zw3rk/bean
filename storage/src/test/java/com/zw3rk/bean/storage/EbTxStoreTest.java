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

  /** Distinct EB hashes — the store's key is (announce slot, EB hash), never the slot alone (P1). */
  private static final byte[] EB_A = filled(32, 0xE1);
  private static final byte[] EB_B = filled(32, 0xE2);

  @Test
  void writeReopenReadsBackByteIdentical(@TempDir Path dir) {
    Path store = dir.resolve("eb-txs");
    byte[] a = filled(40, 0xAB);
    byte[] b = filled(7, 0xCD);
    byte[] c = filled(120, 0x01);
    // Run 1: persist EB tx bodies at two slots, then close (simulating a live node folding EBs).
    try (EbTxStore w = new EbTxStore(store)) {
      w.put(100L, EB_A, List.of(a, b));
      w.put(250L, EB_B, List.of(c));
      assertEquals(2L, w.size(), "two distinct slots stored");
      assertTrue(w.contains(100L, EB_A));
      assertTrue(w.contains(250L, EB_B));
      assertFalse(w.contains(999L, EB_A));
      assertFalse(w.contains(100L, EB_B), "the right slot with the wrong EB hash is absent");
    }
    // Run 2: reopen from disk (a restart) and read the bodies back byte-for-byte, in order.
    try (EbTxStore r = new EbTxStore(store)) {
      assertEquals(2L, r.size(), "the reopened store recovers both slots");
      Optional<List<byte[]>> s100 = r.get(100L, EB_A);
      assertTrue(s100.isPresent(), "slot 100 recovered");
      assertEquals(2, s100.get().size());
      assertArrayEquals(a, s100.get().get(0), "first body byte-identical after reopen");
      assertArrayEquals(b, s100.get().get(1), "second body byte-identical after reopen");
      Optional<List<byte[]>> s250 = r.get(250L, EB_B);
      assertTrue(s250.isPresent());
      assertArrayEquals(c, s250.get().get(0));
      assertTrue(r.get(999L, EB_A).isEmpty(), "an unknown slot yields empty");
      assertTrue(r.get(100L, EB_B).isEmpty(), "an unknown EB hash at a known slot yields empty");
    }
  }

  @Test
  void putIsDefensiveOnInputAndOutput(@TempDir Path dir) {
    Path store = dir.resolve("eb-txs");
    byte[] mutableInput = filled(16, 0x11);
    try (EbTxStore w = new EbTxStore(store)) {
      w.put(5L, EB_A, List.of(mutableInput));
      Arrays.fill(mutableInput, (byte) 0x99); // mutate the caller's array AFTER put
      List<byte[]> got = w.get(5L, EB_A).orElseThrow();
      assertArrayEquals(
          filled(16, 0x11), got.get(0), "stored bytes are a defensive copy of the input");
      Arrays.fill(got.get(0), (byte) 0x77); // mutate the returned array
      assertArrayEquals(
          filled(16, 0x11),
          w.get(5L, EB_A).orElseThrow().get(0),
          "mutating a returned body does not corrupt the store (each get reads fresh from disk)");
    }
  }

  @Test
  void overwriteKeepsTheLatestRecordForASlot(@TempDir Path dir) {
    Path store = dir.resolve("eb-txs");
    try (EbTxStore w = new EbTxStore(store)) {
      w.put(42L, EB_A, List.of(filled(8, 0x01)));
      w.put(42L, EB_A, List.of(filled(8, 0x02), filled(8, 0x03))); // same EB, new content
      assertEquals(1L, w.size(), "the record count does not grow on overwrite");
      List<byte[]> got = w.get(42L, EB_A).orElseThrow();
      assertEquals(2, got.size(), "the latest record wins");
      assertArrayEquals(filled(8, 0x02), got.get(0));
    }
    // The latest record must also win after a reopen (scan resolves last-write-wins per slot).
    try (EbTxStore r = new EbTxStore(store)) {
      assertEquals(1L, r.size());
      assertEquals(2, r.get(42L, EB_A).orElseThrow().size(), "reopen resolves the latest record");
    }
  }

  @Test
  void emptyTxListIsStorableAndReadableAsEmpty(@TempDir Path dir) {
    Path store = dir.resolve("eb-txs");
    try (EbTxStore w = new EbTxStore(store)) {
      w.put(3L, EB_A, List.of()); // an anchored EB with no txs — still a valid record
      assertTrue(w.contains(3L, EB_A));
      assertTrue(w.get(3L, EB_A).orElseThrow().isEmpty());
    }
    try (EbTxStore r = new EbTxStore(store)) {
      assertTrue(r.get(3L, EB_A).isPresent(), "the empty record is recovered");
      assertTrue(r.get(3L, EB_A).orElseThrow().isEmpty());
    }
  }

  @Test
  void tornTailIsDroppedAndEarlierRecordsSurvive(@TempDir Path dir) throws Exception {
    // NEGATIVE: a crash mid-append leaves a partially-written trailing record. The reopen must drop
    // the torn tail (scan stops at the last complete record) and still recover the good prefix.
    Path store = dir.resolve("eb-txs");
    long goodLen;
    try (EbTxStore w = new EbTxStore(store)) {
      w.put(1L, EB_A, List.of(filled(32, 0x10)));
      goodLen = w.dataFileLength(); // the durable, complete length after the first record
      w.put(2L, EB_B, List.of(filled(32, 0x20)));
    }
    // Corrupt the tail: truncate the file mid-second-record (keep only the first record + a few
    // bytes of the second), simulating a torn write.
    Path data = store.resolve(EbTxStore.DATA_FILE);
    try (FileChannel ch = FileChannel.open(data, StandardOpenOption.WRITE)) {
      ch.truncate(goodLen + 5); // 5 stray bytes of a half-written second record
    }
    try (EbTxStore r = new EbTxStore(store)) {
      assertEquals(1L, r.size(), "only the complete first record survives the torn tail");
      assertTrue(r.get(1L, EB_A).isPresent());
      assertArrayEquals(filled(32, 0x10), r.get(1L, EB_A).orElseThrow().get(0));
      assertTrue(r.get(2L, EB_B).isEmpty(), "the half-written second record is dropped");
      // The torn tail is truncated away on open, so a subsequent append lands cleanly and reopens.
      r.put(3L, EB_A, List.of(filled(16, 0x30)));
    }
    try (EbTxStore r2 = new EbTxStore(store)) {
      assertEquals(2L, r2.size(), "slot 1 (survivor) + slot 3 (clean re-append) after recovery");
      assertArrayEquals(filled(16, 0x30), r2.get(3L, EB_A).orElseThrow().get(0));
    }
    // Sanity: the on-disk file is the store's directory layout.
    assertTrue(Files.exists(data));
  }

  @Test
  void twoEbsAnnouncedAtOneSlotStayIndependentlyResolvable(@TempDir Path dir) {
    // P1 (lode/plan/leios-fork-recovery.md): the announce slot is NOT an identity — a slot battle,
    // an equivocating announcer or two announcing RBs on competing branches all put two distinct
    // EBs at one slot. A slot-keyed store resolved last-write-wins, so a CertRB could be served
    // the wrong EB's transactions (the fork factory of lode/research/leios/eb-park-cascade.md).
    Path store = dir.resolve("eb-txs");
    byte[] onlyInA = filled(24, 0x0A);
    byte[] onlyInB = filled(24, 0x0B);
    try (EbTxStore w = new EbTxStore(store)) {
      w.put(777L, EB_A, List.of(onlyInA));
      w.put(777L, EB_B, List.of(onlyInB));
      assertEquals(2L, w.size(), "two EBs at one slot are two records");
    }
    try (EbTxStore r = new EbTxStore(store)) {
      assertEquals(2L, r.size(), "both survive the reopen scan");
      assertArrayEquals(onlyInA, r.get(777L, EB_A).orElseThrow().get(0));
      assertArrayEquals(onlyInB, r.get(777L, EB_B).orElseThrow().get(0));
      assertTrue(
          r.get(777L, filled(32, 0xEE)).isEmpty(),
          "a third EB hash at that slot resolves to NEITHER closure");
    }
  }

  @Test
  void legacySlotOnlyRecordsAreReadableOnlyThroughTheLoudFallback(@TempDir Path dir)
      throws Exception {
    // A store written by a pre-P1 bean holds v1 ("EBTX") slot-only records. An in-place upgrade
    // must NOT throw that history away (RCA #189: losing EB-carried delegations costs a
    // from-genesis producer ~45% of its forging capacity) — but it must also never masquerade as a
    // hash-bound resolution. v1 records are reachable ONLY via getLegacyBySlot.
    Path store = dir.resolve("eb-txs");
    Files.createDirectories(store);
    byte[] body = filled(12, 0x5A);
    Files.write(store.resolve(EbTxStore.DATA_FILE), legacyV1Record(88L, body));

    try (EbTxStore r = new EbTxStore(store)) {
      assertEquals(1L, r.size(), "the legacy record is indexed, not discarded");
      assertTrue(r.get(88L, EB_A).isEmpty(), "a legacy record never answers a hash-keyed lookup");
      assertArrayEquals(body, r.getLegacyBySlot(88L).orElseThrow().get(0));
      assertTrue(r.getLegacyBySlot(99L).isEmpty());
      // A v2 record appended after the legacy tail is independent and hash-resolvable.
      r.put(88L, EB_A, List.of(filled(12, 0x6B)));
      assertArrayEquals(filled(12, 0x6B), r.get(88L, EB_A).orElseThrow().get(0));
      assertArrayEquals(body, r.getLegacyBySlot(88L).orElseThrow().get(0));
    }
  }

  /** A verbatim v1 ({@code "EBTX"}) record: MAGIC, slot, txCount, (len, bytes)*, crc32. */
  private static byte[] legacyV1Record(long slot, byte[]... bodies) {
    int bodyLen = 4;
    for (byte[] b : bodies) {
      bodyLen += 4 + b.length;
    }
    java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(4 + 8 + bodyLen + 4);
    buf.putInt(0x45425458); // "EBTX"
    int crcStart = buf.position();
    buf.putLong(slot);
    buf.putInt(bodies.length);
    for (byte[] b : bodies) {
      buf.putInt(b.length);
      buf.put(b);
    }
    java.util.zip.CRC32 crc = new java.util.zip.CRC32();
    crc.update(buf.array(), crcStart, buf.position() - crcStart);
    buf.putInt((int) crc.getValue());
    return buf.array();
  }
}
