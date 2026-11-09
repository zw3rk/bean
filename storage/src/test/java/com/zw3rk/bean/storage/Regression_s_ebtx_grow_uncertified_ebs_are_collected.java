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

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S-EBTX-GROW (2026-09-21 review, Medium): under the archival default nothing ever pruned the
 * {@code eb-txs} sidecar, although it persists the closure of every EB the node observes and most
 * are never certified. On darwin-2 a full disk (2026-09-13) already killed all three nodes and
 * sshd, so unbounded growth on a producer is an outage class.
 *
 * <p>The bound follows upstream's LeiosDb: uncertified EBs are collected once below the frontier,
 * certified closures stay (the ledger replay needs them). What must never be lost:
 *
 * <ul>
 *   <li>a certified closure, at any slot;
 *   <li>any record at or above the frontier (its certification may still be folded);
 *   <li>anything at all before the certified set is known complete — after a restart the marks
 *       are gone until the boot re-fold rebuilds them;
 *   <li>a legacy (slot-only) record, whose certification cannot be told.
 * </ul>
 */
final class Regression_s_ebtx_grow_uncertified_ebs_are_collected {

  private static byte[] eb(int n) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) 0xEB);
    h[31] = (byte) n;
    return h;
  }

  private static List<byte[]> txs(int n) {
    return List.of(new byte[] {(byte) n, 1, 2, 3});
  }

  /** Slots 0..99, one EB each; the EBs at 10, 20, 30 are certified. */
  private static EbTxStore populated(Path dir) {
    EbTxStore store = new EbTxStore(dir);
    for (int s = 0; s < 100; s++) {
      store.put(s, eb(s), txs(s));
    }
    for (int s : new int[] {10, 20, 30}) {
      store.markCertified(s, eb(s));
    }
    return store;
  }

  private static void assertHeld(EbTxStore store, int slot) {
    assertArrayEquals(
        txs(slot).get(0),
        store.get(slot, eb(slot)).orElseThrow().get(0),
        "EB at slot " + slot + " is held and reads back");
  }

  /** (-) The archival-default growth: uncertified EBs below the frontier are collected. */
  @Test
  void uncertifiedEbsBelowTheFrontierAreCollectedAndCertifiedOnesKept(@TempDir Path dir) {
    EbTxStore store = populated(dir);
    long before = store.dataFileLength();
    store.markCertifiedSetComplete();

    assertEquals(77, store.pruneUncertifiedBelow(80), "80 below the frontier, 3 of them certified");

    assertEquals(23, store.size(), "3 certified + 20 at or above the frontier");
    for (int s : new int[] {10, 20, 30}) {
      assertHeld(store, s);
    }
    for (int s = 80; s < 100; s++) {
      assertHeld(store, s);
    }
    assertFalse(store.contains(11, eb(11)), "an uncertified EB below the frontier is gone");
    assertTrue(store.dataFileLength() < before / 3, "the disk is reclaimed, not just the index");
    assertEquals(0, store.pruneUncertifiedBelow(80), "a repeat tick is a no-op");
    store.close();
  }

  /** (-) Before the certified set is complete, nothing is collected — nothing is known. */
  @Test
  void nothingIsCollectedBeforeTheCertifiedSetIsComplete(@TempDir Path dir) {
    EbTxStore store = populated(dir);
    assertFalse(store.certifiedSetComplete());
    assertEquals(0, store.pruneUncertifiedBelow(80));
    assertEquals(100, store.size());
    store.close();
  }

  /**
   * (-) Crash after a collection, then restart. The survivors are intact; the reopened store has
   * forgotten its marks, so it must collect nothing until they are rebuilt — else the next tick
   * would drop the certified closures the boot re-fold is about to ask for.
   */
  @Test
  void aCrashAfterACollectionLosesNothingStillNeeded(@TempDir Path dir) {
    EbTxStore store = populated(dir);
    store.markCertifiedSetComplete();
    store.pruneUncertifiedBelow(80);
    // No close: the process dies here.

    EbTxStore reopened = new EbTxStore(dir);
    assertEquals(23, reopened.size(), "exactly the survivors come back");
    for (int s : new int[] {10, 20, 30}) {
      assertHeld(reopened, s);
    }
    for (int s = 80; s < 100; s++) {
      assertHeld(reopened, s);
    }
    assertFalse(reopened.certifiedSetComplete(), "marks are per process");
    assertEquals(0, reopened.pruneUncertifiedBelow(95), "unarmed after a restart");
    assertHeld(reopened, 10);

    // The boot re-fold marks what the chain certifies, then arms the collector.
    for (int s : new int[] {10, 20, 30, 85}) {
      reopened.markCertified(s, eb(s));
    }
    reopened.markCertifiedSetComplete();
    assertEquals(14, reopened.pruneUncertifiedBelow(95), "80..94 less the certified 85");
    for (int s : new int[] {10, 20, 30, 85}) {
      assertHeld(reopened, s);
    }
    reopened.close();
  }

  /** (-) A crash mid-collection (staging written, not published) keeps the pre-collection file. */
  @Test
  void aCrashMidCollectionKeepsEveryRecord(@TempDir Path dir) throws Exception {
    EbTxStore store = populated(dir);
    store.close();
    Files.write(dir.resolve(EbTxStore.COMPACTING_FILE), new byte[] {1, 2, 3}); // torn staging

    EbTxStore reopened = new EbTxStore(dir);
    assertEquals(100, reopened.size());
    assertFalse(Files.exists(dir.resolve(EbTxStore.COMPACTING_FILE)));
    reopened.close();
  }

  /** (-) A mark can land before the record does; the record is still kept. */
  @Test
  void aMarkBeforeThePutStillProtectsTheRecord(@TempDir Path dir) {
    EbTxStore store = new EbTxStore(dir);
    store.markCertified(5, eb(5)); // the fold asked before the closure arrived (repair later)
    store.put(5, eb(5), txs(5));
    store.put(6, eb(6), txs(6));
    store.markCertifiedSetComplete();
    assertEquals(1, store.pruneUncertifiedBelow(50));
    assertHeld(store, 5);
    store.close();
  }

  /** (-) A horizon prune drops certified history below it too, and forgets those marks. */
  @Test
  void aHorizonPruneDropsCertifiedHistoryAndItsMarks(@TempDir Path dir) {
    // This test is about the marks, not the threshold: let any garbage trigger a rewrite (the
    // default ratio would defer these 15-record drops).
    String saved = System.getProperty(EbTxStore.COMPACT_GARBAGE_RATIO_PROPERTY);
    System.setProperty(EbTxStore.COMPACT_GARBAGE_RATIO_PROPERTY, "0.001");
    try {
      EbTxStore store = populated(dir);
      store.markCertifiedSetComplete();
      assertEquals(15, store.pruneBelow(15), "a horizon prune ignores certification");
      assertFalse(store.contains(10, eb(10)));
      // Re-put the pruned certified key: its old mark must not protect it any more.
      store.put(10, eb(10), txs(10));
      store.pruneUncertifiedBelow(80);
      assertFalse(store.contains(10, eb(10)), "the mark went with the horizon");
      assertHeld(store, 20);
      store.close();
    } finally {
      if (saved == null) {
        System.clearProperty(EbTxStore.COMPACT_GARBAGE_RATIO_PROPERTY);
      } else {
        System.setProperty(EbTxStore.COMPACT_GARBAGE_RATIO_PROPERTY, saved);
      }
    }
  }

  /** (+) A legacy slot-only record is never collected: its certification cannot be told. */
  @Test
  void aLegacyRecordIsNeverCollected(@TempDir Path dir) throws Exception {
    Files.createDirectories(dir);
    Files.write(dir.resolve(EbTxStore.DATA_FILE), legacyRecord(3, new byte[] {9, 9}));
    EbTxStore store = new EbTxStore(dir);
    store.put(4, eb(4), txs(4));
    store.markCertifiedSetComplete();
    assertEquals(1, store.pruneUncertifiedBelow(50), "only the uncertified v2 record");
    assertTrue(store.getLegacyBySlot(3).isPresent(), "the legacy record stays");
    store.close();
  }

  /** A v1 ("EBTX") record: magic, slot, txCount, (len, tx)*, crc over slot..last tx byte. */
  private static byte[] legacyRecord(long slot, byte[] tx) {
    ByteBuffer b = ByteBuffer.allocate(4 + 8 + 4 + 4 + tx.length + 4);
    b.putInt(0x45425458).putLong(slot).putInt(1).putInt(tx.length).put(tx);
    CRC32 crc = new CRC32();
    crc.update(b.array(), 4, b.position() - 4);
    b.putInt((int) crc.getValue());
    return b.array();
  }
}
