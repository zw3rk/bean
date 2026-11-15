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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import com.zw3rk.bean.ledger.conway.StockTxOut;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import com.zw3rk.bean.storage.UtxoLookup;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * <b>The 2026-11-14 LSQ collapse fix: concurrent {@code GetUTxOByAddress} queries share scans, and
 * a query whose client has gone never starts one.</b>
 *
 * <p>142 flood wallets each asked for their own address; every answer was a ~5.5 s full scan behind
 * one gate, so a round took ~13 min while the clients gave up after 300 s and reconnected — and the
 * node went on scanning for clients that were long gone. Pins: a batched answer is byte-identical
 * to the lone answer (and to an independent reference), limit failures included, per request; N
 * concurrent queries cost at most two scans (one per query with the kill switch); a closed client's
 * query is dropped without a scan; the PERF-10 memo and the T118 restore fence still hold.
 */
final class Regression_lsq_byaddress_coalesced_scans {

  private static final HexFormat HEX = HexFormat.of();
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final int NET = 0;
  private static final int LARGE = 64 * 1024 * 1024;
  // Real MemPack TxOuts captured from a Preview snapshot (as SnapshotUtxoLsmDifferentialTest).
  private static final byte[] TAG0 =
      HEX.parseHex("001d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01");
  private static final byte[] TAG2 =
      HEX.parseHex(
          "02015691d68ad87582fc89b9ac43fd0227cfa4108efb791b9987b290a9ba"
              + "85b06c5a4edd9c1b857a1b55106ee40191bb091025984a9d01000000f68597d600c99f00");

  // ---- equivalence ------------------------------------------------------------------------------

