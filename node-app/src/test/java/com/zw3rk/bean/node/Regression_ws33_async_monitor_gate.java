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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS33: MONITOR must not judge on the follow thread. ENFORCE still does.
 *
 * <p>The blocking UTxO map is the seam. A lookup during phase-1 parks the judging thread. Adoption
 * in MONITOR has to return while that park is still held, and the divergence counter moves only
 * after the park releases, on a different thread.
 */
final class Regression_ws33_async_monitor_gate {

  private static final byte[] SEED_TXID = filled(32, 0x0A);
  private static final Transaction.Input SEED = new Transaction.Input(SEED_TXID, 0);
  private static final byte[] SCRIPT_ADDR = enterpriseAddress(0x70, 0x0C);

  @Test
  void monitorAdoptionDoesNotWaitOnAGateThatBlocks(@TempDir java.nio.file.Path dir)
      throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    AtomicReference<String> judgeThread = new AtomicReference<>();
    Map<Transaction.Input, UtxoEntry> live = blocking(release, judgeThread);
    byte[] raw = conwayBlockWith(3, txBody(SEED_TXID, 0, SCRIPT_ADDR, 9_000_000, 100_000));
    try (Harness h = new Harness(dir)) {
      MultiPeerBranchLedgerGate gate =
          MultiPeerBranchLedgerGate.configure(
              new BlockValidator(live, null, -1), MultiPeerBranchLedgerGate.Mode.MONITOR, false);
      assertNotNull(gate);
      List<BlockHeader> candidate = h.forwardExtensionCarrying(List.of(raw));
      try {
        assertTimeoutPreemptively(
            Duration.ofMillis(800),
            () -> {
              ChainDbReorgExecutor.ExecReport report =
                  h.executorWith(gate).executeReport(h.chain.get(0).headerHash(), candidate);
              assertEquals(ChainSelection.Outcome.SWITCHED, report.outcome());
              assertEquals(3, h.tipBlockNo());
            });
        long deadline = System.nanoTime() + 2_000_000_000L;
        while (judgeThread.get() == null && System.nanoTime() < deadline) {
          Thread.onSpinWait();
        }
        assertNotNull(judgeThread.get(), "MONITOR still has to judge the adopted block");
        assertNotEquals(
            Thread.currentThread().getName(),
            judgeThread.get(),
            "the judgement must not run on the follow thread");
      } finally {
        release.countDown();
      }
      long deadline = System.nanoTime() + 5_000_000_000L;
      while (gate.divergentBranches() == 0 && System.nanoTime() < deadline) {
        Thread.sleep(10);
      }
      assertEquals(
          1, gate.divergentBranches(), "a divergence found on the async worker is counted");
      assertEquals(0, gate.refusedBranches());
      gate.close();
    }
  }

  @Test
  void fullMonitorQueueDropsAndCountsBlocks(@TempDir java.nio.file.Path dir) throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    AtomicReference<String> judgeThread = new AtomicReference<>();
    Map<Transaction.Input, UtxoEntry> live = blocking(release, judgeThread);
    byte[] raw = conwayBlockWith(3, txBody(SEED_TXID, 0, SCRIPT_ADDR, 9_000_000, 100_000));
    byte[] hash = hash(9);
    ReorgCoordinator.ForkBlock parked =
        new ReorgCoordinator.ForkBlock(
            new ChainDb.Block(3, 3, hash, new byte[32], new byte[0], raw),
            new LedgerPoint(3, hash),
            raw);
    ReorgCoordinator.ForkBlock extra =
        new ReorgCoordinator.ForkBlock(
            new ChainDb.Block(4, 4, hash(10), new byte[32], new byte[0], new byte[] {1}),
            new LedgerPoint(4, hash(10)),
            new byte[] {1});
    MultiPeerBranchLedgerGate gate =
        MultiPeerBranchLedgerGate.configure(
            new BlockValidator(live, null, -1), MultiPeerBranchLedgerGate.Mode.MONITOR, false);
    assertNotNull(gate);
    try {
      gate.enqueueMonitor(gate.captureForMonitor(null, true, List.of(parked)));
      long deadline = System.nanoTime() + 2_000_000_000L;
      while (judgeThread.get() == null && System.nanoTime() < deadline) {
        Thread.onSpinWait();
      }
      assertNotNull(judgeThread.get(), "the worker must take the first chunk");
      int offered = 0;
      while (gate.monitorDropped() == 0 && offered < 1_000) {
        gate.enqueueMonitor(gate.captureForMonitor(null, true, List.of(extra)));
        offered++;
      }
      assertTrue(gate.monitorDropped() > 0, "a full queue drops and counts the block");
      assertTrue(offered < 1_000, "the drop happened before the safety bound");
    } finally {
      release.countDown();
      gate.close();
    }
  }

  @Test
  void enforceStillJudgesBeforeAdoption(@TempDir java.nio.file.Path dir) throws Exception {
    // De-flaked (owner-approved 2026-09-29): the old version started a 200 ms releaser thread
    // BEFORE building the Harness, then measured executeReport's wall-clock duration and asserted
    // it was >= 150 ms. Under suite load, Harness/gate/candidate setup between that start() and the
    // "started" timestamp could itself eat 50+ ms of the releaser's head start, so a genuinely
    // synchronous ENFORCE judgement could still measure under the 150 ms floor. Replaced with a
    // latch that fires the instant the judge parks: run executeReport on its own thread, wait for
    // that latch, assert NOTHING has been adopted yet (still blocked), release, then assert the
    // outcome and that the judge ran on the caller's thread, not an async worker — no wall clock.
    CountDownLatch judgeEntered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicReference<String> judgeThread = new AtomicReference<>();
    Map<Transaction.Input, UtxoEntry> live = blocking(judgeEntered, release, judgeThread);
    byte[] raw = conwayBlockWith(3, txBody(SEED_TXID, 0, SCRIPT_ADDR, 9_000_000, 100_000));
    try (Harness h = new Harness(dir)) {
      // B3 (S6-3): ENFORCE judges a forward chunk only against a derived ledger that has applied
      // the chunk's parent (our tip), as the node wires it.
      BlockValidator validator = new BlockValidator(live, null, -1);
      MultiPeerBranchLedgerGate gate =
          MultiPeerBranchLedgerGate.configure(
              validator,
              MultiPeerBranchLedgerGate.Mode.ENFORCE,
              false,
              DerivedLedgerSeat.appliedAt(validator, h.tipPoint()));
      assertNotNull(gate);
      List<BlockHeader> candidate = h.forwardExtensionCarrying(List.of(raw));
      AtomicReference<ChainDbReorgExecutor.ExecReport> reportRef = new AtomicReference<>();
      AtomicReference<Throwable> callerFailure = new AtomicReference<>();
      Thread caller =
          new Thread(
              () -> {
                try {
                  reportRef.set(
                      h.executorWith(gate).executeReport(h.chain.get(0).headerHash(), candidate));
                } catch (Throwable t) {
                  callerFailure.set(t);
                }
              },
              "ws33-enforce-caller");
      caller.start();
      try {
        assertTrue(judgeEntered.await(10, TimeUnit.SECONDS), "ENFORCE must judge before returning");
        // The caller thread is still parked inside the judgement: nothing may be adopted yet.
        assertEquals(2, h.tipBlockNo(), "ENFORCE must not adopt before the judgement returns");
        assertEquals(0, gate.refusedBranches(), "the judgement has not returned yet");
      } finally {
        release.countDown();
      }
      caller.join(TimeUnit.SECONDS.toMillis(10));
      assertNull(callerFailure.get(), () -> "executeReport failed: " + callerFailure.get());
      assertEquals(ChainSelection.Outcome.REJECTED_INVALID, reportRef.get().outcome());
      assertEquals(2, h.tipBlockNo(), "a refused branch is not adopted");
      assertEquals(
          "ws33-enforce-caller",
          judgeThread.get(),
          "the judgement must run on the thread that called executeReport, not an async worker");
      assertEquals(1, gate.refusedBranches());
    }
  }

  private static Map<Transaction.Input, UtxoEntry> blocking(
      CountDownLatch release, AtomicReference<String> judgeThread) {
    return blocking(null, release, judgeThread);
  }

  /**
   * As above, but also signals {@code judgeEntered} (if non-null) the instant a caller parks —
   * before it waits on {@code release} — so a test can deterministically observe "the judge has
   * been entered and is blocked" without a wall-clock guess.
   */
  private static Map<Transaction.Input, UtxoEntry> blocking(
      CountDownLatch judgeEntered, CountDownLatch release, AtomicReference<String> judgeThread) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(SEED, UtxoEntry.ofCoin(2_000_000));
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
        if (judgeEntered != null) {
          judgeEntered.countDown();
        }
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

  private static byte[] enterpriseAddress(int header, int hashByte) {
    byte[] a = new byte[29];
    a[0] = (byte) header;
    Arrays.fill(a, 1, 29, (byte) hashByte);
    return a;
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

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    return h;
  }

  private static BlockHeader header(int n, byte[] prev) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        n,
        n,
        prev,
        new byte[28],
        new byte[64],
        1L,
        new byte[32],
        0L,
        9L,
        1L,
        hash(n));
  }

  private static final class RecordingSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  private static final class Harness implements AutoCloseable {
    final ChainDb db;
    final List<BlockHeader> chain = new ArrayList<>();
    final Map<Long, byte[]> rawBySlot = new HashMap<>();

    Harness(java.nio.file.Path dir) {
      db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
      byte[] prev = new byte[0];
      for (int n = 0; n <= 2; n++) {
        BlockHeader h = header(n, prev);
        chain.add(h);
        db.addBlock(
            new ChainDb.Block(
                h.blockNo(),
                h.slot(),
                h.headerHash(),
                h.prevHash(),
                h.rawHeader(),
                new byte[] {1}));
        prev = h.headerHash();
      }
    }

    /** The point of our tip: the parent the forward-extension fixture extends. */
    LedgerPoint tipPoint() {
      BlockHeader tip = chain.get(chain.size() - 1);
      return new LedgerPoint(tip.slot(), tip.headerHash());
    }

    List<BlockHeader> forwardExtensionCarrying(List<byte[]> rawBlocks) {
      List<BlockHeader> extended = new ArrayList<>(chain);
      byte[] prev = chain.get(chain.size() - 1).headerHash();
      int n = chain.size();
      for (byte[] raw : rawBlocks) {
        BlockHeader h = header(n, prev);
        extended.add(h);
        rawBySlot.put((long) n, raw);
        prev = h.headerHash();
        n++;
      }
      return extended;
    }

    ChainDbReorgExecutor executorWith(ChainDbReorgExecutor.BranchLedgerValidator gate) {
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(
              db,
              new ReorgCoordinator(db, new RecordingSink()),
              headers -> {
                List<ReorgCoordinator.ForkBlock> out = new ArrayList<>();
                for (BlockHeader h : headers) {
                  byte[] raw = rawBySlot.getOrDefault(h.slot(), new byte[] {1});
                  out.add(
                      new ReorgCoordinator.ForkBlock(
                          new ChainDb.Block(
                              h.blockNo(),
                              h.slot(),
                              h.headerHash(),
                              h.prevHash(),
                              h.rawHeader(),
                              raw),
                          new LedgerPoint(h.slot(), h.headerHash()),
                          raw));
                }
                return Optional.of(out);
              });
      executor.setBranchLedgerValidator(gate);
      return executor;
    }

    long tipBlockNo() {
      return db.tip().orElseThrow().blockNo();
    }

    @Override
    public void close() {
      db.close();
    }
  }
}
