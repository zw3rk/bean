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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (S-UTXO-STAGE): both of {@code SnapshotUtxoLsm}'s fold sites — the {@code applyDiff}
 * checkpoint loop and {@code persistUpTo} — drained {@code volatilePoints} and moved the folded
 * blocks' pre-images into the undo log <b>before</b> {@code head.foldThrough}, which is the
 * failure-capable step (it flushes the overlay; an mmap/IO fault surfaces as {@code
 * UncheckedIOException}).
 *
 * <p>A throw therefore left the class asserting a fold that never happened:
 *
 * <ul>
 *   <li><b>phantom undo entries</b> — the undo log records blocks as settled while they are still
 *       only volatile layers in {@code head}, and each phantom evicts a real fold at the {@code
 *       undoBound}, shortening the depth to which a below-frontier rollback can be value-undone;
 *   <li><b>an emptied volatile window</b> — {@code persistUpTo}'s next call finds {@code
 *       highestVolatileAtOrBelow} empty and returns, so a single transient flush failure disables
 *       durable settling for good: the checkpoint never advances again.
 * </ul>
 *
 * <p>{@code MultiForkUtxoSink.persistUpTo} — the same operation on the multi-fork sink — already
 * folds first and drains after. This brings the single-fork sink to that order.
 *
 * <p>The failure is injected at {@code SnapshotSettled.flush}, i.e. genuinely inside {@code
 * LedgerHandle.foldThrough}, so the test exercises the real failure path rather than a stand-in
 * call site.
 */
final class Regression_s_utxo_stage_failed_fold_leaves_bookkeeping_intact {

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
    java.util.Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  /** A 32-byte block hash — the checkpoint writer requires a full-width point identity. */
  private static byte[] blockHash(int fill) {
    byte[] h = new byte[32];
    java.util.Arrays.fill(h, (byte) fill);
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

  /** Four spendable base entries, one per block the tests fold. */
  private static RawUtxoStore baseWith(Path dir, byte[]... txids) throws IOException {
    List<RawUtxoStore.Entry> entries = new java.util.ArrayList<>();
    for (int i = 0; i < txids.length; i++) {
      entries.add(new RawUtxoStore.Entry(txids[i], 0, conwayTxOut(enterpriseAddr(i + 1), 10 + i)));
    }
    return RawUtxoStore.build(dir.resolve("base"), entries.iterator());
  }

  /** A flush hook that throws while armed, exactly as a failing mmap/IO flush would. */
  private static final class ArmableFlushFailure implements java.util.function.LongConsumer {
    private boolean armed;

    void arm() {
      armed = true;
    }

    void disarm() {
      armed = false;
    }

    @Override
    public void accept(long slot) {
      if (armed) {
        throw new UncheckedIOException(new IOException("overlay flush failed at slot " + slot));
      }
    }
  }

  /**
   * (−) The {@code applyDiff} checkpoint loop: a fold that throws must leave the volatile window
   * and the undo log exactly as they were — the blocks are not settled, so recording them as
   * folded is a lie that costs real undo depth.
   */
  @Test
  void aFailedApplyDiffFoldMustNotDrainTheWindowOrRecordPhantomUndo(@TempDir Path dir)
      throws Exception {
    byte[] txA = txId(0xA1);
    byte[] txB = txId(0xA2);
    byte[] txC = txId(0xA3);
    byte[] txD = txId(0xA4);
    try (RawUtxoStore base = baseWith(dir, txA, txB, txC, txD);
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      LedgerPoint basePoint = new LedgerPoint(50, new byte[32]);
      // maxHistory 2, flushEvery 1 ⇒ the third block trips the fold of exactly one block.
      SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 2, 1, null);
      ArmableFlushFailure flush = new ArmableFlushFailure();
      utxo.settledFlushHookForTest = flush;

      utxo.apply(new LedgerPoint(100, blockHash(1)), spendAndCreate(txA, conwayTxOut(enterpriseAddr(9), 4)));
      utxo.apply(new LedgerPoint(101, blockHash(2)), spendAndCreate(txB, conwayTxOut(enterpriseAddr(9), 5)));
      assertEquals(2, utxo.volatileWindowSizeForTest(), "nothing folds below maxHistory");
      assertEquals(0, utxo.undoLogSizeForTest());

      flush.arm();
      assertThrows(
          UncheckedIOException.class,
          () ->
              utxo.apply(
                  new LedgerPoint(102, blockHash(3)),
                  spendAndCreate(txC, conwayTxOut(enterpriseAddr(9), 6))),
          "the fold's flush failure must surface");
      flush.disarm();

      assertEquals(
          3,
          utxo.volatileWindowSizeForTest(),
          "the un-settled blocks are still volatile — the window must not have been drained");
      assertEquals(
          0,
          utxo.undoLogSizeForTest(),
          "no block was folded, so the undo log must hold no fold — a phantom evicts a real one");

      // The retry settles the whole prefix that is now ≥ k deep, and the UTxO is exactly right.
      utxo.apply(
          new LedgerPoint(103, blockHash(4)), spendAndCreate(txD, conwayTxOut(enterpriseAddr(9), 7)));
      assertEquals(2, utxo.volatileWindowSizeForTest(), "two blocks settled on the retry");
      assertEquals(2, utxo.undoLogSizeForTest(), "and both are recorded, once each");
      for (byte[] spent : List.of(txA, txB, txC, txD)) {
        assertEquals(0, mapSize(utxo.byTxIn(txInQuery(spent, 0))), "every input spent exactly once");
      }
    }
  }

