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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ConsensusConstants;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A MONITOR pin is the volatile handle only. Lookups still fall through to the live settled store,
 * so a queue that lags past k judges later spends and reports a false divergence. The queue is
 * bounded in blocks under k, and a pin whose settled frontier has moved is counted stale instead.
 */
final class Regression_ws33_stale_monitor_pin {

  private static final byte[] SEED_TXID = filled(32, 0x0A);
  private static final byte[] SCRIPT_ADDR = enterpriseAddress(0x70, 0x0C);

  @Test
  void aFlushedPinIsCountedStaleAndNotJudged(@TempDir java.nio.file.Path dir) throws Exception {
    byte[] txid = filled(32, 0x11);
    LedgerPoint base = new LedgerPoint(100, hash(1));
    try (RawUtxoStore raw =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(
                        new RawUtxoStore.Entry(
                            txid, 0, conwayTxOut(enterpriseAddress(0x60, 0x11), 5_000_000)))
                    .iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      // Flush as soon as the window exceeds 2, so a handful of blocks moves the frontier.
      SnapshotUtxoLsm lsm = new SnapshotUtxoLsm(null, 0, raw, overlay, base, 2, 1, null);
      lsm.apply(point(101), new ConwayBlockBody(List.of()));
      lsm.apply(point(102), new ConwayBlockBody(List.of()));
      lsm.apply(point(103), new ConwayBlockBody(List.of()));
      LedgerPoint parent = lsm.currentPoint();
      assertTrue(
          lsm.settledFrontierSlot() < parent.slot(),
          "the pin is taken while the settled frontier is still behind the parent");

      BlockValidator validator = new BlockValidator(lsm.liveView(), null, -1);
      validator.setParentUtxoPin(lsm::pinnedLiveView);
      validator.setParentPinClock(lsm::parentPinStale);
      MultiPeerBranchLedgerGate gate =
          MultiPeerBranchLedgerGate.configure(
              validator, MultiPeerBranchLedgerGate.Mode.MONITOR, false);
      assertNotNull(gate);
      // This body diverges if it is judged (output exceeds the input). A stale pin must not say so.
      byte[] block = conwayBlockWith(200, txBody(SEED_TXID, 0, SCRIPT_ADDR, 9_000_000, 100_000));
      Object capture = gate.captureForMonitor(parent, true, List.of(fork(200, block)));
      assertNotNull(capture);
      lsm.apply(point(104), new ConwayBlockBody(List.of()));
      lsm.apply(point(105), new ConwayBlockBody(List.of()));
      lsm.apply(point(106), new ConwayBlockBody(List.of()));
      assertTrue(
          lsm.settledFrontierSlot() > parent.slot(),
          "the settled frontier has advanced past the pinned parent");
      try {
        gate.enqueueMonitor(capture);
        assertTrue(gate.awaitMonitor(Duration.ofSeconds(10)));
        assertEquals(1, gate.monitorStale(), MultiPeerBranchLedgerGate.MONITOR_STALE);
        assertEquals(0, gate.divergentBranches(), "a stale pin is not reported as a divergence");
        assertEquals(0, gate.unavailableBranches());
      } finally {
        gate.close();
      }
    }
  }

