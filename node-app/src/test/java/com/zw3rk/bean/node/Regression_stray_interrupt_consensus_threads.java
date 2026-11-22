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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A stray interrupt must not silently stop a node-wide loop (2026-11-21, lode/postmortem/
 * 2026-11-21-lsm-shared-arena-close-interrupts-reader.md, "Exposure"). On JDK 22–25 a shared-arena
 * close leaves a platform-thread reader interrupted with no {@code Thread.interrupt()} call. Before
 * the fix:
 *
 * <ul>
 *   <li>{@code chain-select} returned from its idle wait on the interrupt, and returned on the
 *       interrupt status a reorg fetch wait re-sets (its {@code InterruptedException} path);
 *   <li>the multi-peer follow loop on {@code main} broke out of its health tick, and with it the
 *       whole follow (ticker, peers) ended while the node ran on;
 *   <li>{@code multipeer-gate-monitor} exited on its {@code isInterrupted()} check, for good;
 *   <li>the single-peer follow re-set the interrupt in its reconnect backoff, so every later
 *       backoff (and every interruptible connect) failed at once.
 * </ul>
 *
 * <p>Each is now absorbed by {@link StrayInterrupt}: cleared, counted, logged, and the loop carries
 * on. A genuine stop (the loop's {@code running} predicate false, or the gate's {@code close()})
 * still ends the loop promptly. The block-producer loop's half lives in {@code
 * forge.Regression_stray_interrupt_block_producer}.
 */
final class Regression_stray_interrupt_consensus_threads {