  @ParameterizedTest(name = "seed {0}")
  @ValueSource(ints = {1, 2, 3, 4, 5, 6})
  @DisplayName("(+) a batched answer is the lone answer and the reference, limit failures included")
  void batchedAnswersAreTheLoneAnswers(int seed, @TempDir Path dir) throws Exception {
    boolean withTables = seed % 2 == 0; // both base branches: MemPack tables and a genesis base
    byte[] tag0 = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG0), NET);
    byte[] tag2 = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG2), NET);
    Map<Transaction.Input, byte[]> ref = new HashMap<>();
    List<RawUtxoStore.Entry> baseEntries = new ArrayList<>();
    if (withTables) {
      baseEntries.add(new RawUtxoStore.Entry(fill(0xAA), 0, tag0));
      baseEntries.add(new RawUtxoStore.Entry(fill(0xBB), 1, tag2));
    } else {
      for (int i = 0; i < 24; i++) {
        baseEntries.add(
            new RawUtxoStore.Entry(txId(9000 + i), 0, conwayTxOut(addr(i % 9), 3_000_000 + i)));
      }
      baseEntries.sort((a, b) -> Arrays.compareUnsigned(a.txId(), b.txId()));
    }
    for (RawUtxoStore.Entry e : baseEntries) {
      ref.put(new Transaction.Input(e.txId(), e.ix()), e.value());
    }
    List<byte[]> pool = new ArrayList<>();
    for (int i = 0; i < 30; i++) {
      pool.add(addr(i)); // 0..19 get funded below; 20..29 stay empty
    }
    pool.add(addressOf(tag0));
    pool.add(addressOf(tag2));

    Path tables = withTables ? writeTables(dir) : null;
    try (RawUtxoStore base = RawUtxoStore.build(dir.resolve("base"), baseEntries.iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      // k=6, flush every 3: blocks fold into the overlay runs while a volatile window remains.
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              tables, NET, base, overlay, new LedgerPoint(100, hash(0)), 6, 3, null);
      Random rnd = new Random(seed);
      for (int blk = 1; blk <= 48; blk++) {
        List<Transaction.Input> live = new ArrayList<>(ref.keySet());
        live.sort(Transaction.Input::compareTo);
        Transaction.Input spend = live.get(rnd.nextInt(live.size()));
        List<byte[]> outs = new ArrayList<>();
        for (int i = 0, n = 1 + rnd.nextInt(3); i < n; i++) {
          outs.add(conwayTxOut(addr(rnd.nextInt(20)), 1_000_000L + rnd.nextInt(900_000)));
        }
        ConwayBlockBody body = block(List.of(spend), outs, blk);
        utxo.apply(new LedgerPoint(100 + blk, hash(blk)), body);
        applyToReference(ref, body);

        if (blk % 4 == 0) {
          checkOneBatch(utxo, ref, pool, rnd, "seed " + seed + " block " + blk);
        }
      }
    }
  }

  private static void checkOneBatch(
      SnapshotUtxoLsm utxo,
      Map<Transaction.Input, byte[]> ref,
      List<byte[]> pool,
      Random rnd,
      String when) {
    int n = 1 + rnd.nextInt(14);
    List<byte[]> queries = new ArrayList<>();
    List<Integer> limits = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      if (i > 0 && rnd.nextInt(5) == 0) {
        queries.add(queries.get(rnd.nextInt(i))); // the same set twice in one batch
      } else {
        List<byte[]> set = new ArrayList<>();
        for (int j = 0, m = 1 + rnd.nextInt(5); j < m; j++) {
          set.add(pool.get(rnd.nextInt(pool.size())));
        }
        queries.add(addrQuery(set));
      }
      // Mostly roomy; sometimes tight enough that some answers overflow mid-scan.
      limits.add(rnd.nextInt(3) == 0 ? 40 + rnd.nextInt(700) : LARGE);
    }
    List<Object> batched = utxo.byAddressBatchForTest(queries, limits);
    for (int i = 0; i < n; i++) {
      Object lone;
      try {
        lone = utxo.byAddress(queries.get(i), limits.get(i));
      } catch (SnapshotUtxoLsm.UtxoQueryLimitExceededException over) {
        lone = over;
      }
      String what = when + " request " + i + "/" + n + " limit " + limits.get(i);
      if (lone instanceof byte[] loneBytes) {
        assertInstanceOf(byte[].class, batched.get(i), "batched failed, lone answered: " + what);
        assertArrayEquals(loneBytes, (byte[]) batched.get(i), "batched != lone: " + what);
        assertEquals(
            reference(ref, queries.get(i)), decode(loneBytes), "lone != reference: " + what);
      } else {
        assertInstanceOf(
            SnapshotUtxoLsm.UtxoQueryLimitExceededException.class,
            batched.get(i),
            "lone over the limit, batched not: " + what);
      }
    }
  }

  @Test
  @DisplayName("(-) maxBytes is per request: a tight request fails, its roomy twin is answered")
  void maxBytesIsPerRequest(@TempDir Path dir) throws Exception {
    List<RawUtxoStore.Entry> entries = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      entries.add(new RawUtxoStore.Entry(txId(i), 0, conwayTxOut(addr(1), 2_000_000 + i)));
    }
    entries.sort((a, b) -> Arrays.compareUnsigned(a.txId(), b.txId()));
    try (RawUtxoStore base = RawUtxoStore.build(dir.resolve("base"), entries.iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, 0, base, overlay, new LedgerPoint(50, new byte[32]), 2160, null);
      byte[] q1 = addrQuery(List.of(addr(1)));
      byte[] qEmpty = addrQuery(List.of(addr(2)));
      byte[] lone = utxo.byAddress(q1, LARGE);
      assertEquals(6, decode(lone).size());

      List<Object> out =
          utxo.byAddressBatchForTest(List.of(q1, q1, qEmpty), List.of(64, LARGE, 64));
      assertInstanceOf(SnapshotUtxoLsm.UtxoQueryLimitExceededException.class, out.get(0));
      assertArrayEquals(lone, (byte[]) out.get(1), "the roomy twin gets the whole answer");
      assertArrayEquals(new byte[] {(byte) 0xA0}, (byte[]) out.get(2), "an empty answer fits");
      assertThrows(
          SnapshotUtxoLsm.UtxoQueryLimitExceededException.class, () -> utxo.byAddress(q1, 64));

      List<Object> allOver = utxo.byAddressBatchForTest(List.of(q1, q1), List.of(64, 100));
      assertInstanceOf(SnapshotUtxoLsm.UtxoQueryLimitExceededException.class, allOver.get(0));
      assertInstanceOf(SnapshotUtxoLsm.UtxoQueryLimitExceededException.class, allOver.get(1));
    }
  }

  // ---- coalescing -------------------------------------------------------------------------------

  @ParameterizedTest(name = "coalesce={0}")
  @ValueSource(booleans = {true, false})
  @DisplayName(
      "(-) N concurrent distinct queries cost at most two scans (one each when switched off)")
  void concurrentQueriesShareScans(boolean coalesce, @TempDir Path dir) throws Exception {
    int wallets = 40;
    try (Fixture f = Fixture.open(dir, wallets)) {
      SnapshotUtxoLsm utxo = f.utxo;
      utxo.coalesceByAddressForTest(coalesce);
      CountDownLatch firstScan = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      utxo.byAddressScanHookForTest = stallFirstScan(firstScan, release);
      long scansBefore = utxo.byAddressStats().scans();
      try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
        List<Future<byte[]>> answers = new ArrayList<>();
        answers.add(pool.submit(() -> utxo.byAddress(addrQuery(List.of(addr(0))))));
        assertTrue(firstScan.await(10, TimeUnit.SECONDS), "the first scan started");
        CountDownLatch queued = new CountDownLatch(wallets - 1);
        for (int w = 1; w < wallets; w++) {
          byte[] q = addrQuery(List.of(addr(w)));
          BooleanSupplier probe = queued(queued);
          answers.add(pool.submit(() -> utxo.byAddress(q, probe)));
        }
        assertTrue(queued.await(20, TimeUnit.SECONDS), "all queued behind the stalled scan");
        release.countDown();
        for (int w = 0; w < wallets; w++) {
          assertEquals(Fixture.owned(w), decode(answers.get(w).get()).size(), "wallet " + w);
        }
      }
      long scans = utxo.byAddressStats().scans() - scansBefore;
      if (coalesce) {
        assertEquals(2, scans, "the stalled scan plus ONE scan for the 39 that queued behind it");
      } else {
        assertEquals(wallets, scans, "kill switch: one scan per query");
      }
    }
  }

  // ---- dead work --------------------------------------------------------------------------------

  @Test
  @DisplayName("(-) a query whose client has closed never starts a scan")
  void closedClientsNeverScan(@TempDir Path dir) throws Exception {
    int waiting = 20;
    try (Fixture f = Fixture.open(dir, waiting + 1)) {
      SnapshotUtxoLsm utxo = f.utxo;
      long scans0 = utxo.byAddressStats().scans();
      assertThrows(
          ByAddressBatcher.QueryAbandonedException.class,
          () -> utxo.byAddress(addrQuery(List.of(addr(3))), () -> false));
      assertEquals(scans0, utxo.byAddressStats().scans(), "a closed client's query: no scan");

      CountDownLatch firstScan = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      utxo.byAddressScanHookForTest = stallFirstScan(firstScan, release);
      List<AtomicBoolean> open = new ArrayList<>();
      try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
        Future<byte[]> leader = pool.submit(() -> utxo.byAddress(addrQuery(List.of(addr(0)))));
        assertTrue(firstScan.await(10, TimeUnit.SECONDS));
        List<Future<byte[]>> answers = new ArrayList<>();
        CountDownLatch queued = new CountDownLatch(waiting);
        for (int w = 1; w <= waiting; w++) {
          AtomicBoolean isOpen = new AtomicBoolean(true);
          open.add(isOpen);
          byte[] q = addrQuery(List.of(addr(w)));
          BooleanSupplier probe = queued(queued, isOpen::get);
          answers.add(pool.submit(() -> utxo.byAddress(q, probe)));
        }
        assertTrue(queued.await(20, TimeUnit.SECONDS), "all queued behind the stalled scan");
        for (int i = 0; i < waiting; i += 2) {
          open.get(i).set(false); // every other client hangs up while queued
        }
        long abandoned0 = utxo.byAddressStats().abandoned();
        release.countDown();
        assertEquals(Fixture.owned(0), decode(leader.get()).size());
        for (int i = 0; i < waiting; i++) {
          if (i % 2 == 0) {
            ExecutionException e = assertThrows(ExecutionException.class, answers.get(i)::get);
            assertInstanceOf(ByAddressBatcher.QueryAbandonedException.class, e.getCause());
          } else {
            assertEquals(Fixture.owned(i + 1), decode(answers.get(i).get()).size());
          }
        }
        assertEquals(waiting / 2, utxo.byAddressStats().abandoned() - abandoned0);
      }
      assertEquals(scans0 + 2, utxo.byAddressStats().scans(), "stalled scan + one for the open");

      // Every queued client gone: the next scan never runs at all.
      CountDownLatch firstScan2 = new CountDownLatch(1);
      CountDownLatch release2 = new CountDownLatch(1);
      utxo.byAddressScanHookForTest = stallFirstScan(firstScan2, release2);
      AtomicBoolean gone = new AtomicBoolean(true);
      try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
        // Addresses never asked before: none can be the PERF-10 memo of the previous phase.
        Future<byte[]> leader = pool.submit(() -> utxo.byAddress(addrQuery(List.of(addr(40)))));
        assertTrue(firstScan2.await(10, TimeUnit.SECONDS));
        List<Future<byte[]>> dead = new ArrayList<>();
        for (int w = 41; w < 47; w++) {
          byte[] q = addrQuery(List.of(addr(w)));
          dead.add(pool.submit(() -> utxo.byAddress(q, gone::get)));
        }
        awaitWaiting(utxo, 7);
        gone.set(false);
        long before = utxo.byAddressStats().scans();
        release2.countDown();
        leader.get();
        for (Future<byte[]> d : dead) {
          ExecutionException e = assertThrows(ExecutionException.class, d::get);
          assertInstanceOf(ByAddressBatcher.QueryAbandonedException.class, e.getCause());
        }
        assertEquals(before + 1, utxo.byAddressStats().scans(), "only the stalled scan finished");
      }
    }
  }

  @Test
  @DisplayName("(-) an interrupted waiter leaves the queue without a scan and keeps its interrupt")
  void interruptedWaiterLeavesTheQueue(@TempDir Path dir) throws Exception {
    try (Fixture f = Fixture.open(dir, 4)) {
      SnapshotUtxoLsm utxo = f.utxo;
      CountDownLatch firstScan = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      utxo.byAddressScanHookForTest = stallFirstScan(firstScan, release);
      try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
        Future<byte[]> leader = pool.submit(() -> utxo.byAddress(addrQuery(List.of(addr(0)))));
        assertTrue(firstScan.await(10, TimeUnit.SECONDS));
        AtomicBoolean interruptKept = new AtomicBoolean();
        AtomicInteger outcome = new AtomicInteger();
        Thread waiter =
            Thread.ofVirtual()
                .start(
                    () -> {
                      try {
                        utxo.byAddress(addrQuery(List.of(addr(1))));
                        outcome.set(1);
                      } catch (ByAddressBatcher.QueryAbandonedException expected) {
                        outcome.set(2);
                        interruptKept.set(Thread.currentThread().isInterrupted());
                      }
                    });
        awaitWaiting(utxo, 2);
        long scans = utxo.byAddressStats().scans();
        waiter.interrupt();
        waiter.join(10_000);
        assertEquals(2, outcome.get(), "the interrupted waiter is abandoned");
        assertTrue(interruptKept.get(), "its interrupt status is restored");
        release.countDown();
        leader.get();
        assertEquals(scans + 1, utxo.byAddressStats().scans(), "no scan for the interrupted one");
      }
    }
  }

  // ---- review N2-N4 -----------------------------------------------------------------------------

  @Test
  @DisplayName("(-) N2: a batch never holds more than one answer's budget; the rest roll over")
  void aBatchHoldsAtMostOneAnswerBudget(@TempDir Path dir) throws Exception {
    byte[] heavy = addr(7);
    List<RawUtxoStore.Entry> entries = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      entries.add(new RawUtxoStore.Entry(txId(i), 0, conwayTxOut(heavy, 2_000_000 + i)));
    }
    entries.sort((a, b) -> Arrays.compareUnsigned(a.txId(), b.txId()));
    try (RawUtxoStore base = RawUtxoStore.build(dir.resolve("base"), entries.iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, 0, base, overlay, new LedgerPoint(50, new byte[32]), 2160, null);
      byte[] q = addrQuery(List.of(heavy));
      byte[] lone = utxo.byAddress(q, LARGE);
      int limit = 1000; // one answer (~750 B charged) fits, two do not
      AtomicInteger passes = new AtomicInteger();
      utxo.byAddressScanHookForTest = passes::incrementAndGet;
      List<Object> out = utxo.byAddressBatchForTest(List.of(q, q, q), List.of(limit, limit, limit));
      utxo.byAddressScanHookForTest = null;
      for (Object o : out) {
        assertArrayEquals(lone, (byte[]) o, "a deferred request still gets the lone answer");
      }
      ByAddressScanMetrics.Stats s1 = utxo.byAddressStats();
      assertEquals(3, passes.get(), "one heavy answer per scan");
      assertTrue(s1.maxBatchCharged() <= limit, "charged at once: " + s1.maxBatchCharged());

      // Through the queue: three heavy queries behind a stalled scan are each answered, one per
      // scan, without ever holding two answers at once.
      CountDownLatch firstScan = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      utxo.byAddressScanHookForTest = stallFirstScan(firstScan, release);
      long scans = utxo.byAddressStats().scans();
      long deferred = utxo.byAddressStats().deferred();
      try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
        Future<byte[]> leader = pool.submit(() -> utxo.byAddress(addrQuery(List.of(addr(8)))));
        assertTrue(firstScan.await(10, TimeUnit.SECONDS));
        List<Future<byte[]>> heavies = new ArrayList<>();
        CountDownLatch queued = new CountDownLatch(3);
        for (int i = 0; i < 3; i++) {
          // distinct CBOR (a duplicate address in the set) so no memo hit short-cuts a scan
          List<byte[]> set = new ArrayList<>();
          for (int k = 0; k <= i + 1; k++) { // 2..4 copies: never the memoised 1-copy query
            set.add(heavy);
          }
          byte[] qi = addrQuery(set);
          BooleanSupplier probe = queued(queued);
          heavies.add(pool.submit(() -> utxo.byAddress(qi, limit, probe)));
        }
        assertTrue(queued.await(20, TimeUnit.SECONDS), "all queued behind the stalled scan");
        release.countDown();
        leader.get();
        for (Future<byte[]> h : heavies) {
          assertArrayEquals(lone, h.get());
        }
      }
      assertEquals(scans + 4, utxo.byAddressStats().scans(), "stalled scan + one per heavy");
      assertEquals(deferred + 3, utxo.byAddressStats().deferred(), "2 deferred, then 1");
      assertTrue(utxo.byAddressStats().maxBatchCharged() <= limit);
    }
  }

  @Test
  @DisplayName("(-) N7: a deferred request goes back AHEAD of newcomers, so it cannot starve")
  void aDeferredRequestIsServedBeforeLaterArrivals(@TempDir Path dir) throws Exception {
    byte[] heavy = addr(7);
    List<RawUtxoStore.Entry> entries = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      entries.add(new RawUtxoStore.Entry(txId(i), 0, conwayTxOut(heavy, 2_000_000 + i)));
    }
    entries.sort((a, b) -> Arrays.compareUnsigned(a.txId(), b.txId()));
    try (RawUtxoStore base = RawUtxoStore.build(dir.resolve("base"), entries.iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, 0, base, overlay, new LedgerPoint(50, new byte[32]), 2160, null);
      int limit = 1000; // one heavy answer (~750 B charged) per scan
      // Distinct CBOR per query (1, 2, 3 copies of the address) so no memo hit skips a scan.
      byte[] h1 = addrQuery(List.of(heavy));
      byte[] h2 = addrQuery(List.of(heavy, heavy));
      byte[] n1 = addrQuery(List.of(heavy, heavy, heavy));
      byte[] lone = utxo.byAddress(addrQuery(List.of(heavy, heavy, heavy, heavy)), LARGE);
      AtomicInteger finished = new AtomicInteger();
      AtomicInteger pass = new AtomicInteger();
      CountDownLatch firstScan = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      // Each query's probe trips its latch once it is queued ({@link #queued}). The waiting() gauge
      // is no substitute: with the stalled leader still leaving as pass 2 started, the newcomer's
      // arrival left it at "before", so "before + 1" was never reached (CI, 2 vCPUs).
      CountDownLatch h1Queued = new CountDownLatch(1);
      CountDownLatch h2Queued = new CountDownLatch(1);
      CountDownLatch n1Queued = new CountDownLatch(1);
      long scans0 = utxo.byAddressStats().scans();
      long deferred0 = utxo.byAddressStats().deferred();
      try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
        List<Future<Integer>> newcomer = new ArrayList<>();
        utxo.byAddressScanHookForTest =
            () -> {
              int p = pass.incrementAndGet();
              try {
                if (p == 1) { // the stalled leader's scan: H1 and H2 queue behind it
                  firstScan.countDown();
                  assertTrue(release.await(30, TimeUnit.SECONDS));
                } else if (p == 2) { // the scan that defers H2: a heavy newcomer queues now
                  newcomer.add(
                      pool.submit(
                          () -> {
                            assertArrayEquals(lone, utxo.byAddress(n1, limit, queued(n1Queued)));
                            return finished.incrementAndGet();
                          }));
                  assertTrue(n1Queued.await(20, TimeUnit.SECONDS), "the newcomer queued mid-scan");
                } else {
                  // Pass p answers one request; the one pass p-1 answered has recorded its finish
                  // first, so `finished` is the serving order, not its callers' wake-up race.
                  awaitFinished(finished, p - 2);
                }
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            };
        Future<byte[]> leader = pool.submit(() -> utxo.byAddress(addrQuery(List.of(addr(8)))));
        assertTrue(firstScan.await(10, TimeUnit.SECONDS));
        Future<Integer> first =
            pool.submit(
                () -> {
                  assertArrayEquals(lone, utxo.byAddress(h1, limit, queued(h1Queued)));
                  return finished.incrementAndGet();
                });
        assertTrue(h1Queued.await(20, TimeUnit.SECONDS), "H1 queued behind the stalled scan");
        Future<Integer> second =
            pool.submit(
                () -> {
                  assertArrayEquals(lone, utxo.byAddress(h2, limit, queued(h2Queued)));
                  return finished.incrementAndGet();
                });
        assertTrue(h2Queued.await(20, TimeUnit.SECONDS), "H2 queued behind H1");
        release.countDown();
        leader.get();
        int h1Done = first.get(20, TimeUnit.SECONDS);
        int h2Done = second.get(20, TimeUnit.SECONDS);
        int n1Done = newcomer.get(0).get(20, TimeUnit.SECONDS);
        assertTrue(h1Done < h2Done, "H1 heads the first batch");
        assertTrue(
            h2Done < n1Done, "deferred H2 must be served before the later newcomer (addFirst)");
      }
      // The scenario really ran: stalled scan, [H1, H2] deferring H2, [H2, N1] deferring N1, [N1].
      assertEquals(scans0 + 4, utxo.byAddressStats().scans(), "one scan per heavy answer");
      assertEquals(deferred0 + 2, utxo.byAddressStats().deferred(), "H2 once, then N1 once");
      utxo.byAddressScanHookForTest = null;
    }
  }

  @Test
  @DisplayName("(-) N3: an output that cannot be converted fails only the queries that wanted it")
  void anUnconvertibleOutputFailsOnlyItsOwners(@TempDir Path dir) throws Exception {
    byte[] poison = Arrays.copyOf(TAG0, 31); // tag, length, address — and no value
    MemorySegment poisonSeg = MemorySegment.ofArray(poison);
    byte[] poisonAddr = MemPackTxOut.addressOf(poisonSeg, NET);
    assertTrue(poisonAddr != null && poisonAddr.length == 29, "precondition: address readable");
    assertThrows(RuntimeException.class, () -> MemPackTxOut.toConwayTxOut(poisonSeg, NET));
    byte[] goodAddr = addressOf(MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG2), NET));

    CborWriter w = new CborWriter().writeArrayHeader(1).writeMapHeader(2);
    w.writeBytes(memPackTxIn(0xAA, 0)).writeBytes(poison);
    w.writeBytes(memPackTxIn(0xBB, 1)).writeBytes(TAG2);
    Path tables = dir.resolve("tables");
    Files.write(tables, w.toByteArray());
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(
                        new RawUtxoStore.Entry(
                            fill(0xBB),
                            1,
                            MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG2), NET)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              tables, NET, base, overlay, new LedgerPoint(100, hash(0)), 6, 3, null);
      byte[] qPoison = addrQuery(List.of(poisonAddr));
      byte[] qGood = addrQuery(List.of(goodAddr));
      byte[] lone = utxo.byAddress(qGood, LARGE);
      assertEquals(1, decode(lone).size());
      assertThrows(RuntimeException.class, () -> utxo.byAddress(qPoison, LARGE), "lone fails");

      List<Object> out =
          utxo.byAddressBatchForTest(
              List.of(qPoison, qGood, qPoison), List.of(LARGE, LARGE, LARGE));
      assertInstanceOf(RuntimeException.class, out.get(0));
      assertArrayEquals(lone, (byte[]) out.get(1), "the co-batched query is still answered");
      assertInstanceOf(RuntimeException.class, out.get(2));
    }
  }

  @Test
  @DisplayName("(-) N4: a probe that throws an Error abandons only its own query")
  void aThrowingProbeAbandonsOnlyItsOwnQuery(@TempDir Path dir) throws Exception {
    try (Fixture f = Fixture.open(dir, 4)) {
      SnapshotUtxoLsm utxo = f.utxo;
      CountDownLatch firstScan = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      utxo.byAddressScanHookForTest = stallFirstScan(firstScan, release);
      long scans = utxo.byAddressStats().scans();
      try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
        Future<byte[]> leader = pool.submit(() -> utxo.byAddress(addrQuery(List.of(addr(0)))));
        assertTrue(firstScan.await(10, TimeUnit.SECONDS));
        AtomicBoolean armed = new AtomicBoolean();
        Future<byte[]> broken =
            pool.submit(
                () ->
                    utxo.byAddress(
                        addrQuery(List.of(addr(1))),
                        () -> {
                          if (armed.get()) {
                            throw new StackOverflowError("probe");
                          }
                          return true;
                        }));
        Future<byte[]> healthy = pool.submit(() -> utxo.byAddress(addrQuery(List.of(addr(2)))));
        awaitWaiting(utxo, 3);
        armed.set(true);
        release.countDown();
        leader.get();
        ExecutionException e = assertThrows(ExecutionException.class, broken::get);
        assertInstanceOf(ByAddressBatcher.QueryAbandonedException.class, e.getCause());
        assertInstanceOf(StackOverflowError.class, e.getCause().getCause());
        assertEquals(Fixture.owned(2), decode(healthy.get()).size(), "the other query is served");
      }
      assertEquals(scans + 2, utxo.byAddressStats().scans());
    }
  }

  // ---- PERF-10 memo / generation ----------------------------------------------------------------

  @Test
  @DisplayName("(+) a batch memoises one answer; a mutation landing mid-scan stores none")
  void memoAndGenerationAcrossBatches(@TempDir Path dir) throws Exception {
    try (Fixture f = Fixture.open(dir, 8)) {
      SnapshotUtxoLsm utxo = f.utxo;
      byte[] q = addrQuery(List.of(addr(2)));
      utxo.byAddress(q);
      ByAddressScanMetrics.Stats s0 = utxo.byAddressStats();
      utxo.byAddress(q);
      ByAddressScanMetrics.Stats s1 = utxo.byAddressStats();
      assertEquals(s0.scans(), s1.scans(), "repeat served from the memo");
      assertEquals(s0.cacheHits() + 1, s1.cacheHits());

      // A block lands while the scan for q2 runs: the answer is served, but not memoised.
      byte[] q2 = addrQuery(List.of(addr(3)));
      AtomicBoolean once = new AtomicBoolean(true);
      utxo.byAddressScanHookForTest =
          () -> {
            if (once.getAndSet(false)) {
              utxo.apply(
                  new LedgerPoint(60, hash(60)),
                  block(List.of(), List.of(conwayTxOut(addr(3), 7_000_000)), 60));
            }
          };
      utxo.byAddress(q2);
      utxo.byAddressScanHookForTest = null;
      long scans = utxo.byAddressStats().scans();
      byte[] again = utxo.byAddress(q2);
      assertEquals(scans + 1, utxo.byAddressStats().scans(), "no memo across a mid-scan mutation");
      assertEquals(Fixture.owned(3) + 1, decode(again).size(), "the rescan sees the new output");
    }
  }

  // ---- T118 restore fence -----------------------------------------------------------------------

  @Test
  @DisplayName("(-) batched by-address scans racing a below-frontier restore are never torn")
  void batchedScansNeverServeAMidRestoreMix(@TempDir Path dir) throws Exception {
    byte[] txidA = txId(0xAA);
    LedgerPoint basePoint = new LedgerPoint(100, hash(100));
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(new RawUtxoStore.Entry(txidA, 0, conwayTxOut(addr(0xAA), 5_000_000)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm impl = new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 3, 1, null);
      ConwayBlockBody b101 = spendOne(txidA, conwayTxOut(addr(0x11), 9_500_000));
      byte[] prev = ConwayTx.txId(b101.transactions().get(0).bodyBytes());
      impl.apply(new LedgerPoint(101, hash(101)), b101);
      for (int slot = 102; slot <= 105; slot++) {
        ConwayBlockBody b = spendOne(prev, conwayTxOut(addr(slot), 9_000_000));
        prev = ConwayTx.txId(b.transactions().get(0).bodyBytes());
        impl.apply(new LedgerPoint(slot, hash(slot)), b);
      }
      assertEquals(102, impl.resumePoint().slot(), "101 and 102 folded - frontier at 102");

      // Pre-rollback {out105} live, post-rollback {X}; a torn scan serves both or neither.
      int readers = 4;
      List<byte[]> queries = new ArrayList<>();
      List<byte[]> pre = new ArrayList<>();
      for (int i = 0; i < readers; i++) {
        queries.add(addrQuery(List.of(addr(0x11), addr(105), addr(200 + i))));
        pre.add(impl.byAddress(queries.get(i)));
      }
      CountDownLatch parked = new CountDownLatch(1);
      impl.restoreReplayKeyHookForTest =
          () -> {
            if (parked.getCount() > 0) {
              parked.countDown();
              try {
                Thread.sleep(300);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            }
          };
      AtomicBoolean done = new AtomicBoolean();
      List<List<byte[]>> seen = new ArrayList<>();
      List<Thread> threads = new ArrayList<>();
      for (int i = 0; i < readers; i++) {
        List<byte[]> mine = Collections.synchronizedList(new ArrayList<>());
        seen.add(mine);
        byte[] q = queries.get(i);
        threads.add(
            Thread.ofPlatform()
                .daemon()
                .start(
                    () -> {
                      while (!done.get()) {
                        mine.add(impl.byAddress(q));
                      }
                    }));
      }
      try {
        impl.rollbackTo(new LedgerPoint(101, hash(101)));
      } finally {
        done.set(true);
      }
      for (Thread t : threads) {
        t.join(10_000);
        assertFalse(t.isAlive());
      }
      impl.restoreReplayKeyHookForTest = null;
      for (int i = 0; i < readers; i++) {
        byte[] post = impl.byAddress(queries.get(i));
        assertFalse(Arrays.equals(pre.get(i), post), "precondition: the rollback changes it");
        assertFalse(seen.get(i).isEmpty(), "reader " + i + " sampled during the restore");
        for (byte[] answer : seen.get(i)) {
          assertTrue(
              Arrays.equals(answer, pre.get(i)) || Arrays.equals(answer, post),
              "reader " + i + " was served a torn by-address answer");
        }
      }
    }
  }

  // ---- fixtures ---------------------------------------------------------------------------------

  /** A genesis-layout store where wallet {@code w} owns {@link #owned} outputs in the overlay. */
  private static final class Fixture implements AutoCloseable {
    final RawUtxoStore base;
    final LsmUtxoStore overlay;
    final SnapshotUtxoLsm utxo;

    private Fixture(RawUtxoStore base, LsmUtxoStore overlay) {
      this.base = base;
      this.overlay = overlay;
      this.utxo =
          new SnapshotUtxoLsm(
              null, 0, base, overlay, new LedgerPoint(50, new byte[32]), 2160, null);
    }

    static int owned(int w) {
      return 1 + w % 3;
    }

    static Fixture open(Path dir, int wallets) throws Exception {
      RawUtxoStore base =
          RawUtxoStore.build(
              dir.resolve("base"),
              List.of(new RawUtxoStore.Entry(txId(77_777), 0, conwayTxOut(addr(250), 9)))
                  .iterator());
      LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK);
      int id = 0;
      for (int w = 0; w < wallets; w++) {
        for (int k = 0; k < owned(w); k++) {
          overlay.put(txId(id++), 0, conwayTxOut(addr(w), 2_000_000 + k), 40);
        }
      }
      for (int i = 0; i < 2_000; i++) {
        overlay.put(txId(id++), 0, conwayTxOut(addr(240 + i % 8), 1_500_000), 40);
      }
      overlay.flush(40);
      return new Fixture(base, overlay);
    }

    @Override
    public void close() {
      overlay.close();
      base.close();
    }
  }

  private static Runnable stallFirstScan(CountDownLatch started, CountDownLatch release) {
    AtomicBoolean first = new AtomicBoolean(true);
    return () -> {
      if (first.getAndSet(false)) {
        started.countDown();
        try {
          assertTrue(release.await(30, TimeUnit.SECONDS), "the test releases the stalled scan");
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    };
  }

  /**
   * A client probe that counts {@code queued} down once, the first time it runs: the batcher first
   * probes a query under its lock right after enqueueing it, so the latch counts queued queries.
   * (The {@code waiting()} gauge does not: it counts a caller from before it enqueues — the backlog
   * warning is written in between — until after it has left.)
   */
  private static BooleanSupplier queued(CountDownLatch queued) {
    return queued(queued, () -> true);
  }

  /** {@link #queued(CountDownLatch)}, answering with {@code open}. */
  private static BooleanSupplier queued(CountDownLatch queued, BooleanSupplier open) {
    AtomicBoolean counted = new AtomicBoolean();
    return () -> {
      if (!counted.getAndSet(true)) {
        queued.countDown();
      }
      return open.getAsBoolean();
    };
  }

  /** Spin until {@code n} queries have recorded their finish. */
  private static void awaitFinished(AtomicInteger finished, int n) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (finished.get() < n) {
      assertTrue(System.nanoTime() < deadline, "finished: " + finished.get() + " of " + n);
      Thread.sleep(1);
    }
  }

  /** Spin until {@code n} callers wait (the stalled leader included). */
  private static void awaitWaiting(SnapshotUtxoLsm utxo, int n) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (utxo.byAddressStats().waiting() < n) {
      assertTrue(System.nanoTime() < deadline, "callers queued: " + utxo.byAddressStats());
      Thread.sleep(5);
    }
  }

  private static void applyToReference(Map<Transaction.Input, byte[]> ref, ConwayBlockBody body) {
    UtxoBlockDiff.of(body)
        .forEach(
            (k, v) -> {
              Transaction.Input in = new Transaction.Input(k.txId(), k.ix());
              if (v instanceof UtxoLookup.Present p) {
                ref.put(in, p.value());
              } else {
                ref.remove(in);
              }
            });
  }

  /** The reference answer for a query: hex(txid#ix) -> hex(stock-encoded output). */
  private static Map<String, String> reference(Map<Transaction.Input, byte[]> ref, byte[] query) {
    List<byte[]> wanted = decodeAddressQuery(query);
    Map<String, String> out = new TreeMap<>();
    ref.forEach(
        (in, txOut) -> {
          byte[] a = addressOf(txOut);
          for (byte[] w : wanted) {
            if (Arrays.equals(a, w)) {
              out.put(
                  HEX.formatHex(in.txIdReadOnly()) + "#" + in.index(),
                  HEX.formatHex(StockTxOut.encode(txOut)));
              break;
            }
          }
        });
    return out;
  }

  private static Map<String, String> decode(byte[] utxoMap) {
    Map<String, String> out = new TreeMap<>();
    CborReader r = new CborReader(MemorySegment.ofArray(utxoMap));
    long n = r.readMapHeader();
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      r.readArrayHeader();
      String key =
          HEX.formatHex(r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
      long ix = r.readUInt();
      out.put(
          key + "#" + ix,
          HEX.formatHex(r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE)));
    }
    return out;
  }

  private static List<byte[]> decodeAddressQuery(byte[] query) {
    CborReader r = new CborReader(MemorySegment.ofArray(query));
    r.readTag();
    long n = r.readArrayHeader();
    List<byte[]> out = new ArrayList<>();
    for (long i = 0; i < n; i++) {
      out.add(r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
    }
    return out;
  }

  /** The address of a Conway TxOut (map form {@code {0: addr, …}}). */
  private static byte[] addressOf(byte[] txOut) {
    CborReader r = new CborReader(MemorySegment.ofArray(txOut));
    long n = r.readMapHeader();
    for (long i = 0; i < n; i++) {
      if (r.readUInt() == 0) {
        return r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
      }
      r.skipValue();
    }
    throw new IllegalArgumentException("no address");
  }

  private static Path writeTables(Path dir) throws Exception {
    CborWriter w = new CborWriter().writeArrayHeader(1).writeMapHeader(2);
    w.writeBytes(memPackTxIn(0xAA, 0)).writeBytes(TAG0);
    w.writeBytes(memPackTxIn(0xBB, 1)).writeBytes(TAG2);
    Path tables = dir.resolve("tables");
    Files.write(tables, w.toByteArray());
    return tables;
  }

  private static byte[] memPackTxIn(int fill, int ix) {
    byte[] key = new byte[34];
    Arrays.fill(key, 0, 32, (byte) fill);
    key[32] = (byte) (ix >>> 8);
    key[33] = (byte) ix;
    return key;
  }

  private static byte[] fill(int b) {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) b);
    return id;
  }

  private static byte[] txId(int i) {
    byte[] id = new byte[32];
    id[0] = (byte) 0x5C;
    id[28] = (byte) (i >>> 24);
    id[29] = (byte) (i >>> 16);
    id[30] = (byte) (i >>> 8);
    id[31] = (byte) i;
    return id;
  }

  private static byte[] hash(long seed) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (seed >>> (8 * i));
    }
    h[31] = 0x42;
    return h;
  }

  /** A 29-byte enterprise address unique to {@code n}. */
  private static byte[] addr(int n) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) 0x33);
    a[1] = (byte) (n >>> 8);
    a[2] = (byte) n;
    return a;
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

  private static byte[] addrQuery(List<byte[]> addrs) {
    CborWriter w = new CborWriter().writeTag(258).writeArrayHeader(addrs.size());
    for (byte[] a : addrs) {
      w.writeBytes(a);
    }
    return w.toByteArray();
  }

  /** One tx spending {@code spends} and creating {@code outs}; {@code nonce} keeps txids unique. */
  private static ConwayBlockBody block(
      List<Transaction.Input> spends, List<byte[]> outs, int nonce) {
    CborWriter w = new CborWriter().writeMapHeader(3).writeUInt(0).writeArrayHeader(spends.size());
    for (Transaction.Input s : spends) {
      w.writeArrayHeader(2).writeBytes(s.txId()).writeUInt(s.index());
    }
    w.writeUInt(1).writeArrayHeader(outs.size());
    for (byte[] o : outs) {
      w.writeEncoded(o);
    }
    w.writeUInt(2).writeUInt(nonce); // the fee field, varied so every body has its own txid
    byte[] body = w.toByteArray();
    Transaction tx = new Transaction(new byte[0], spends, List.of(), 0);
    return new ConwayBlockBody(
        List.of(new ConwayBlockBody.BlockTransaction(tx, body, null, null, null, true)));
  }

  private static ConwayBlockBody spendOne(byte[] spendTxid, byte[] newTxOut) {
    return block(List.of(new Transaction.Input(spendTxid, 0)), List.of(newTxOut), 0);
  }
}
