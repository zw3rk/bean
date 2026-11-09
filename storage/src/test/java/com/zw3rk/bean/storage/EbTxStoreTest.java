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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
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

  /**
   * Distinct EB hashes — the store's key is (announce slot, EB hash), never the slot alone (P1).
   */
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
  void putIfAbsentAppendsOncePerPoint(@TempDir Path dir) {
    try (EbTxStore w = new EbTxStore(dir.resolve("eb-txs"))) {
      long before = w.dataFileLength();
      assertTrue(w.putIfAbsent(7L, EB_A, List.of(filled(8, 1))), "first deposit appends");
      long afterFirst = w.dataFileLength();
      assertTrue(afterFirst > before);
      assertFalse(w.putIfAbsent(7L, EB_A, List.of(filled(8, 1))), "same point is a no-op");
      assertEquals(afterFirst, w.dataFileLength(), "no second record on disk");
      assertTrue(w.putIfAbsent(7L, EB_B, List.of(filled(8, 2))), "another EB at the slot appends");
      assertEquals(2L, w.size());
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

  // ---- retention (pruneBelow) -------------------------------------------------------------------
  // Without a retention API the data file and its in-memory (slot, ebHash) → offset index grew
  // monotonically for the process lifetime: a long-running Leios node's disk and heap climbed
  // forever with nothing aligning them to ImmutableDb.pruneBelow / RetentionPolicy. These pin the
  // horizon boundary (strictly-below goes, at-the-horizon stays), that the disk is actually
  // reclaimed, and that the rewritten file is still a valid scannable store after a restart.

  @Test
  void pruneBelowDropsRecordsStrictlyBelowTheHorizonAndKeepsTheBoundary(@TempDir Path dir) {
    Path store = dir.resolve("eb-txs");
    byte[] atNinetyNine = filled(16, 0x11);
    byte[] atHundred = filled(24, 0x22);
    byte[] atHundredOne = filled(32, 0x33);
    try (EbTxStore w = new EbTxStore(store)) {
      w.put(99L, EB_A, List.of(atNinetyNine));
      w.put(100L, EB_A, List.of(atHundred));
      w.put(101L, EB_B, List.of(atHundredOne));
      long before = w.dataFileLength();

      assertEquals(1L, w.pruneBelow(100L), "only slot 99 is strictly below the horizon");

      assertEquals(2L, w.size(), "the index drops exactly the pruned record");
      assertFalse(w.contains(99L, EB_A), "the pruned record is gone from the index");
      assertTrue(w.get(99L, EB_A).isEmpty(), "the pruned record is unreadable");
      assertTrue(w.contains(100L, EB_A), "a record AT the horizon is retained");
      assertArrayEquals(atHundred, w.get(100L, EB_A).orElseThrow().get(0));
      assertArrayEquals(atHundredOne, w.get(101L, EB_B).orElseThrow().get(0));
      assertTrue(w.dataFileLength() < before, "the disk is actually reclaimed, not just the index");
    }
  }

  @Test
  void aPrunedStoreReopensWithOnlyTheSurvivorsAndKeepsAppending(@TempDir Path dir) {
    Path store = dir.resolve("eb-txs");
    byte[] keep = filled(48, 0x44);
    try (EbTxStore w = new EbTxStore(store)) {
      w.put(10L, EB_A, List.of(filled(8, 0x01)));
      w.put(20L, EB_A, List.of(filled(8, 0x02)));
      w.put(30L, EB_B, List.of(keep));
      assertEquals(2L, w.pruneBelow(30L), "slots 10 and 20 retire together");
      w.put(40L, EB_A, List.of(filled(8, 0x05))); // the append cursor follows the rewritten file
    }
    assertFalse(
        Files.exists(store.resolve(EbTxStore.COMPACTING_FILE)),
        "the prune's staging file is consumed by its atomic publish");
    try (EbTxStore r = new EbTxStore(store)) {
      assertEquals(2L, r.size(), "the rewritten file scans back to exactly the survivors");
      assertTrue(r.get(10L, EB_A).isEmpty());
      assertTrue(r.get(20L, EB_A).isEmpty());
      assertArrayEquals(keep, r.get(30L, EB_B).orElseThrow().get(0), "survivor byte-identical");
      assertArrayEquals(
          filled(8, 0x05), r.get(40L, EB_A).orElseThrow().get(0), "post-prune append");
    }
  }

  /**
   * T102 (S3-R7-C3) — a post-rename directory-force / reopen failure must leave the store
   * self-healing, not silently writing to the unlinked pre-prune inode: the prune throws {@link
   * StorageException}, the in-memory index already matches the published compacted file, and the
   * closed channel triggers {@code reopenAfterClose} on the next {@code put}, which lands on the
   * live {@code eb-txs.dat} and survives a store reopen.
   */
  @Test
  void aPostRenamePublishFailureStillHealsOntoTheLiveFile(@TempDir Path dir) {
    Path store = dir.resolve("eb-txs");
    byte[] keep = filled(48, 0x44);
    EbTxStore.postRenameFailureForTest =
        new java.io.UncheckedIOException(new IOException("injected post-rename failure"));
    try (EbTxStore w = new EbTxStore(store)) {
      w.put(10L, EB_A, List.of(filled(8, 0x01)));
      w.put(20L, EB_A, List.of(filled(8, 0x02)));
      w.put(30L, EB_B, List.of(keep));
      try {
        assertThrows(
            StorageException.class,
            () -> w.pruneBelow(30L),
            "a post-rename publish failure must fail the prune loudly");
      } finally {
        EbTxStore.postRenameFailureForTest = null;
      }
      // The published compacted file holds the survivor at its post-compaction offset, and the
      // closed channel forces the next put through reopenAfterClose onto the live file.
      assertArrayEquals(keep, w.get(30L, EB_B).orElseThrow().get(0), "survivor still readable");
      w.put(40L, EB_A, List.of(filled(8, 0x05)));
      assertArrayEquals(
          filled(8, 0x05), w.get(40L, EB_A).orElseThrow().get(0), "post-failure append readable");
    }
    try (EbTxStore r = new EbTxStore(store)) {
      assertEquals(2L, r.size(), "the live file holds the survivor plus the healed append");
      assertTrue(r.get(10L, EB_A).isEmpty());
      assertTrue(r.get(20L, EB_A).isEmpty());
      assertArrayEquals(keep, r.get(30L, EB_B).orElseThrow().get(0), "survivor byte-identical");
      assertArrayEquals(
          filled(8, 0x05), r.get(40L, EB_A).orElseThrow().get(0), "healed append byte-identical");
    }
  }

  @Test
  void aPruneWithNothingBelowTheHorizonIsANoOp(@TempDir Path dir) {
    Path store = dir.resolve("eb-txs");
    try (EbTxStore w = new EbTxStore(store)) {
      w.put(500L, EB_A, List.of(filled(16, 0x77)));
      long before = w.dataFileLength();
      assertEquals(0L, w.pruneBelow(500L), "the boundary record is not below the horizon");
      assertEquals(0L, w.pruneBelow(0L), "an empty horizon removes nothing");
      assertEquals(before, w.dataFileLength(), "a no-op prune does not rewrite the file");
      assertEquals(1L, w.size());
      assertArrayEquals(filled(16, 0x77), w.get(500L, EB_A).orElseThrow().get(0));
    }
  }

  @Test
  void pruningEverythingLeavesAnEmptyButUsableStore(@TempDir Path dir) {
    Path store = dir.resolve("eb-txs");
    try (EbTxStore w = new EbTxStore(store)) {
      w.put(1L, EB_A, List.of(filled(8, 0x01)));
      w.put(2L, EB_B, List.of(filled(8, 0x02)));
      assertEquals(2L, w.pruneBelow(Long.MAX_VALUE), "every record is below an infinite horizon");
      assertEquals(0L, w.size());
      assertEquals(0L, w.dataFileLength(), "the data file is emptied, not left with dead bytes");
      w.put(3L, EB_A, List.of(filled(8, 0x03)));
      assertArrayEquals(filled(8, 0x03), w.get(3L, EB_A).orElseThrow().get(0));
    }
    try (EbTxStore r = new EbTxStore(store)) {
      assertEquals(1L, r.size(), "the emptied-then-reappended store reopens cleanly");
      assertArrayEquals(filled(8, 0x03), r.get(3L, EB_A).orElseThrow().get(0));
    }
  }

  @Test
  void pruneKeepsBothEbsAtARetainedSlotAndDropsBothAtAPrunedOne(@TempDir Path dir) {
    // The key is (slot, ebHash): a horizon is a slot predicate, so it must retire or retain BOTH
    // EBs announced at a given slot together — never one of a slot battle's two closures.
    Path store = dir.resolve("eb-txs");
    try (EbTxStore w = new EbTxStore(store)) {
      w.put(70L, EB_A, List.of(filled(8, 0x0A)));
      w.put(70L, EB_B, List.of(filled(8, 0x0B)));
      w.put(80L, EB_A, List.of(filled(8, 0x1A)));
      w.put(80L, EB_B, List.of(filled(8, 0x1B)));
      assertEquals(2L, w.pruneBelow(80L), "both slot-70 closures retire");
      assertTrue(w.get(70L, EB_A).isEmpty());
      assertTrue(w.get(70L, EB_B).isEmpty());
      assertArrayEquals(filled(8, 0x1A), w.get(80L, EB_A).orElseThrow().get(0));
      assertArrayEquals(filled(8, 0x1B), w.get(80L, EB_B).orElseThrow().get(0));
    }
  }

  @Test
  void aLockFreeReaderNeverSeesAPrunedFilePairedWithStaleOffsets(@TempDir Path dir)
      throws Exception {
    // pruneBelow rewrites the data file, so every surviving record moves. The lock-free get() must
    // read the (channel, offsets) pair as ONE snapshot: pairing a rewritten file with pre-rewrite
    // offsets would decode garbage (a "corrupt EB record" StorageException) or silently return
    // another EB's transactions. STRESS, not a deterministic interleaving — it races a reader
    // against
    // repeated prunes and asserts every observation is either the exact bodies or a clean absence.
    Path store = dir.resolve("eb-txs");
    byte[] keptBody = filled(64, 0x5C);
    int rounds = 200;
    try (EbTxStore w = new EbTxStore(store)) {
      for (int i = 0; i < rounds; i++) {
        w.put(i, EB_A, List.of(filled(8, i & 0xFF)));
      }
      w.put(rounds, EB_B, List.of(keptBody)); // the always-retained survivor the reader watches

      java.util.concurrent.atomic.AtomicReference<Throwable> failure =
          new java.util.concurrent.atomic.AtomicReference<>();
      java.util.concurrent.atomic.AtomicBoolean pruning =
          new java.util.concurrent.atomic.AtomicBoolean(true);
      Thread reader =
          new Thread(
              () -> {
                try {
                  while (pruning.get()) {
                    assertArrayEquals(
                        keptBody,
                        w.get(rounds, EB_B).orElseThrow().get(0),
                        "the retained survivor is always readable at its current offset");
                  }
                } catch (Throwable t) {
                  failure.set(t);
                }
              },
              "eb-prune-reader");
      reader.start();
      for (int horizon = 1; horizon <= rounds; horizon += 5) {
        w.pruneBelow(horizon);
      }
      w.pruneBelow(rounds); // retire the tail the stepped horizons stopped short of
      pruning.set(false);
      reader.join();
      assertTrue(failure.get() == null, () -> "a concurrent reader failed: " + failure.get());
      assertEquals(1L, w.size(), "every pruned slot is gone; only the survivor remains");
      assertArrayEquals(keptBody, w.get(rounds, EB_B).orElseThrow().get(0));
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

  @Test
  void pruneSkipsACrcCorruptedSurvivor(@TempDir Path dir) throws Exception {
    // MEDIUM-12: pruneBelow copies survivors VERBATIM. A bit-rotted survivor must be caught by its
    // CRC and not propagated (a later scan() would truncate at it, losing it and every survivor
    // after). E34 F6: it is skipped and counted, not a reason to fail the whole prune — it already
    // reads as not held. Corrupt the survivor's body WHILE the store is open (its index still
    // points at the good offset), then prune — the copy reads the rot and the CRC check fires.
    Path store = dir.resolve("eb-txs");
    try (EbTxStore w = new EbTxStore(store)) {
      w.put(10L, EB_A, List.of(filled(32, 0x11))); // below the horizon -> pruned
      w.put(100L, EB_B, List.of(filled(32, 0x22))); // survivor (>= horizon)
      Path data = store.resolve(EbTxStore.DATA_FILE);
      try (FileChannel ch =
          FileChannel.open(data, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
        long size = ch.size();
        long at = size - 5; // the survivor's last body byte, just before its 4-byte trailing crc32
        ByteBuffer one = ByteBuffer.allocate(1);
        while (one.hasRemaining()) {
          ch.read(one, at + one.position());
        }
        one.flip();
        one.put(0, (byte) (one.get(0) ^ 0xFF));
        one.rewind(); // position 0, limit 1 — a second flip() would zero the limit (writes nothing)
        ch.write(one, at);
        ch.force(true);
      }
      assertEquals(1, w.pruneBelow(50L), "the one record below the horizon is dropped");
      assertEquals(1, w.corruptRecordsSkipped(), "the corrupt survivor was skipped, not copied");
      assertFalse(w.contains(100L, EB_B), "and its index entry is gone");
      assertEquals(0, w.size());
    }
    try (EbTxStore reopened = new EbTxStore(store)) {
      assertEquals(0, reopened.size(), "nothing corrupt was written to the new file");
      assertEquals(0, reopened.dataFileLength());
    }
  }

  // ---- A6 (adversarial review 2026-09-08): fresh reads must verify the stored CRC -------------
  // Startup scan() and pruneBelow() both check the record CRC, but get() read fresh disk bytes
  // and handed them to decode() unchecked. Corruption arriving AFTER the open scan — bit rot,
  // a stray write — was therefore returned to the fold as a valid closure. A changed transaction
  // body stays structurally parseable, so nothing downstream necessarily notices.

  @Test
  void corruptedPayloadIsNotReturnedThroughAnOpenStore(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("eb-txs");
    byte[] tx = new byte[] {1, 2, 3};
    try (EbTxStore w = new EbTxStore(store)) {
      w.put(7L, EB_A, List.of(tx));
      assertArrayEquals(tx, w.get(7L, EB_A).orElseThrow().get(0), "control: the clean read");

      // Flip one payload byte and leave its CRC untouched, exactly as bit rot would. The store
      // stays OPEN, so the open-time scan cannot be what catches this.
      Path data = store.resolve(EbTxStore.DATA_FILE);
      long len;
      try (FileChannel ch = FileChannel.open(data, StandardOpenOption.READ)) {
        len = ch.size();
      }
      long payloadByte = len - 4 /* CRC */ - 1; // the last byte of the last tx body
      try (FileChannel ch =
          FileChannel.open(data, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
        ch.write(ByteBuffer.wrap(new byte[] {99}), payloadByte);
        ch.force(true);
      }

      // The recovery contract is the resolver's: empty means "not held, go re-acquire authentic
      // bytes". Returning [1, 2, 99] as a good closure is the defect.
      Optional<List<byte[]>> got = w.get(7L, EB_A);
      assertTrue(got.isEmpty(), "a CRC-mismatched record must read as absent, not as its bytes");
    }
  }

  @Test
  void aValidRecordStillReadsBackAfterTheCrcCheck(@TempDir Path dir) {
    // POSITIVE control for the check added above: an untouched record is unaffected.
    Path store = dir.resolve("eb-txs");
    try (EbTxStore w = new EbTxStore(store)) {
      w.put(11L, EB_A, List.of(filled(64, 0x5A), filled(3, 0x7F)));
      List<byte[]> got = w.get(11L, EB_A).orElseThrow();
      assertEquals(2, got.size());
      assertArrayEquals(filled(64, 0x5A), got.get(0));
      assertArrayEquals(filled(3, 0x7F), got.get(1));
    }
  }

  @Test
  @DisplayName("(-) an interrupted caller must not kill the channel for everyone after it")
  void anInterruptedCallerDoesNotDestroyTheStore(@TempDir Path dir) {
    // FileChannel is an InterruptibleChannel: a caller arriving with its interrupt flag already
    // set closes the channel on the very first write, permanently. Live cost when this was
    // unguarded: 587 failed appends over 7.5 hours, and because the failure escapes
    // EbFoldingBlockSink.applyBlock the reorg guard rolled the chain back rather than skip a gap,
    // so the node's tip froze and re-applied one block forever.
    EbTxStore store = new EbTxStore(dir);
    Thread.currentThread().interrupt(); // arrive interrupted, as the live caller did
    try {
      store.put(11L, new byte[] {1}, List.of(new byte[] {9, 9}));
      assertTrue(Thread.currentThread().isInterrupted(), "the caller's interrupt must survive");
    } finally {
      Thread.interrupted(); // clear so it cannot leak into the next test
    }
    assertTrue(store.get(11L, new byte[] {1}).isPresent(), "the append must have succeeded");

    // ...and the store must still work for the NEXT caller, which is what wedged in production.
    store.put(12L, new byte[] {2}, List.of(new byte[] {7}));
    assertTrue(store.get(12L, new byte[] {2}).isPresent(), "a later append must still succeed");
  }

  @Test
  @DisplayName("(+) a closed channel heals: the store reopens and the append lands")
  void aClosedChannelIsReopenedRatherThanFailingForever(@TempDir Path dir) throws Exception {
    EbTxStore store = new EbTxStore(dir);
    store.put(1L, new byte[] {1}, List.of(new byte[] {1, 2, 3}));

    // Close the channel out from under the store, exactly as an interrupt does.
    Field f = EbTxStore.class.getDeclaredField("snapshot");
    f.setAccessible(true);
    Object snap = f.get(store);
    Method chan = snap.getClass().getDeclaredMethod("channel");
    chan.setAccessible(true);
    ((FileChannel) chan.invoke(snap)).close();

    store.put(2L, new byte[] {2}, List.of(new byte[] {4, 5}));

    assertTrue(store.get(2L, new byte[] {2}).isPresent(), "the append after the close must land");
    assertTrue(store.get(1L, new byte[] {1}).isPresent(), "and the pre-close record survives");
  }

  @Test
  @DisplayName("(-) a closed channel heals even while the caller's interrupt flag is set")
  void aClosedChannelHealsWhileTheCallerIsInterrupted(@TempDir Path dir) throws Exception {
    // The closure race interrupts the virtual thread that is inside put(). The write throws
    // ClosedByInterruptException, which closes the shared channel and leaves the flag set.
    // append() then restores that flag before put() reopens, and scan() begins with
    // FileChannel.size(). Without parking the flag, size() throws again and the StorageException
    // is node-wide. This is that second failure: the channel is already closed and the flag is set.
    EbTxStore store = new EbTxStore(dir);
    store.put(1L, new byte[] {1}, List.of(new byte[] {1, 2, 3}));

    Field f = EbTxStore.class.getDeclaredField("snapshot");
    f.setAccessible(true);
    Object snap = f.get(store);
    Method chan = snap.getClass().getDeclaredMethod("channel");
    chan.setAccessible(true);
    ((FileChannel) chan.invoke(snap)).close();

    Thread.currentThread().interrupt();
    try {
      store.put(2L, new byte[] {2}, List.of(new byte[] {4, 5}));
      assertTrue(Thread.currentThread().isInterrupted(), "the caller's interrupt must survive");
    } finally {
      Thread.interrupted();
    }

    assertTrue(
        store.get(2L, new byte[] {2}).isPresent(),
        "the append after the interrupted heal must land");
    assertTrue(store.get(1L, new byte[] {1}).isPresent(), "and the pre-close record survives");
  }

  @Test
  @DisplayName(
      "(-) an interrupted reader parks its interrupt flag instead of closing and rescanning")
  void anInterruptedReaderDoesNotDestroyTheStoreOrRescanLoop(@TempDir Path dir) {
    EbTxStore store = new EbTxStore(dir);
    store.put(11L, new byte[] {1}, List.of(new byte[] {9, 9}));

    Thread.currentThread().interrupt();
    try {
      var got = store.get(11L, new byte[] {1});
      assertTrue(got.isPresent(), "interrupted read must succeed without ClosedByInterrupt loop");
      assertArrayEquals(new byte[] {9, 9}, got.get().getFirst());
      assertTrue(Thread.currentThread().isInterrupted(), "the caller's interrupt must survive");
    } finally {
      Thread.interrupted();
    }

    assertTrue(store.get(11L, new byte[] {1}).isPresent(), "a later read must still succeed");
  }

  @Test
  @DisplayName("(-) a closed channel heals on read even while the caller's interrupt flag is set")
  void aClosedChannelHealsOnReadWhileTheCallerIsInterrupted(@TempDir Path dir) throws Exception {
    EbTxStore store = new EbTxStore(dir);
    store.put(1L, new byte[] {1}, List.of(new byte[] {1, 2, 3}));

    Field f = EbTxStore.class.getDeclaredField("snapshot");
    f.setAccessible(true);
    Object snap = f.get(store);
    Method chan = snap.getClass().getDeclaredMethod("channel");
    chan.setAccessible(true);
    ((FileChannel) chan.invoke(snap)).close();

    Thread.currentThread().interrupt();
    try {
      var got = store.get(1L, new byte[] {1});
      assertTrue(got.isPresent(), "the read after the interrupted heal must succeed");
      assertArrayEquals(new byte[] {1, 2, 3}, got.get().getFirst());
      assertTrue(Thread.currentThread().isInterrupted(), "the caller's interrupt must survive");
    } finally {
      Thread.interrupted();
    }

    assertTrue(store.get(1L, new byte[] {1}).isPresent(), "and a subsequent read still succeeds");
  }

  @Test
  void putRejectsRecordsTheScanWouldTruncateWithoutModifyingTheStore(@TempDir Path dir) {
    try (EbTxStore w = new EbTxStore(dir.resolve("eb-txs"))) {
      assertThrows(
          StorageException.class,
          () -> w.put(1L, EB_A, Collections.nCopies((1 << 20) + 1, new byte[0])),
          "a tx count past MAX_TX_COUNT is rejected at the door");
      assertThrows(
          StorageException.class,
          () -> w.put(1L, EB_A, List.of(new byte[(32 << 20) + 1])),
          "a tx past MAX_TX_LEN is rejected at the door");
      assertThrows(
          NullPointerException.class,
          () -> w.put(1L, EB_A, Collections.singletonList(null)),
          "a null tx is rejected at the door");
      assertEquals(0, w.size(), "rejected puts leave the store untouched");
    }
  }

  @Test
  void failedForceInAppendTruncatesWrittenBytesBackToWriteOffset(@TempDir Path dir)
      throws Exception {
    Path store = dir.resolve("eb-txs");
    try (EbTxStore w = new EbTxStore(store)) {
      w.put(1L, EB_A, List.of(new byte[] {1, 2, 3}));
      long goodLen = w.dataFileLength();

      Field snapField = EbTxStore.class.getDeclaredField("snapshot");
      snapField.setAccessible(true);
      Object snap = snapField.get(w);
      Method chGetter = snap.getClass().getDeclaredMethod("channel");
      chGetter.setAccessible(true);
      Method idxGetter = snap.getClass().getDeclaredMethod("index");
      idxGetter.setAccessible(true);
      FileChannel real = (FileChannel) chGetter.invoke(snap);
      Object idx = idxGetter.invoke(snap);
      java.lang.reflect.Constructor<?> snapCtor =
          snap.getClass()
              .getDeclaredConstructor(
                  FileChannel.class, java.util.concurrent.ConcurrentHashMap.class);
      snapCtor.setAccessible(true);
      snapField.set(
          w,
          snapCtor.newInstance(
              new FileChannel() {
                private boolean failNextForce = true;

                @Override
                public int read(ByteBuffer dst) throws IOException {
                  return real.read(dst);
                }

                @Override
                public long read(ByteBuffer[] dsts, int offset, int length) throws IOException {
                  return real.read(dsts, offset, length);
                }

                @Override
                public int write(ByteBuffer src) throws IOException {
                  return real.write(src);
                }

                @Override
                public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
                  return real.write(srcs, offset, length);
                }

                @Override
                public long position() throws IOException {
                  return real.position();
                }

                @Override
                public FileChannel position(long newPosition) throws IOException {
                  return real.position(newPosition);
                }

                @Override
                public long size() throws IOException {
                  return real.size();
                }

                @Override
                public FileChannel truncate(long size) throws IOException {
                  return real.truncate(size);
                }

                @Override
                public void force(boolean metaData) throws IOException {
                  if (failNextForce) {
                    failNextForce = false;
                    throw new IOException("simulated fsync failure");
                  }
                  real.force(metaData);
                }

                @Override
                public long transferTo(
                    long position, long count, java.nio.channels.WritableByteChannel target)
                    throws IOException {
                  return real.transferTo(position, count, target);
                }

                @Override
                public long transferFrom(
                    java.nio.channels.ReadableByteChannel src, long position, long count)
                    throws IOException {
                  return real.transferFrom(src, position, count);
                }

                @Override
                public int read(ByteBuffer dst, long position) throws IOException {
                  return real.read(dst, position);
                }

                @Override
                public int write(ByteBuffer src, long position) throws IOException {
                  return real.write(src, position);
                }

                @Override
                public java.nio.MappedByteBuffer map(MapMode mode, long position, long size)
                    throws IOException {
                  return real.map(mode, position, size);
                }

                @Override
                public java.nio.channels.FileLock lock(long position, long size, boolean shared)
                    throws IOException {
                  return real.lock(position, size, shared);
                }

                @Override
                public java.nio.channels.FileLock tryLock(long position, long size, boolean shared)
                    throws IOException {
                  return real.tryLock(position, size, shared);
                }

                @Override
                protected void implCloseChannel() throws IOException {
                  real.close();
                }
              },
              idx));

      assertThrows(StorageException.class, () -> w.put(2L, EB_B, List.of(new byte[] {4, 5, 6})));
      assertEquals(
          goodLen,
          w.dataFileLength(),
          "a failed force truncates the written bytes back to writeOffset");
    }
    try (EbTxStore reopened = new EbTxStore(store)) {
      assertEquals(1, reopened.size());
      assertTrue(
          reopened.get(2L, EB_B).isEmpty(), "the un-forced record does not resurrect on reopen");
    }
  }

  @Test
  void reopenAfterCloseOnAClosedStoreThrowsInsteadOfReopening(@TempDir Path dir) throws Exception {
    Method reopen = null;
    for (Method m : EbTxStore.class.getDeclaredMethods()) {
      if (m.getName().equals("reopenAfterClose")) {
        reopen = m;
      }
    }
    Objects.requireNonNull(reopen, "reopenAfterClose");
    reopen.setAccessible(true);
    Method finalReopen = reopen;
    // No try-with-resources: the store is closed below, and close() is not idempotent
    // (a second force on the dead channel throws).
    EbTxStore store = new EbTxStore(dir);
    store.close();
    ClosedChannelException cause = new ClosedChannelException();
    InvocationTargetException thrown =
        assertThrows(
            InvocationTargetException.class, () -> finalReopen.invoke(store, null, cause, 1L));
    assertInstanceOf(StorageException.class, thrown.getCause());
    assertTrue(
        thrown.getCause().getMessage().contains("is closed"),
        "the closed store refuses the reopen, was: " + thrown.getCause().getMessage());
  }
}
