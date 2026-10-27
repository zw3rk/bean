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

import static org.junit.jupiter.api.Assertions.*;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * T118: {@link SnapshotUtxoLsm#rollbackTo} used to publish the truncated {@code head} BEFORE the
 * below-frontier settled restore finished, so a lock-free {@code byTxIn} racing the restore saw
 * restored values for replayed keys and the orphaned branch's folded values for not-yet-replayed
 * keys — a torn mix that is neither the pre- nor the post-rollback state. The rollback must fence
 * the restore (restore first, publish second, with an in-progress fence + retry so concurrent
 * readers never resolve a half-restored mix), so every concurrent answer is wholly pre-rollback or
 * wholly post-rollback.
 */
class Regression_t118_rollback_below_frontier_never_serves_a_mid_restore_mix {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  private static byte[] txId(int seed) {
    byte[] id = new byte[32];
    id[0] = (byte) (seed >>> 8);
    id[31] = (byte) seed;
    return id;
  }

  private static byte[] hashFor(int seed) {
    byte[] h = new byte[32];
    h[0] = (byte) seed;
    h[31] = (byte) (seed * 31 + 7);
    return h;
  }

  private static byte[] enterpriseAddr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60; // enterprise, testnet
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  /** A Conway ada-only TxOut {@code {0: address, 1: coin}}. */
  private static byte[] conwayTxOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** A block: one valid tx spending {@code (spendTxid, 0)} and creating {@code newTxOut}. */
  private static ConwayBlockBody spendAndCreate(byte[] spendTxid, byte[] newTxOut) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(spendTxid)
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeEncoded(newTxOut)
            .toByteArray();
    Transaction tx =
        new Transaction(new byte[0], List.of(new Transaction.Input(spendTxid, 0)), List.of(), 0);
    return new ConwayBlockBody(
        List.of(new ConwayBlockBody.BlockTransaction(tx, body, null, null, null, true)));
  }

  private static byte[] bodyTxId(ConwayBlockBody block) {
    return ConwayTx.txId(block.transactions().get(0).bodyBytes());
  }

  /** A {@code GetUTxOByTxIn} query for exactly two inputs. */
  private static byte[] txInQuery2(byte[] txidA, long ixA, byte[] txidB, long ixB) {
    return new CborWriter()
        .writeTag(258)
        .writeArrayHeader(2)
        .writeArrayHeader(2)
        .writeBytes(txidA)
        .writeUInt(ixA)
        .writeArrayHeader(2)
        .writeBytes(txidB)
        .writeUInt(ixB)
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
      r.skipValue(); // the TxIn key
      r.skipValue(); // the TxOut value
      entries++;
    }
    return entries;
  }

  @Test
  void rollbackToBelowFrontierNeverServesAMidRestoreMix(@TempDir Path dir) throws Exception {
    byte[] txidA = txId(0xAA);
    LedgerPoint basePoint = new LedgerPoint(100, hashFor(100));
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(
                        new RawUtxoStore.Entry(
                            txidA, 0, conwayTxOut(enterpriseAddr(0xAA), 5_000_000)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm impl = new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 3, 1, null);
      // 101 spends A creating X; 102 spends X creating O102; 103..105 extend the chain. With a
      // window of 3, 101 and 102 fold (frontier at 102) while 103..105 stay volatile.
      ConwayBlockBody b101 = spendAndCreate(txidA, conwayTxOut(enterpriseAddr(0x11), 9_500_000));
      byte[] txidX = bodyTxId(b101);
      impl.apply(new LedgerPoint(101, hashFor(101)), b101);
      ConwayBlockBody b102 = spendAndCreate(txidX, conwayTxOut(enterpriseAddr(0x22), 9_400_000));
      byte[] txid102 = bodyTxId(b102);
      impl.apply(new LedgerPoint(102, hashFor(102)), b102);
      byte[] prev = txid102;
      for (int slot = 103; slot <= 105; slot++) {
        ConwayBlockBody b = spendAndCreate(prev, conwayTxOut(enterpriseAddr(slot), 9_000_000));
        prev = bodyTxId(b);
        impl.apply(new LedgerPoint(slot, hashFor(slot)), b);
      }
      assertEquals(102, impl.resumePoint().slot(), "101 and 102 folded — frontier at 102");

      // X: absent at the tip (spent by folded 102), live at 101 (created by 101).
      // O102: absent at the tip (spent by volatile 103), absent at 101 (created by 102).
      // A truncated-head + unrestored-settled mix answers {O102}: neither pre ({}) nor post ({X}).
      byte[] query = txInQuery2(txidX, 0, txid102, 0);
      byte[] pre = impl.byTxIn(query);
      assertEquals(0, mapSize(pre), "precondition: X and O102 are both spent at the tip");

      // Widen the restore window deterministically: the first replayed key parks the rollback
      // thread mid-restore while the reader hammers byTxIn.
      CountDownLatch restoreStarted = new CountDownLatch(1);
      impl.restoreReplayKeyHookForTest =
          () -> {
            if (restoreStarted.getCount() > 0) {
              restoreStarted.countDown();
              try {
                Thread.sleep(300);
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
              }
            }
          };

      List<byte[]> seen = Collections.synchronizedList(new ArrayList<>());
      AtomicBoolean done = new AtomicBoolean(false);
      Thread reader =
          new Thread(
              () -> {
                while (!done.get()) {
                  seen.add(impl.byTxIn(query));
                }
              });
      reader.setDaemon(true);
      reader.start();
      try {
        impl.rollbackTo(new LedgerPoint(101, hashFor(101)));
      } finally {
        done.set(true);
      }
      reader.join(10_000);
      assertFalse(reader.isAlive(), "the reader thread must terminate after the rollback");
      impl.restoreReplayKeyHookForTest = null;

      byte[] post = impl.byTxIn(query);
      assertEquals(1, mapSize(post), "postcondition: only X is live after rolling back to 101");

      assertFalse(seen.isEmpty(), "the reader must have sampled during the rollback");
      for (byte[] answer : seen) {
        assertTrue(
            Arrays.equals(answer, pre) || Arrays.equals(answer, post),
            "mid-restore byTxIn served a torn mix: neither the pre-rollback nor the"
                + " post-rollback answer");
      }
    }
  }
}
