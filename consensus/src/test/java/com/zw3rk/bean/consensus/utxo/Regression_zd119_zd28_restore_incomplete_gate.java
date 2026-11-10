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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD119/ZD28 nits: the "restore incomplete" gate is a boolean raised only once the settled backing
 * has been mutated (a restore-intent marker failure must not raise it), covers by-address reads,
 * is cleared only by a successful below-frontier restore or a reset, and is raised by a failed
 * reset truncate.
 */
class Regression_zd119_zd28_restore_incomplete_gate {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final byte[] ADDR_X = enterpriseAddr(0x11);

  private static byte[] hashFor(int seed) {
    byte[] h = new byte[32];
    h[0] = (byte) seed;
    h[31] = (byte) (seed * 31 + 7);
    return h;
  }

  private static byte[] enterpriseAddr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static byte[] txOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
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

  private static byte[] bodyTxId(ConwayBlockBody b) {
    return ConwayTx.txId(b.transactions().get(0).bodyBytes());
  }

  private static byte[] addrQuery(byte[] addr) {
    return new CborWriter().writeTag(258).writeArrayHeader(1).writeBytes(addr).toByteArray();
  }

  private static int mapSize(byte[] cbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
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

  /** Base A@100; slot 101 spends A into ADDR_X, 102..105 chain on. Settled frontier is > 101. */
  private static SnapshotUtxoLsm chain(Path dir, RawUtxoStore base, LsmUtxoStore overlay, Path pf) {
    SnapshotUtxoLsm impl =
        new SnapshotUtxoLsm(null, 0, base, overlay, new LedgerPoint(100, hashFor(100)), 3, 1, pf);
    byte[] prev = new byte[32];
    prev[0] = (byte) 0xAA;
    prev[31] = (byte) 0xAA;
    for (int slot = 101; slot <= 105; slot++) {
      byte[] addr = slot == 101 ? ADDR_X : enterpriseAddr(slot);
      ConwayBlockBody b = spendAndCreate(prev, txOut(addr, 9));
      prev = bodyTxId(b);
      impl.apply(new LedgerPoint(slot, hashFor(slot)), b);
    }
    return impl;
  }

  private static RawUtxoStore baseStore(Path dir) throws Exception {
    byte[] id = new byte[32];
    id[0] = (byte) 0xAA;
    id[31] = (byte) 0xAA;
    return RawUtxoStore.build(
        dir.resolve("base"),
        List.of(new RawUtxoStore.Entry(id, 0, txOut(enterpriseAddr(0xAA), 5_000_000))).iterator());
  }

  private static void failOnce(SnapshotUtxoLsm impl, LedgerPoint to) {
    int[] seen = {0};
    impl.restoreReplayKeyHookForTest =
        () -> {
          if (++seen[0] == 2) {
            throw new IllegalStateException("injected");
          }
        };
    assertThrows(IllegalStateException.class, () -> impl.rollbackTo(to));
    impl.restoreReplayKeyHookForTest = null;
  }

  @Test
  void failedRestoreRefusesByAddressAndOnlyASuccessfulRestoreClearsIt(@TempDir Path dir)
      throws Exception {
    LedgerPoint p101 = new LedgerPoint(101, hashFor(101));
    try (RawUtxoStore base = baseStore(dir);
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm impl = chain(dir, base, overlay, null);
      failOnce(impl, p101);
      assertThrows(IllegalStateException.class, () -> impl.byAddress(addrQuery(ADDR_X)));
      impl.rollbackTo(p101); // the retry succeeds through the below-frontier path
      assertEquals(1, mapSize(impl.byAddress(addrQuery(ADDR_X))), "ADDR_X output live at 101");
    }
  }

  @Test
  void aSuccessfulBelowFrontierRestoreNeverRefuses(@TempDir Path dir) throws Exception {
    try (RawUtxoStore base = baseStore(dir);
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm impl = chain(dir, base, overlay, null);
      impl.rollbackTo(new LedgerPoint(101, hashFor(101)));
      assertEquals(1, mapSize(impl.byAddress(addrQuery(ADDR_X))));
    }
  }

  @Test
  void aMarkerWriteFailureDoesNotGateReaders(@TempDir Path dir) throws Exception {
    Path pf = dir.resolve("overlay-point");
    try (RawUtxoStore base = baseStore(dir);
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm impl = chain(dir, base, overlay, pf);
      LedgerPoint p101 = new LedgerPoint(101, hashFor(101));
      // A non-empty directory squats on the marker path: the atomic publish cannot replace it.
      Path marker = dir.resolve("overlay-point.restore");
      Files.createDirectories(marker);
      Files.writeString(marker.resolve("x"), "x");
      assertThrows(RuntimeException.class, () -> impl.rollbackTo(p101));
      // nothing was mutated: the pre-rollback view is intact and still served
      assertEquals(0, mapSize(impl.byAddress(addrQuery(ADDR_X))), "ADDR_X spent at tip");
      Files.delete(marker.resolve("x"));
      Files.delete(marker);
      impl.rollbackTo(p101); // the retry then restores normally
      assertEquals(1, mapSize(impl.byAddress(addrQuery(ADDR_X))), "ADDR_X live at 101");
    }
  }

  @Test
  void resetClearsAFailedRestoreGate(@TempDir Path dir) throws Exception {
    try (RawUtxoStore base = baseStore(dir);
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm impl = chain(dir, base, overlay, null);
      failOnce(impl, new LedgerPoint(101, hashFor(101)));
      impl.reset(new LedgerPoint(100, hashFor(100)));
      assertEquals(0, mapSize(impl.byAddress(addrQuery(ADDR_X))));
    }
  }

  @Test
  void aFailedResetTruncateGatesReaders(@TempDir Path dir) throws Exception {
    try (RawUtxoStore base = baseStore(dir);
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm impl = chain(dir, base, overlay, null);
      overlay.close(); // truncate on a closed store throws
      assertThrows(RuntimeException.class, () -> impl.reset(new LedgerPoint(100, hashFor(100))));
      assertThrows(IllegalStateException.class, () -> impl.byAddress(addrQuery(ADDR_X)));
    }
  }
}