  /**
   * (−) {@code persistUpTo}: a transient flush failure must not permanently disable durable
   * settling. Draining the volatile window first left the next call with no target at all, so the
   * durable checkpoint could never advance again — the overlay silently stops settling for the
   * lifetime of the process.
   */
  @Test
  void aTransientPersistUpToFailureMustNotDisableDurableSettling(@TempDir Path dir)
      throws Exception {
    byte[] txA = txId(0xB1);
    byte[] txB = txId(0xB2);
    byte[] txC = txId(0xB3);
    try (RawUtxoStore base = baseWith(dir, txA, txB, txC);
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      LedgerPoint basePoint = new LedgerPoint(50, new byte[32]);
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, 0, base, overlay, basePoint, 2160, 1_000_000, dir.resolve("point"));
      ArmableFlushFailure flush = new ArmableFlushFailure();
      utxo.settledFlushHookForTest = flush;

      utxo.apply(new LedgerPoint(100, blockHash(1)), spendAndCreate(txA, conwayTxOut(enterpriseAddr(9), 4)));
      utxo.apply(new LedgerPoint(101, blockHash(2)), spendAndCreate(txB, conwayTxOut(enterpriseAddr(9), 5)));
      utxo.apply(new LedgerPoint(102, blockHash(3)), spendAndCreate(txC, conwayTxOut(enterpriseAddr(9), 6)));
      assertEquals(3, utxo.volatileWindowSizeForTest());

      flush.arm();
      assertThrows(
          UncheckedIOException.class, () -> utxo.persistUpTo(102), "the flush failure must surface");
      flush.disarm();

      assertEquals(
          3, utxo.volatileWindowSizeForTest(), "nothing settled, so nothing left the window");
      assertEquals(0, utxo.undoLogSizeForTest(), "and nothing was recorded as folded");

      // The retry must actually settle. With the window already drained it found no target and
      // returned silently, leaving the durable frontier behind for ever.
      utxo.persistUpTo(102);
      assertEquals(
          102L,
          utxo.highestFlushedSlot(),
          "a transient flush failure must not permanently stop the durable frontier");
      assertEquals(0, utxo.volatileWindowSizeForTest(), "all three blocks settled");
      assertEquals(3, utxo.undoLogSizeForTest(), "and all three are recorded, once each");
      for (byte[] spent : List.of(txA, txB, txC)) {
        assertEquals(0, mapSize(utxo.byTxIn(txInQuery(spent, 0))), "every input spent exactly once");
      }
    }
  }

  /** (+) The unfailing fold is unchanged: the same window, undo log and frontier as before. */
  @Test
  void theUnfailingFoldIsUnchanged(@TempDir Path dir) throws Exception {
    byte[] txA = txId(0xC1);
    byte[] txB = txId(0xC2);
    byte[] txC = txId(0xC3);
    try (RawUtxoStore base = baseWith(dir, txA, txB, txC);
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      LedgerPoint basePoint = new LedgerPoint(50, new byte[32]);
      SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 2, 1, null);

      utxo.apply(new LedgerPoint(100, blockHash(1)), spendAndCreate(txA, conwayTxOut(enterpriseAddr(9), 4)));
      utxo.apply(new LedgerPoint(101, blockHash(2)), spendAndCreate(txB, conwayTxOut(enterpriseAddr(9), 5)));
      utxo.apply(new LedgerPoint(102, blockHash(3)), spendAndCreate(txC, conwayTxOut(enterpriseAddr(9), 6)));

      assertEquals(2, utxo.volatileWindowSizeForTest(), "one block folded past maxHistory");
      assertEquals(1, utxo.undoLogSizeForTest());
      for (byte[] spent : List.of(txA, txB, txC)) {
        assertEquals(0, mapSize(utxo.byTxIn(txInQuery(spent, 0))));
      }
    }
  }
}