  /**
   * WS33 stale-pin review, follow-at-tip finding: a 656-block follow-at-tip measurement (a bounded
   * async backlog against the real ~500-block flush cadence) found the old {@code flushEpoch}
   * clause alone marked 109/656 blocks (~17%) stale though the settled frontier never reached their
   * pin — a flush of layers strictly BELOW the pin cannot change what the pinned view answers,
   * since the pinned handle still holds those layers and the flushed content is the same bytes.
   * This test drives exactly that: a flush settles points older than the pin while the frontier
   * stays behind it, and proves both that {@code parentPinStale} says "not stale" and that the
   * pinned view's answer for an untouched key is unchanged by the flush.
   */
  @Test
  void aFlushBelowThePinDoesNotMarkItStaleAndAnswersStayCorrect(@TempDir java.nio.file.Path dir)
      throws Exception {
    byte[] txid = filled(32, 0x22);
    Transaction.Input seedInput = new Transaction.Input(txid, 0);
    LedgerPoint base = new LedgerPoint(200, hash(2));
    try (RawUtxoStore raw =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(
                        new RawUtxoStore.Entry(
                            txid, 0, conwayTxOut(enterpriseAddress(0x60, 0x22), 7_000_000)))
                    .iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      // maxHistory=4, flushEvery=2: small, exact numbers so the fold boundaries are predictable.
      SnapshotUtxoLsm lsm = new SnapshotUtxoLsm(null, 0, raw, overlay, base, 4, 2, null);
      for (int slot = 201; slot <= 205; slot++) {
        lsm.apply(point(slot), new ConwayBlockBody(List.of()));
      }
      // 5 applies over maxHistory=4 settle once (folds the oldest, 201); the pin sits at the
      // newest.
      LedgerPoint parent = lsm.currentPoint();
      assertEquals(205, parent.slot());
      long frontierBeforeSecondFlush = lsm.settledFrontierSlot();
      assertEquals(201, frontierBeforeSecondFlush);

      java.util.function.BooleanSupplier pinStale = lsm.parentPinStale(parent);
      Map<Transaction.Input, UtxoEntry> pinned = lsm.pinnedLiveView();
      UtxoEntry before = pinned.get(seedInput);
      assertNotNull(before, "the pin sees the seeded UTxO through the settled backing");

      // Two more applies settle again (folds 202 and 203) — strictly BELOW the pin at 205 — without
      // the frontier reaching, let alone passing, the pin.
      lsm.apply(point(206), new ConwayBlockBody(List.of()));
      lsm.apply(point(207), new ConwayBlockBody(List.of()));
      long frontierAfterSecondFlush = lsm.settledFrontierSlot();
      assertTrue(frontierAfterSecondFlush > frontierBeforeSecondFlush, "a real flush happened");
      assertTrue(
          frontierAfterSecondFlush < parent.slot(),
          "but strictly below the pinned parent — this is the below-the-pin case");

      assertFalse(
          pinStale.getAsBoolean(),
          "a flush of layers below the pin must not mark it stale (K-KPARAM / WS33 stale-pin"
              + " review)");
      assertEquals(
          before,
          pinned.get(seedInput),
          "the pinned view's answer for an untouched key is unchanged by a flush below it");
    }
  }

  @Test
  void queueDropsOnceTheBlockBudgetIsReached() throws Exception {
    int budget = MultiPeerBranchLedgerGate.MONITOR_QUEUE_BLOCK_BUDGET;
    assertTrue(budget < ConsensusConstants.MAINNET_SECURITY_PARAM_K);
    assertEquals(ConsensusConstants.MAINNET_SECURITY_PARAM_K / 4, budget);
    int chunk = 512;
    assertTrue(chunk <= budget, "one max fetch chunk still fits");
    assertTrue(chunk * 2 > budget, "two max fetch chunks are already past k/4");

    CountDownLatch release = new CountDownLatch(1);
    AtomicReference<String> judgeThread = new AtomicReference<>();
    BlockValidator validator = new BlockValidator(blocking(release, judgeThread), null, -1);
    MultiPeerBranchLedgerGate gate =
        MultiPeerBranchLedgerGate.configure(
            validator, MultiPeerBranchLedgerGate.Mode.MONITOR, false);
    assertNotNull(gate);
    byte[] raw = conwayBlockWith(3, txBody(SEED_TXID, 0, SCRIPT_ADDR, 9_000_000, 100_000));
    try {
      gate.enqueueMonitor(gate.captureForMonitor(null, true, List.of(fork(3, raw))));
      long deadline = System.nanoTime() + 2_000_000_000L;
      while (judgeThread.get() == null && System.nanoTime() < deadline) {
        Thread.onSpinWait();
      }
      assertNotNull(
          judgeThread.get(), "the worker must take the first chunk before the queue fills");
      gate.enqueueMonitor(gate.captureForMonitor(null, true, copies(4, chunk)));
      assertEquals(
          0, gate.monitorDropped(), "the first 512-block chunk is inside the block budget");
      gate.enqueueMonitor(gate.captureForMonitor(null, true, copies(5, chunk)));
      assertEquals(
          chunk, gate.monitorDropped(), "the second 512-block chunk is dropped and counted");
    } finally {
      release.countDown();
      gate.close();
    }
  }

