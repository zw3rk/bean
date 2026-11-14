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
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>Offline reproduction of the 2026-11-14 LSQ collapse shape</b> on the darwin-2 Leios producer:
 * 142 flood wallets each asked {@code GetUTxOByAddress} for their own address at once, every answer
 * a full UTxO scan behind one single-flight gate.
 *
 * <p>The harness lays out a genesis net the way magic-164 has it — a tiny snapshot-less base and
 * {@code bean.lsq.harness.entries} post-genesis outputs (default 100k; pass {@code
 * -Dzw3rk.test.jvmArgs=-Dbean.lsq.harness.entries=2000000} for a production-like size) in the
 * overlay's flushed runs, {@code bean.lsq.harness.wallets} wallets (default 142) owning {@link
 * #PER_WALLET} outputs each — then releases one virtual thread per wallet against the store
 * together and reports how many scans ran and how long the whole round took ({@code LSQ-HARNESS}
 * line on stdout).
 */
final class Regression_lsq_byaddress_collapse_harness {

  static final int PER_WALLET = 3;
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  static int entries() {
    return Integer.getInteger("bean.lsq.harness.entries", 100_000);
  }

  static int wallets() {
    return Integer.getInteger("bean.lsq.harness.wallets", 142);
  }

  @Test
  @DisplayName("harness: every wallet's concurrent by-address query is answered correctly")
  void concurrentDistinctAddressQueries(@TempDir Path dir) throws Exception {
    int n = entries();
    int wallets = wallets();
    try (RawUtxoStore base = RawUtxoStore.build(dir.resolve("base"), genesisEntries());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      fillOverlay(overlay, n, wallets);
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, 0, base, overlay, new LedgerPoint(50, new byte[32]), 2160, null);
      long singleScanMs = warmSingleScanMillis(utxo);

      ByAddressScanMetrics.Stats before = utxo.byAddressStats();
      CountDownLatch go = new CountDownLatch(1);
      List<Future<Integer>> answers = new ArrayList<>();
      long wallStart;
      try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
        for (int w = 0; w < wallets; w++) {
          byte[] q = addrQuery(walletAddr(w));
          answers.add(
              pool.submit(
                  () -> {
                    go.await();
                    return mapSize(utxo.byAddress(q));
                  }));
        }
        wallStart = System.nanoTime();
        go.countDown();
        for (Future<Integer> f : answers) {
          assertEquals(PER_WALLET, f.get(), "each wallet sees exactly its own outputs");
        }
      }
      long wallMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - wallStart);
      ByAddressScanMetrics.Stats after = utxo.byAddressStats();
      System.out.printf(
          "LSQ-HARNESS mode=per-query entries=%d wallets=%d scans=%d wall=%dms single-scan=%dms"
              + " max-waiting=%d%n",
          n, wallets, after.scans() - before.scans(), wallMs, singleScanMs, after.maxWaiting());
    }
  }

  /**
   * Warm the scan path with three noise-address queries (distinct, so none is a cache hit) and
   * return the last one's wall time: a JIT-warm single full scan.
   */
  static long warmSingleScanMillis(SnapshotUtxoLsm utxo) {
    long ms = 0;
    for (int i = 0; i < 3; i++) {
      long t0 = System.nanoTime();
      utxo.byAddress(addrQuery(noiseAddr(i)));
      ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
    }
    return ms;
  }

  // ---- fixtures ---------------------------------------------------------------------------------

  /** The snapshot-less base of a genesis net (magic-164): a handful of genesis outputs. */
  static java.util.Iterator<RawUtxoStore.Entry> genesisEntries() {
    List<RawUtxoStore.Entry> entries = new ArrayList<>();
    for (int i = 0; i < 16; i++) {
      entries.add(
          new RawUtxoStore.Entry(txId(-1 - i), 0, conwayTxOut(noiseAddr(i), 1_000_000_000L)));
    }
    entries.sort((a, b) -> Arrays.compareUnsigned(a.txId(), b.txId()));
    return entries.iterator();
  }

  /**
   * {@code n} post-genesis outputs in the overlay's flushed runs — where a genesis net's live UTxO
   * actually lives — with wallet {@code w} owning {@link #PER_WALLET} spread ones.
   */
  static void fillOverlay(LsmUtxoStore overlay, int n, int wallets) throws java.io.IOException {
    int owned = wallets * PER_WALLET;
    int stride = Math.max(1, n / Math.max(1, owned));
    long slot = 60;
    for (int i = 0; i < n; i++) {
      int k = i / stride;
      byte[] addr = i % stride == 0 && k < owned ? walletAddr(k % wallets) : noiseAddr(i);
      overlay.put(txId(i), 0, conwayTxOut(addr, 2_000_000 + i), slot);
      if ((i + 1) % 250_000 == 0) {
        overlay.flush(slot++);
      }
    }
    overlay.flush(slot);
    overlay.compactFully();
  }

  static byte[] txId(int i) {
    byte[] id = new byte[32];
    // A cheap spread over the first bytes so the sorted order is not the insertion order.
    int h = i * 0x9E3779B1;
    id[0] = (byte) (h >>> 24);
    id[1] = (byte) (h >>> 16);
    id[28] = (byte) (i >>> 24);
    id[29] = (byte) (i >>> 16);
    id[30] = (byte) (i >>> 8);
    id[31] = (byte) i;
    return id;
  }

  /** A 57-byte base address (header 0x00) unique to wallet {@code w}. */
  static byte[] walletAddr(int w) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 57, (byte) 0x5A);
    a[1] = (byte) (w >>> 8);
    a[2] = (byte) w;
    return a;
  }

  /** Noise addresses: a few thousand distinct ones, never equal to a wallet's. */
  static byte[] noiseAddr(int i) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 57, (byte) 0x11);
    int k = i % 4096;
    a[1] = (byte) (k >>> 8);
    a[2] = (byte) k;
    return a;
  }

  static byte[] conwayTxOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  static byte[] addrQuery(byte[]... addrs) {
    CborWriter w = new CborWriter().writeTag(258).writeArrayHeader(addrs.length);
    for (byte[] a : addrs) {
      w.writeBytes(a);
    }
    return w.toByteArray();
  }

  static int mapSize(byte[] utxoMapCbor) {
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
