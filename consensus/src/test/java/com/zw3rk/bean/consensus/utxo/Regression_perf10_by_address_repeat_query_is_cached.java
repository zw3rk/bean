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
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>{@code GetUTxOByAddress} scanned the entire UTxO store on every query.</b>
 *
 * <p>The 2026-08-28 profile of the magic-164 producer under a transaction flood put {@code
 * SnapshotUtxoLsm.byAddress} at ~31% of application CPU — the single largest consumer, ahead of the
 * mempool paths — because the flood client polls its own addresses while the store is scanned end
 * to end each time, with a per-entry LSM tombstone lookup on top.
 *
 * <p>A by-address index is a deliberately deferred design item (the method's own javadoc, ADR-0011 /
 * ADR-0022 L3), and this is not it. It is the cheap half: the answer cannot change while the store
 * has not changed, so a repeat of the same query between two applied blocks is served from the last
 * result instead of rescanned. That is exactly the polling-client shape that produced the profile.
 *
 * <p>What must hold: a query after ANY mutation — apply, rollback, realign, resume — must rescan.
 * Serving a stale UTxO set to a wallet is worse than any amount of CPU.
 */
final class Regression_perf10_by_address_repeat_query_is_cached {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final int BASE_ENTRIES = 20_000;
  private static final int REPEATS = 50;

  /** Pre-fix each repeat re-scanned 20k entries, allocating an AddrKey and more per entry. */
  private static final long BUDGET_BYTES_PER_REPEAT = 8 * 1024;

  @Test
  @DisplayName("(-) repeating a by-address query without a mutation must not rescan the store")
  void repeatQueryBetweenBlocksIsServedFromTheLastResult(@TempDir Path dir) throws Exception {
    byte[] wanted = enterpriseAddr(0xAA);
    List<RawUtxoStore.Entry> entries = new ArrayList<>();
    for (int i = 0; i < BASE_ENTRIES; i++) {
      // One matching output; the rest are noise the scan has to walk past.
      entries.add(
          new RawUtxoStore.Entry(
              txId(i), 0, conwayTxOut(i == 0 ? wanted : enterpriseAddr(0xBB), 5_000_000)));
    }
    entries.sort((a, b) -> Arrays.compareUnsigned(a.txId(), b.txId()));
    try (RawUtxoStore base = RawUtxoStore.build(dir.resolve("base"), entries.iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(null, 0, base, overlay, new LedgerPoint(50, new byte[32]), 2160, null);
      byte[] query = addrQuery(wanted);
      assertEquals(1, mapSize(utxo.byAddress(query)), "warm the cache");

      long before = allocatedBytes();
      for (int i = 0; i < REPEATS; i++) {
        assertEquals(1, mapSize(utxo.byAddress(query)), "same answer each repeat");
      }
      long perRepeat = (allocatedBytes() - before) / REPEATS;

      assertTrue(
          perRepeat < BUDGET_BYTES_PER_REPEAT,
          "repeating a by-address query over a "
              + BASE_ENTRIES
              + "-entry store allocated "
              + perRepeat
              + " bytes; budget is "
              + BUDGET_BYTES_PER_REPEAT);
    }
  }

  @Test
  @DisplayName("(+) a mutation invalidates the answer — apply and rollback both rescan")
  void anAppliedBlockAndARollbackBothInvalidate(@TempDir Path dir) throws Exception {
    byte[] addrA = enterpriseAddr(0xAA);
    byte[] addrCC = enterpriseAddr(0xCC);
    byte[] txidA = txId(0xAA);
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(new RawUtxoStore.Entry(txidA, 0, conwayTxOut(addrA, 5_000_000))).iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      LedgerPoint basePoint = new LedgerPoint(50, new byte[32]);
      SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 2160, null);

      byte[] qA = addrQuery(addrA);
      byte[] qCC = addrQuery(addrCC);
      assertEquals(1, mapSize(utxo.byAddress(qA)), "A funded before");
      assertEquals(0, mapSize(utxo.byAddress(qCC)), "CC empty before");

      utxo.apply(new LedgerPoint(100, new byte[] {1}), spendAndCreate(txidA, conwayTxOut(addrCC, 1_000_000)));

      // Both cached answers are now wrong; both must be recomputed.
      assertEquals(0, mapSize(utxo.byAddress(qA)), "A spent by the applied block");
      assertEquals(1, mapSize(utxo.byAddress(qCC)), "CC created by the applied block");

      utxo.rollbackTo(basePoint);

      assertEquals(1, mapSize(utxo.byAddress(qA)), "A restored by the rollback");
      assertEquals(0, mapSize(utxo.byAddress(qCC)), "CC undone by the rollback");
    }
  }

  @Test
  @DisplayName("(+) a different address set is not served the previous set's answer")
  void aDifferentQueryIsNotServedTheCachedAnswer(@TempDir Path dir) throws Exception {
    byte[] addrA = enterpriseAddr(0xAA);
    byte[] addrB = enterpriseAddr(0xBB);
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(new RawUtxoStore.Entry(txId(1), 0, conwayTxOut(addrA, 7_000_000)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(null, 0, base, overlay, new LedgerPoint(50, new byte[32]), 2160, null);
      for (int round = 0; round < 3; round++) {
        assertEquals(1, mapSize(utxo.byAddress(addrQuery(addrA))), "A has the output");
        assertEquals(0, mapSize(utxo.byAddress(addrQuery(addrB))), "B has none");
      }
    }
  }

  // ---- helpers (mirrors SnapshotUtxoLsmTest) ----------------------------------------------------

  private static long allocatedBytes() {
    var bean = ManagementFactory.getThreadMXBean();
    Assumptions.assumeTrue(
        bean instanceof com.sun.management.ThreadMXBean, "no allocation counters on this JVM");
    var sun = (com.sun.management.ThreadMXBean) bean;
    Assumptions.assumeTrue(sun.isThreadAllocatedMemorySupported(), "allocation counters disabled");
    sun.setThreadAllocatedMemoryEnabled(true);
    return sun.getThreadAllocatedBytes(Thread.currentThread().getId());
  }

  private static byte[] txId(int seed) {
    byte[] id = new byte[32];
    id[0] = (byte) (seed >>> 8);
    id[30] = (byte) (seed >>> 16);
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

  private static byte[] addrQuery(byte[] addr) {
    return new CborWriter().writeTag(258).writeArrayHeader(1).writeBytes(addr).toByteArray();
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
}