  /**
   * WS33 stale-pin review: mainnet k/4 (540, {@link
   * MultiPeerBranchLedgerGate#MONITOR_QUEUE_BLOCK_BUDGET}) exceeds preview's WHOLE k (432), so a
   * gate installed for preview must bound its queue to preview's k/4 (108), not mainnet's — else
   * the queue could hold more than the entire volatile window on that network.
   */
  @Test
  void queueBudgetUsesTheConfiguredNetworkKNotMainnets() throws Exception {
    int previewBudget = SecurityParam.PREVIEW_SECURITY_PARAM_K / 4;
    assertEquals(108, previewBudget);
    assertTrue(
        previewBudget < MultiPeerBranchLedgerGate.MONITOR_QUEUE_BLOCK_BUDGET,
        "preview's budget must be tighter than the mainnet-defaulted constant");

    CountDownLatch release = new CountDownLatch(1);
    AtomicReference<String> judgeThread = new AtomicReference<>();
    BlockValidator validator = new BlockValidator(blocking(release, judgeThread), null, -1);
    MultiPeerBranchLedgerGate gate =
        MultiPeerBranchLedgerGate.configure(
            validator,
            MultiPeerBranchLedgerGate.Mode.MONITOR,
            false,
            null,
            SecurityParam.PREVIEW_SECURITY_PARAM_K);
    assertNotNull(gate);
    assertEquals(
        previewBudget,
        gate.monitorQueueBlockBudget(),
        "the installed gate's queue budget is THIS network's k/4");
    byte[] raw = conwayBlockWith(3, txBody(SEED_TXID, 0, SCRIPT_ADDR, 9_000_000, 100_000));
    try {
      gate.enqueueMonitor(gate.captureForMonitor(null, true, List.of(fork(3, raw))));
      long deadline = System.nanoTime() + 2_000_000_000L;
      while (judgeThread.get() == null && System.nanoTime() < deadline) {
        Thread.onSpinWait();
      }
      assertNotNull(
          judgeThread.get(), "the worker must take the first block before the queue fills");
      int chunk = 60;
      assertTrue(chunk <= previewBudget, "one 60-block chunk still fits preview's budget");
      assertTrue(
          chunk * 2 > previewBudget,
          "two 60-block chunks exceed preview's k/4 (108) though not mainnet's (540)");
      gate.enqueueMonitor(gate.captureForMonitor(null, true, copies(4, chunk)));
      assertEquals(0, gate.monitorDropped(), "the first 60-block chunk is inside preview's budget");
      gate.enqueueMonitor(gate.captureForMonitor(null, true, copies(5, chunk)));
      assertEquals(
          chunk,
          gate.monitorDropped(),
          "the second chunk is dropped under preview's tighter budget, not mainnet's");
    } finally {
      release.countDown();
      gate.close();
    }
  }

