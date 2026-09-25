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
package com.zw3rk.bean.consensus.utxo;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (S-FLUSH twin): {@code SnapshotUtxoLsm.restoreSettled} must not uncover a flushed
 * create when it reverts it.
 *
 * <p><b>The defect.</b> A below-frontier rollback reverts each folded create (prior {@code Absent})
 * with the same shortcut {@code LsmUtxoStore.delete} used to take: if the overlay's memtable holds
 * the key {@code Present}, {@code removeUnflushed} drops it with no tombstone. A memtable {@code
 * Present} is not proof the key never reached a run — a flush that published its run and then
 * failed before dropping the memtable leaves both copies. Removing the memtable copy then uncovers
 * the run's copy, and an output the rollback just orphaned reads as live on the winning branch.
 *
 * <p><b>The fix.</b> {@code restoreSettled} spends through {@code overlay.delete}, which decides
 * remove-versus-tombstone from the flushed frontier, instead of duplicating the old rule.
 *
 * <p><b>Setup.</b> The test folds real blocks, then re-puts one folded create into the overlay's
 * memtable at its fold slot: exactly the pair of copies such a flush left behind. The rollback
 * itself is the production path.
 */
final class Regression_s_flush_restore_settled_does_not_uncover_a_flushed_create {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  private static byte[] txId(int seed) {
    byte[] id = new byte[32];
    id[0] = (byte) (seed >>> 8);
    id[31] = (byte) seed;
    return id;
  }

  private static byte[] conwayTxOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] enterpriseAddr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static byte[] blockHash(int fill) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) fill);
    return h;
  }

  private static byte[] txInQuery(byte[] txid, long ix) {
    return new CborWriter()
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txid)
        .writeUInt(ix)
        .toByteArray();
  }

  private static int mapSize(byte[] utxoMapCbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(utxoMapCbor));
    long n = r.readMapHeader();
    if (n >= 0) {
      return (int) n;
    }
    int entries = 0;
    while (!r.tryReadBreak()) {
      r.skipValue();
      r.skipValue();
      entries++;
    }
    return entries;
  }

  private static ConwayBlockBody spendAndCreate(byte[] spendTxid, byte[] newTxOut) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(spendTxid)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(newTxOut)
            .toByteArray();
    Transaction tx =
        new Transaction(new byte[0], List.of(new Transaction.Input(spendTxid, 0)), List.of(), 0);
    return new ConwayBlockBody(
        List.of(new ConwayBlockBody.BlockTransaction(tx, body, null, null, null, true)));
  }

  private static RawUtxoStore baseWith(Path dir, byte[]... txids) throws IOException {
    List<RawUtxoStore.Entry> entries = new ArrayList<>();
    for (int i = 0; i < txids.length; i++) {
      entries.add(new RawUtxoStore.Entry(txids[i], 0, conwayTxOut(enterpriseAddr(i + 1), 10 + i)));
    }
    return RawUtxoStore.build(dir.resolve("base"), entries.iterator());
  }

  /** The overlay's live entries as (40-byte key, value) pairs. */
  private static List<byte[][]> liveOverlay(LsmUtxoStore overlay) {
    List<byte[][]> out = new ArrayList<>();
    overlay.scanLive((key, value) -> out.add(new byte[][] {key, value}));
    return out;
  }

  private static boolean containsKey(List<byte[][]> entries, byte[] key) {
    return entries.stream().anyMatch(e -> Arrays.equals(e[0], key));
  }

  private static long ixOf(byte[] key) {
    long ix = 0;
    for (int b = 32; b < 40; b++) {
      ix = (ix << 8) | (key[b] & 0xFF);
    }
    return ix;
  }

  /**
   * (−) Roll back below the fold frontier over a create whose run copy and memtable copy both
   * exist. The create must be gone afterwards — and stay gone as the winning branch folds on.
   */
  @Test
  void aRevertedCreateStaysGoneWhenTheMemtableAlsoHoldsIt(@TempDir Path dir) throws Exception {
    byte[] txA = txId(0xC1);
    byte[] txB = txId(0xC2);
    byte[] txC = txId(0xC3);
    byte[] txD = txId(0xC4);
    try (RawUtxoStore base = baseWith(dir, txA, txB, txC, txD);
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      LedgerPoint basePoint = new LedgerPoint(50, new byte[32]);
      // maxHistory 2 (also the undo-log bound), flushEvery 1: from the third block on, each block
      // folds the oldest volatile one, and the undo log keeps the last two folds.
      SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 2, 1, null);
      LedgerPoint p100 = new LedgerPoint(100, blockHash(1));

      utxo.apply(p100, spendAndCreate(txA, conwayTxOut(enterpriseAddr(9), 4)));
      utxo.apply(
          new LedgerPoint(101, blockHash(2)),
          spendAndCreate(txB, conwayTxOut(enterpriseAddr(9), 5)));
      utxo.apply(
          new LedgerPoint(102, blockHash(3)),
          spendAndCreate(txC, conwayTxOut(enterpriseAddr(9), 6))); // folds 100
      List<byte[][]> afterFold100 = liveOverlay(overlay);
      utxo.apply(
          new LedgerPoint(103, blockHash(4)),
          spendAndCreate(txD, conwayTxOut(enterpriseAddr(9), 7))); // folds 101
      // Block 101 has now folded: its create is the one live overlay key that was not there before.
      byte[][] created101 =
          liveOverlay(overlay).stream()
              .filter(e -> !containsKey(afterFold100, e[0]))
              .findFirst()
              .orElseThrow();
      byte[] k = Arrays.copyOf(created101[0], 32);
      long kIx = ixOf(created101[0]);
      assertEquals(1, mapSize(utxo.byTxIn(txInQuery(k, kIx))), "block 101's create is live");
      assertEquals(101, overlay.highestFlushedSlot(), "and flushed into a run");

      // The pair of copies a published-but-undropped flush leaves: run copy + memtable copy.
      overlay.put(k, kIx, created101[1], 101);

      utxo.rollbackTo(p100); // below the fold frontier (101): the undo log reverts block 101

      // The rollback really ran (a no-op rollback would make the next assertion pass vacuously).
      assertEquals(p100, utxo.currentPoint(), "rolled back to 100");
      assertEquals(1, mapSize(utxo.byTxIn(txInQuery(txB, 0))), "block 101's spend is undone");
      assertEquals(0, mapSize(utxo.byTxIn(txInQuery(txA, 0))), "block 100 still stands");
      assertEquals(
          0,
          mapSize(utxo.byTxIn(txInQuery(k, kIx))),
          "the reverted create was uncovered from its run — an orphaned output reads as live");

      // The winning branch keeps folding on the same overlay; the create must stay gone.
      utxo.apply(
          new LedgerPoint(104, blockHash(5)),
          spendAndCreate(txB, conwayTxOut(enterpriseAddr(8), 7)));
      utxo.apply(
          new LedgerPoint(105, blockHash(6)),
          spendAndCreate(txC, conwayTxOut(enterpriseAddr(8), 8)));
      utxo.apply(
          new LedgerPoint(106, blockHash(7)),
          spendAndCreate(txD, conwayTxOut(enterpriseAddr(8), 9))); // folds 104
      assertEquals(104, overlay.highestFlushedSlot(), "the overlay still folds and flushes");
      assertEquals(0, mapSize(utxo.byTxIn(txInQuery(k, kIx))), "still gone after later folds");
      assertEquals(0, mapSize(utxo.byTxIn(txInQuery(txB, 0))), "txB spent on the new branch");
    }
  }
}