  private static void await(BooleanSupplier cond, long millis, String what)
      throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofMillis(millis).toNanos();
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("not within " + millis + " ms: " + what);
      }
      Thread.sleep(10);
    }
  }

  // ---- chain-select ---------------------------------------------------------------------------

  /** An interrupt in the idle wait: the ticker carries on ticking; running=false still stops it. */
  @Test
  @Timeout(30)
  void chainSelectSurvivesAnInterruptInItsIdleWait(@TempDir Path dir) throws Exception {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    MultiPeerFollower follower = follower(db);
    AtomicBoolean running = new AtomicBoolean(true);
    Thread ticker = follower.startSelectionTicker(running::get);
    try {
      await(() -> follower.selectionTickCount() >= 2, 5_000, "the ticker ticks");
      long absorbed = StrayInterrupt.count(MultiPeerFollower.SELECT_TICKER_NAME);
      ticker.interrupt();
      long ticksAtInterrupt = follower.selectionTickCount();
      await(
          () -> follower.selectionTickCount() >= ticksAtInterrupt + 3,
          5_000,
          "chain-select keeps ticking after a stray interrupt");
      assertTrue(ticker.isAlive(), "chain-select is still running");
      assertEquals(
          absorbed + 1,
          StrayInterrupt.count(MultiPeerFollower.SELECT_TICKER_NAME),
          "the stray interrupt was counted (and logged)");
    } finally {
      running.set(false);
      ticker.interrupt(); // what MultiPeerFollower.follow does at shutdown
      ticker.join(5_000);
      db.close();
    }
    assertFalse(ticker.isAlive(), "running=false + the shutdown interrupt stop chain-select");
  }

  /**
   * The reorg body-fetch wait ({@code budgetedSessionFetch}) answers an interrupt by returning
   * empty and setting the interrupt status again. Modelled here by an idle wait that leaves the
   * status set: before the fix the next idle wait threw at once and the ticker returned.
   */
  @Test
  @Timeout(30)
  void chainSelectSurvivesAnInterruptStatusLeftByItsTick(@TempDir Path dir) throws Exception {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    MultiPeerFollower follower = follower(db);
    AtomicInteger waits = new AtomicInteger();
    follower.useSelectionIdleSleep(
        millis -> {
          if (waits.incrementAndGet() == 2) {
            Thread.currentThread().interrupt(); // as the fetch wait's InterruptedException path
            return;
          }
          Thread.sleep(millis);
        });
    AtomicBoolean running = new AtomicBoolean(true);
    long absorbed = StrayInterrupt.count(MultiPeerFollower.SELECT_TICKER_NAME);
    Thread ticker = follower.startSelectionTicker(running::get);
    try {
      await(() -> waits.get() >= 5, 5_000, "chain-select keeps waiting and ticking");
      assertTrue(ticker.isAlive(), "chain-select is still running");
      assertEquals(
          absorbed + 1,
          StrayInterrupt.count(MultiPeerFollower.SELECT_TICKER_NAME),
          "the left-over interrupt status was absorbed once");
    } finally {
      running.set(false);
      ticker.interrupt();
      ticker.join(5_000);
      db.close();
    }
    assertFalse(ticker.isAlive(), "running=false stops chain-select");
  }

  // ---- the multi-peer follow loop (main) --------------------------------------------------------

  /**
   * The multi-peer follow (the reconcile/health loop on {@code main}) carries on through an
   * interrupt, and so does its selection ticker; running=false still ends both.
   */
  @Test
  @Timeout(60)
  void theMultiPeerFollowLoopSurvivesAnInterrupt(@TempDir Path dir) throws Exception {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    MultiPeerFollower follower = follower(db);
    AtomicBoolean running = new AtomicBoolean(true);
    Thread follow =
        Thread.ofPlatform()
            .name("test-multipeer-follow")
            .start(() -> follower.follow(List.of(), running::get));
    try {
      await(() -> follower.selectionTickCount() >= 2, 5_000, "the follow started its ticker");
      long absorbed = StrayInterrupt.count(MultiPeerFollower.FOLLOW_LOOP_NAME);
      follow.interrupt();
      Thread.sleep(500); // the pre-fix loop broke out of its health tick at once
      assertTrue(follow.isAlive(), "the follow loop is still running after a stray interrupt");
      long ticks = follower.selectionTickCount();
      await(
          () -> follower.selectionTickCount() >= ticks + 3,
          5_000,
          "the follow's chain-select ticker keeps ticking");
      assertEquals(
          absorbed + 1,
          StrayInterrupt.count(MultiPeerFollower.FOLLOW_LOOP_NAME),
          "the follow loop counted the stray interrupt");
    } finally {
      running.set(false);
      follow.join(15_000); // one 4 s health tick, then the ticker join
      db.close();
    }
    assertFalse(follow.isAlive(), "running=false ends the follow");
    long ticksAfterStop = follower.selectionTickCount();
    Thread.sleep(600);
    assertEquals(
        ticksAfterStop, follower.selectionTickCount(), "the follow's ticker stopped with it");
  }

  // ---- multipeer-gate-monitor -------------------------------------------------------------------

  @Test
  @Timeout(30)
  void theMonitorWorkerSurvivesAnInterruptAndStopsOnClose() throws Exception {
    BlockValidator validator = new BlockValidator(new HashMap<>(), null, -1);
    MultiPeerBranchLedgerGate gate =
        MultiPeerBranchLedgerGate.configure(
            validator, MultiPeerBranchLedgerGate.Mode.MONITOR, false);
    Thread worker;
    try {
      gate.enqueueMonitor(gate.captureForMonitor(new LedgerPoint(600, new byte[32]), true, job(7)));
      assertTrue(gate.awaitMonitor(Duration.ofSeconds(5)), "the first job is finished");
      long judged = gate.monitorJudged();
      assertTrue(judged >= 1, "the worker judged the first job");
      worker = monitorWorker(gate);
      long absorbed = StrayInterrupt.count(MultiPeerBranchLedgerGate.MONITOR_WORKER_NAME);
      worker.interrupt();
      Thread.sleep(300); // the pre-fix worker exited on its next poll / isInterrupted check
      assertTrue(worker.isAlive(), "multipeer-gate-monitor is still running");
      gate.enqueueMonitor(gate.captureForMonitor(new LedgerPoint(600, new byte[32]), true, job(8)));
      assertTrue(
          gate.awaitMonitor(Duration.ofSeconds(5)), "a job after the interrupt is still finished");
      assertTrue(gate.monitorJudged() > judged, "and judged");
      assertEquals(
          absorbed + 1,
          StrayInterrupt.count(MultiPeerBranchLedgerGate.MONITOR_WORKER_NAME),
          "the worker counted the stray interrupt");
    } finally {
      gate.close();
    }
    worker.join(2_000);
    assertFalse(worker.isAlive(), "close() still stops the worker");
  }

  private static Thread monitorWorker(MultiPeerBranchLedgerGate gate) throws Exception {
    java.lang.reflect.Field f = MultiPeerBranchLedgerGate.class.getDeclaredField("worker");
    f.setAccessible(true);
    return (Thread) f.get(gate);
  }

  private static List<ReorgCoordinator.ForkBlock> job(long n) {
    byte[] raw = conwayBlock(bare(n, 100 * n, new byte[32]));
    byte[] hash = new byte[32];
    hash[31] = (byte) n;
    return List.of(
        new ReorgCoordinator.ForkBlock(
            new ChainDb.Block(n, 100 * n, hash, new byte[32], new byte[0], raw),
            new LedgerPoint(100 * n, hash),
            raw));
  }

  // ---- the single-peer follow (main) ------------------------------------------------------------

  /**
   * The single-peer follow's reconnect backoff keeps its length after an interrupt. A local server
   * accepts and closes every connection, so each attempt ends in the backoff; the attempt rate
   * after the interrupt must stay at about one per backoff. Before the fix the backoff re-set the
   * interrupt, so every later backoff returned at once and every interruptible connect failed: no
   * attempt reached the server, or attempts ran back to back.
   */
  @Test
  @Timeout(60)
  void theSinglePeerFollowKeepsItsBackoffAfterAnInterrupt(@TempDir Path dir) throws Exception {
    long backoffMillis = 200;
    AtomicInteger accepted = new AtomicInteger();
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
      Thread acceptor =
          Thread.ofVirtual()
              .start(
                  () -> {
                    while (!server.isClosed()) {
                      try (Socket s = server.accept()) {
                        accepted.incrementAndGet();
                      } catch (java.io.IOException closed) {
                        return;
                      }
                    }
                  });
      AtomicBoolean running = new AtomicBoolean(true);
      Thread follow =
          Thread.ofPlatform()
              .name("test-single-peer-follow")
              .start(
                  () ->
                      NodeFollower.follow(
                          FollowParams.builder(
                                  "127.0.0.1",
                                  server.getLocalPort(),
                                  2L,
                                  db,
                                  running::get,
                                  backoffMillis)
                              .build()));
      try {
        await(() -> accepted.get() >= 2, 10_000, "the follow reconnects at its backoff");
        long absorbed = StrayInterrupt.count(NodeFollower.SINGLE_PEER_FOLLOW_NAME);
        follow.interrupt();
        int atInterrupt = accepted.get();
        long windowMillis = 2_000;
        Thread.sleep(windowMillis);
        int attempts = accepted.get() - atInterrupt;
        assertTrue(follow.isAlive(), "the single-peer follow is still running");
        assertTrue(
            attempts >= 3 && attempts <= windowMillis / backoffMillis + 3,
            "about one attempt per "
                + backoffMillis
                + " ms backoff after the interrupt, saw "
                + attempts
                + " in "
                + windowMillis
                + " ms");
        assertEquals(
            absorbed + 1,
            StrayInterrupt.count(NodeFollower.SINGLE_PEER_FOLLOW_NAME),
            "the single-peer follow counted the stray interrupt");
      } finally {
        running.set(false);
        follow.join(10_000);
        server.close();
        acceptor.join(5_000);
      }
      assertFalse(follow.isAlive(), "running=false ends the single-peer follow");
    } finally {
      db.close();
    }
  }

  // ---- the backstop: a follow on main that returns while the node runs halts it --------------

  @Test
  @Timeout(30)
  void aFollowThatReturnsWhileTheNodeRunsHaltsTheNode() throws Exception {
    List<Integer> halts = new java.util.concurrent.CopyOnWriteArrayList<>();
    com.zw3rk.bean.network.mux.NodeFatal.Halter previous =
        com.zw3rk.bean.network.mux.NodeFatal.arm(halts::add);
    try {
      FullNodeMain.followOnMain(() -> {}, () -> false); // returned because the node stopped
      assertEquals(List.of(), halts, "a follow that returns after the stop is the normal end");
      FullNodeMain.followOnMain(() -> {}, () -> true); // returned while the node still runs
      assertEquals(
          List.of(com.zw3rk.bean.network.mux.NodeFatal.EXIT_CODE),
          halts,
          "an early return halts the node instead of ending main silently");
    } finally {
      com.zw3rk.bean.network.mux.NodeFatal.arm(previous);
    }
  }

  // ---- fixtures (as Regression_20_consensus_carrier_isolation / Regression_ws78) --------------

  private static MultiPeerFollower follower(ChainDb db) {
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, new NoopSink()),
        new MultiPeerSelection(ChainOrder.conway()),
        validatorFactory(),
        8,
        address -> {
          throw new UnsupportedOperationException("no peer is dialled by this test");
        },
        Point.ORIGIN,
        0L,
        MultiPeerConfig.builder().build());
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Supplier<PeerHeaderValidator> validatorFactory() {
    return () ->
        new PeerHeaderValidator(
            new PraosNonces(
                new Nonce(filled(32, 0x01)),
                new Nonce(filled(32, 0x02)),
                new Nonce(filled(32, 0x03)),
                new Nonce(filled(32, 0x04)),
                new Nonce(filled(32, 0x05))),
            0L,
            new HashMap<>(),
            -1L,
            Map.of(),
            EpochSchedule.forNetwork("preview"),
            100L,
            (raw, nonce, sigma, lead, vrfHash) -> true,
            2160);
  }

  private static final byte[] ISSUER = filled(32, 0xA0);
  private static final List<byte[]> EMPTY_BODY_SEGMENTS =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  /** A bare Conway header (as Regression_ws78_thread_error_policy builds it). */
  private static byte[] bare(long blockNo, long slot, byte[] prevHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeBytes(prevHash)
        .writeBytes(ISSUER)
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x40))
        .writeBytes(filled(80, 0x44))
        .writeUInt(1)
        .writeBytes(bodyHashOf(EMPTY_BODY_SEGMENTS))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  /** An empty Conway block around {@code bareHeader}. */
  private static byte[] conwayBlock(byte[] bareHeader) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(bareHeader)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  private static final class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }
}