  /**
   * K-KPARAM / WS33 stale-pin review, RewardHistory finding: {@code
   * BlockValidator.parentPinStaleAt} is what {@link MultiPeerBranchLedgerGate} reads to decide
   * {@link MultiPeerBranchLedgerGate#MONITOR_STALE}, and it must reflect EITHER bounded-retention
   * structure {@code captureParentFork} pins — the UTxO clock ({@link
   * BlockValidator#setParentPinClock}) and the reward/cert-history clock ({@link
   * BlockValidator#setRewardHistoryClock}) — not just one. Package-private access exercises {@code
   * parentPinStaleAt} directly; no fixtures needed. The gate's OWN "a stale supplier is skipped,
   * not judged, and not reported as a divergence" behaviour is unchanged and already covered by
   * {@link #aFlushedPinIsCountedStaleAndNotJudged}; this test is only about which clocks feed that
   * supplier.
   */
  @Test
  void parentPinStaleAtCombinesTheUtxoAndRewardHistoryClocksWithOr() {
    BlockValidator validator = new BlockValidator(new HashMap<>(), null, -1);
    LedgerPoint parent = point(1);
    assertNull(validator.parentPinStaleAt(parent), "neither clock wired");

    validator.setParentPinClock(p -> () -> false);
    assertFalse(validator.parentPinStaleAt(parent).getAsBoolean(), "only utxo clock, fresh");

    validator.setParentPinClock(p -> () -> true);
    assertTrue(validator.parentPinStaleAt(parent).getAsBoolean(), "only utxo clock, stale");

    validator.setParentPinClock(null);
    validator.setRewardHistoryClock(p -> () -> true);
    assertTrue(validator.parentPinStaleAt(parent).getAsBoolean(), "only reward clock, stale");

    validator.setParentPinClock(p -> () -> false);
    assertTrue(
        validator.parentPinStaleAt(parent).getAsBoolean(),
        "OR: a stale reward clock wins even though the utxo clock says fresh");

    validator.setRewardHistoryClock(p -> () -> false);
    assertFalse(validator.parentPinStaleAt(parent).getAsBoolean(), "both clocks fresh");
  }

  private static List<ReorgCoordinator.ForkBlock> copies(int seed, int count) {
    List<ReorgCoordinator.ForkBlock> blocks = new ArrayList<>(count);
    byte[] raw = new byte[] {1};
    for (int i = 0; i < count; i++) {
      blocks.add(fork(1_000L + seed * 1_000L + i, raw));
    }
    return blocks;
  }

  private static ReorgCoordinator.ForkBlock fork(long slot, byte[] raw) {
    byte[] hash = hash((int) slot);
    return new ReorgCoordinator.ForkBlock(
        new ChainDb.Block(slot, slot, hash, new byte[32], new byte[0], raw),
        new LedgerPoint(slot, hash),
        raw);
  }

  private static LedgerPoint point(int slot) {
    return new LedgerPoint(slot, hash(slot));
  }

  private static Map<Transaction.Input, UtxoEntry> blocking(
      CountDownLatch release, AtomicReference<String> judgeThread) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(new Transaction.Input(SEED_TXID, 0), UtxoEntry.ofCoin(2_000_000));
    return new HashMap<>(base) {
      @Override
      public UtxoEntry get(Object key) {
        park(key);
        return super.get(key);
      }

      @Override
      public boolean containsKey(Object key) {
        park(key);
        return super.containsKey(key);
      }

      private void park(Object key) {
        if (!(key instanceof Transaction.Input)) {
          return;
        }
        judgeThread.compareAndSet(null, Thread.currentThread().getName());
        try {
          release.await();
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
      }
    };
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) (n >>> 8);
    return h;
  }

  private static byte[] enterpriseAddress(int header, int hashByte) {
    byte[] a = new byte[29];
    a[0] = (byte) header;
    Arrays.fill(a, 1, 29, (byte) hashByte);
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

  private static byte[] txBody(
      byte[] inputTxId, long inputIx, byte[] outAddr, long outCoin, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(inputIx)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(outAddr)
        .writeUInt(1)
        .writeUInt(outCoin)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
  }

  private static byte[] conwayBlockWith(long slot, byte[] body) {
    List<byte[]> segments =
        List.of(
            new CborWriter().writeArrayHeader(1).writeEncoded(body).toByteArray(),
            new CborWriter().writeArrayHeader(1).writeMapHeader(0).toByteArray(),
            new CborWriter().writeMapHeader(0).toByteArray(),
            new CborWriter().writeArrayHeader(0).toByteArray());
    byte[] header =
        BlockFixtures.conwayHeader(slot, body.length, BlockFixtures.bodyHashOf(segments));
    return BlockFixtures.conwayBlock(header, segments);
  }
}
