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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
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
  @DisplayName("harness: 142 concurrent by-address queries cost two scans, gone clients none")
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

      utxo.coalesceByAddressForTest(true);
      Round coalesced = round(utxo, wallets, 0);
      report("coalesced", n, wallets, singleScanMs, coalesced);
      assertTrue(coalesced.scans() <= 2, "N concurrent queries share at most two scans");

      // A third of the clients hang up while queued (the 300 s give-up): dropped, never scanned.
      Round gone = round(utxo, wallets, 3);
      report("coalesced+gone-clients", n, wallets, singleScanMs, gone);
      assertTrue(gone.scans() <= 2);
      // Every gone client's query is dropped — bar one the PERF-10 memo may answer without a scan
      // (the previous round's last answer).
      int goneClients = (wallets + 2) / 3;
      assertTrue(gone.abandoned() <= goneClients);
      assertTrue(
          gone.abandoned() + gone.cacheHits() >= goneClients, "gone clients dropped: " + gone);

      // The pre-fix cost: one scan per query (the kill switch keeps that path). Run last, on the
      // warmest JIT, so the comparison flatters the old path rather than the new one.
      utxo.coalesceByAddressForTest(false);
      Round perQuery = round(utxo, wallets, 0);
      report("per-query", n, wallets, singleScanMs, perQuery);
      assertTrue(perQuery.scans() >= wallets - 1, "one scan per query (one may hit the memo)");
    }
  }

  record Round(
      long scans, long wallMs, long abandoned, long cacheHits, long meanScanMs, int maxWaiting) {}

  /**
   * One round: every wallet asks for its own address at once. With {@code goneEvery > 0} every
   * {@code goneEvery}-th client reports its connection closed from the moment the round starts.
   *
   * <p>The round's first scan is held until every query is queued (or answered without the queue,
   * by the memo), so all of them arrive "while a scan runs", as on the producer. Releasing them on
   * one latch is not enough: on a starved host (2 vCPUs in CI; {@code -XX:ActiveProcessorCount=1}
   * reproduces it every time) a virtual thread often reaches the batcher only after the previous
   * scan ended, finds the queue empty and leads a scan of its own — up to one scan per query. A
   * query counts as queued the first time the batcher probes its client: that happens under the
   * batcher lock, right after the enqueue, while it is drained or while it waits behind a scan.
   */
  static Round round(SnapshotUtxoLsm utxo, int wallets, int goneEvery) throws Exception {
    ByAddressScanMetrics.Stats before = utxo.byAddressStats();
    CountDownLatch go = new CountDownLatch(1);
    AtomicBoolean started = new AtomicBoolean();
    CountDownLatch queued = new CountDownLatch(wallets);
    AtomicBoolean held = new AtomicBoolean();
    AtomicBoolean allQueued = new AtomicBoolean(true);
    List<Future<Integer>> answers = new ArrayList<>();
    long wallStart;
    utxo.byAddressScanHookForTest =
        () -> {
          if (held.compareAndSet(false, true)) { // the round's first scan only
            try {
              allQueued.set(queued.await(60, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
              allQueued.set(false);
              Thread.currentThread().interrupt();
            }
          }
        };
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int w = 0; w < wallets; w++) {
        byte[] q = addrQuery(walletAddr(w));
        boolean goes = goneEvery > 0 && w % goneEvery == 0;
        AtomicBoolean counted = new AtomicBoolean();
        Runnable queuedOnce =
            () -> {
              if (!counted.getAndSet(true)) {
                queued.countDown();
              }
            };
        BooleanSupplier open =
            () -> {
              queuedOnce.run();
              return !(goes && started.get());
            };
        answers.add(
            pool.submit(
                () -> {
                  go.await();
                  try {
                    return mapSize(utxo.byAddress(q, open));
                  } catch (ByAddressBatcher.QueryAbandonedException abandoned) {
                    return -1;
                  } finally {
                    queuedOnce.run(); // a memo hit never reaches the queue, so its probe never runs
                  }
                }));
      }
      wallStart = System.nanoTime();
      started.set(true);
      go.countDown();
      for (int w = 0; w < wallets; w++) {
        boolean goes = goneEvery > 0 && w % goneEvery == 0;
        int got = answers.get(w).get();
        if (!goes) {
          assertEquals(PER_WALLET, got, "each wallet sees exactly its own outputs");
        }
      }
    } finally {
      utxo.byAddressScanHookForTest = null;
    }
    assertTrue(allQueued.get(), "every query queued behind the round's first scan");
    long wallMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - wallStart);
    ByAddressScanMetrics.Stats after = utxo.byAddressStats();
    return new Round(
        after.scans() - before.scans(),
        wallMs,
        after.abandoned() - before.abandoned(),
        after.cacheHits() - before.cacheHits(),
        after.scans() == before.scans()
            ? 0
            : TimeUnit.NANOSECONDS.toMillis(
                (after.scanNanos() - before.scanNanos()) / (after.scans() - before.scans())),
        after.maxWaiting());
  }

  static void report(String mode, int n, int wallets, long singleScanMs, Round r) {
    System.out.printf(
        "LSQ-HARNESS mode=%s entries=%d wallets=%d scans=%d wall=%dms single-scan=%dms"
            + " mean-scan=%dms abandoned=%d memo-hits=%d max-waiting=%d%n",
        mode,
        n,
        wallets,
        r.scans(),
        r.wallMs(),
        singleScanMs,
        r.meanScanMs(),
        r.abandoned(),
        r.cacheHits(),
        r.maxWaiting());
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
