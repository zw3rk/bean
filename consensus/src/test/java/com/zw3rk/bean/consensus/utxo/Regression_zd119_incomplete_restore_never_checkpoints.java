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
 * Review of ZD119: after a failed below-frontier restore the backing is half-restored. A graceful
 * shutdown's persist() used to fold + flush it, write a checkpoint, and checkpoint() deleted the
 * restore marker, so the next open loaded the corrupted runs ungated. While the restore is
 * incomplete no durable settle may happen and the marker must survive, so the reopen takes the
 * constructor's marker path (discard overlay, restart from the base point).
 */
class Regression_zd119_incomplete_restore_never_checkpoints {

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

  /** Apply 101..105 as a spend chain starting at A (k=3, flushEvery=1: 101 and 102 settle). */
  private static void applyTwo(SnapshotUtxoLsm impl, byte[] txidA) {
    byte[] prev = txidA;
    for (int slot = 101; slot <= 105; slot++) {
      ConwayBlockBody b = spendAndCreate(prev, conwayTxOut(enterpriseAddr(slot), 9_000_000));
      prev = bodyTxId(b);
      impl.apply(new LedgerPoint(slot, hashFor(slot)), b);
    }
  }

  @Test
  void persistAfterAFailedRestoreKeepsTheMarkerAndTheReopenHeals(@TempDir Path dir)
      throws Exception {
    byte[] txidA = txId(0xAA);
    Path overlayDir = dir.resolve("overlay");
    Path pointFile = dir.resolve("overlay-point");
    Path marker = dir.resolve("overlay-point.restore");
    LedgerPoint basePoint = new LedgerPoint(100, hashFor(100));
    try (RawUtxoStore base =
        RawUtxoStore.build(
            dir.resolve("base"),
            List.of(new RawUtxoStore.Entry(txidA, 0, conwayTxOut(enterpriseAddr(0xAA), 5_000_000)))
                .iterator())) {
      LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK);
      SnapshotUtxoLsm impl =
          new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 3, 1, pointFile);
      applyTwo(impl, txidA);
      byte[] pointBytes = java.nio.file.Files.readAllBytes(pointFile);

      int[] keysSeen = {0};
      impl.restoreReplayKeyHookForTest =
          () -> {
            if (++keysSeen[0] == 2) {
              throw new IllegalStateException("injected mid-restore failure");
            }
          };
      assertThrows(
          IllegalStateException.class, () -> impl.rollbackTo(new LedgerPoint(101, hashFor(101))));
      assertTrue(impl.isRestoreIncomplete());
      assertTrue(java.nio.file.Files.exists(marker), "the restore marker is on disk");

      // The probe sequence: keep folding, then a graceful shutdown.
      impl.apply(
          new LedgerPoint(106, hashFor(106)),
          spendAndCreate(txId(0xAA), conwayTxOut(enterpriseAddr(0x33), 1_000_000)));
      impl.persistUpTo(Long.MAX_VALUE);
      impl.persist();
      impl.checkpointResume(new LedgerPoint(106, hashFor(106)), true);

      assertTrue(
          java.nio.file.Files.exists(marker),
          "no durable settle may drop the marker while the restore is incomplete");
      assertArrayEquals(
          pointBytes,
          java.nio.file.Files.readAllBytes(pointFile),
          "the half-restored state must not be checkpointed");
      overlay.close();

      LsmUtxoStore reopened = LsmUtxoStore.open(overlayDir, BPK);
      SnapshotUtxoLsm resumed =
          new SnapshotUtxoLsm(null, 0, base, reopened, basePoint, 3, 1, pointFile);
      assertEquals(basePoint, resumed.resumePoint(), "the reopen heals to the base point");
      assertFalse(resumed.isRestoreIncomplete());
      assertEquals(
          1,
          mapSize(resumed.byTxIn(txInQuery2(txidA, 0, txidA, 1))),
          "pristine overlay: the base UTxO is live again");
      reopened.close();
    }
  }

  @Test
  void aHealthyStorePersistsAndResumesAndDropsNoMarker(@TempDir Path dir) throws Exception {
    byte[] txidA = txId(0xAB);
    Path overlayDir = dir.resolve("overlay");
    Path pointFile = dir.resolve("overlay-point");
    LedgerPoint basePoint = new LedgerPoint(100, hashFor(100));
    try (RawUtxoStore base =
        RawUtxoStore.build(
            dir.resolve("base"),
            List.of(new RawUtxoStore.Entry(txidA, 0, conwayTxOut(enterpriseAddr(0xAB), 5_000_000)))
                .iterator())) {
      LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK);
      SnapshotUtxoLsm impl =
          new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 3, 1, pointFile);
      applyTwo(impl, txidA);
      assertFalse(impl.isRestoreIncomplete());
      impl.persist();
      overlay.close();
      LsmUtxoStore reopened = LsmUtxoStore.open(overlayDir, BPK);
      SnapshotUtxoLsm resumed =
          new SnapshotUtxoLsm(null, 0, base, reopened, basePoint, 3, 1, pointFile);
      assertEquals(105, resumed.resumePoint().slot(), "a healthy persist resumes at the tip");
      reopened.close();
    }
  }
}
