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
 * ZD119: when a below-frontier restore throws part-way, the orphan head stays published over a
 * half-restored settled backing. The fence used to drop back to even regardless, so lock-free
 * readers were served that incoherent view. Now they are refused until a retried rollback replaces
 * the head, and the retry still restores the canonical state.
 */
class Regression_zd119_failed_restore_does_not_serve_the_half_restored_view {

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
  void aFailedRestoreRefusesReadersUntilTheRetrySucceeds(@TempDir Path dir) throws Exception {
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
      byte[] query = txInQuery2(txidX, 0, txid102, 0);
      assertEquals(0, mapSize(impl.byTxIn(query)), "precondition: X and O102 spent at the tip");

      int[] keysSeen = {0};
      impl.restoreReplayKeyHookForTest =
          () -> {
            if (++keysSeen[0] == 2) {
              throw new IllegalStateException("injected mid-restore failure");
            }
          };
      assertThrows(
          IllegalStateException.class, () -> impl.rollbackTo(new LedgerPoint(101, hashFor(101))));

      // (-) the half-restored view must not be served, by key or by address
      assertThrows(IllegalStateException.class, () -> impl.byTxIn(query));

      // (+) the retry restores the canonical slot-101 state and readers are served again
      impl.restoreReplayKeyHookForTest = null;
      impl.rollbackTo(new LedgerPoint(101, hashFor(101)));
      assertEquals(1, mapSize(impl.byTxIn(query)), "only X is live at 101");
    }
  }

  @Test
  void aSuccessfulRestoreNeverRefusesReaders(@TempDir Path dir) throws Exception {
    byte[] txidA = txId(0xAB);
    LedgerPoint basePoint = new LedgerPoint(100, hashFor(100));
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(
                        new RawUtxoStore.Entry(
                            txidA, 0, conwayTxOut(enterpriseAddr(0xAB), 5_000_000)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm impl = new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 3, 1, null);
      ConwayBlockBody b101 = spendAndCreate(txidA, conwayTxOut(enterpriseAddr(0x11), 9_500_000));
      impl.apply(new LedgerPoint(101, hashFor(101)), b101);
      assertEquals(0, mapSize(impl.byTxIn(txInQuery2(txidA, 0, txidA, 1))));
      impl.rollbackTo(basePoint);
      assertEquals(1, mapSize(impl.byTxIn(txInQuery2(txidA, 0, txidA, 1))));
    }
  }
}
