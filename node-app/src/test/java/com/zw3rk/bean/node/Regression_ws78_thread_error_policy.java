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
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.node.perf.LiveMetrics;
import com.zw3rk.bean.node.perf.MetricsServer;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS78 (owner decision 2026-10-01: errors on long-running threads mirror upstream). A node-wide
 * thread or node-wide work that meets an {@link Error} (or an exception its contract does not
 * handle) halts the node through {@link NodeFatal} with exit code 70; a per-connection thread ends
 * only that peer's connection and is counted ({@link PeerThreadFailures}). An armed recording
 * halter stands in for the JVM halt.
 *
 * <p>Before WS78 every one of these died alone or was swallowed: chain-select died with one stderr
 * line (WS77), a reorg sink apply's Error skipped the σ-drift #35 rollback and the peer thread
 * carried on reconnecting, the follow on {@code main} could end {@code main} while the metrics
 * server kept the JVM up, a sink's or the MONITOR worker's Error was logged and the loop went on,
 * and a peer's body-fetch Error read as a quiet timeout.
 */
final class Regression_ws78_thread_error_policy {

  private final List<Integer> halts = new CopyOnWriteArrayList<>();
  private NodeFatal.Halter previous;

  @BeforeEach
  void armRecordingHalter() {
    previous = NodeFatal.arm(halts::add);
  }

  @AfterEach
  void restoreHalter() {
    NodeFatal.arm(previous);
  }

  private void awaitHalt(String what) throws InterruptedException {
    await(() -> !halts.isEmpty(), what);
    assertEquals(NodeFatal.EXIT_CODE, halts.get(0), "the halt uses the node's exit code");
  }

  private static void await(BooleanSupplier cond, String what) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("not within 10 s: " + what);
      }
      Thread.sleep(10);
    }
  }

  // ---- node-wide: chain-select ----------------------------------------------------------------

  @Test
  @Timeout(30)
  void anErrorOnTheChainSelectThreadHaltsTheNode(@TempDir Path dir) throws Exception {
    MultiPeerFollower f =
        follower(ourChain(dir), new ScriptedPeer(List.of(), Point.ORIGIN), new NoopSink());
    f.useSelectionIdleSleep(
        millis -> {
          throw new StackOverflowError("injected on the chain-select thread");
        });
    AtomicBoolean running = new AtomicBoolean(true);
    Thread ticker = f.startSelectionTicker(running::get);
    try {
      awaitHalt("chain-select's Error reaches NodeFatal");
      assertEquals("chain-select", ticker.getName());
    } finally {
      running.set(false);
    }
  }

  // ---- node-wide work on a per-connection thread: fork selection + the reorg sink apply ---------

  @Test
  @Timeout(30)
  void anErrorInTheReorgSinkApplyOnAPeerThreadHaltsTheNodeAndDoesNotContinue(@TempDir Path dir)
      throws Exception {
    ChainDb db = ourChain(dir);
    byte[] tip = db.tip().orElseThrow().hash();
    byte[] h4 = hdr(4, 400, tip);
    byte[] h5 = hdr(5, 500, hashOf(h4));
    ScriptedPeer peer =
        new ScriptedPeer(
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(300, tip), ANY_TIP),
                new ChainSyncMessage.RollForward(h4, ANY_TIP),
                new ChainSyncMessage.RollForward(h5, ANY_TIP),
                new ChainSyncMessage.AwaitReply()),
            Point.at(300, tip));
    BlockSink poisoned =
        new BlockSink() {
          @Override
          public void applyBlock(LedgerPoint point, byte[] rawBlock) {
            throw new StackOverflowError("injected in the reorg sink apply");
          }

          @Override
          public void rollbackTo(LedgerPoint point) {}
        };
    MultiPeerFollower f = follower(db, peer, poisoned);
    // The adoption runs on the peer's own thread (here the test thread): fork selection at the end
    // of its flush, then the reorg. The Error must not be swallowed as a peer disconnect.
    assertThrows(StackOverflowError.class, () -> f.runPeer("peerA", () -> !peer.exhausted()));
    awaitHalt("the sink apply's Error reaches NodeFatal");
  }

  // ---- node-wide: the follow on main ----------------------------------------------------------

  @Test
  void anythingEscapingTheFollowOnMainHaltsTheNode() throws Exception {
    assertThrows(
        StackOverflowError.class,
        () ->
            FullNodeMain.followOnMain(
                () -> {
                  throw new StackOverflowError("injected in the follow");
                }));
    assertEquals(List.of(NodeFatal.EXIT_CODE), halts);
    halts.clear();
    assertThrows(
        IllegalStateException.class,
        () ->
            FullNodeMain.followOnMain(
                () -> {
                  throw new IllegalStateException("an exception the follow does not handle");
                }));
    assertEquals(List.of(NodeFatal.EXIT_CODE), halts);
    halts.clear();
    FullNodeMain.followOnMain(() -> {}); // the follow returned because the node stopped
    assertEquals(List.of(), halts, "a normal return is a stop, not a failure");
  }

  @Test
  void mainExitsOnABootAbortAndHaltsOnAnError() throws Exception {
    List<Integer> exits = new CopyOnWriteArrayList<>();
    assertThrows(
        IllegalStateException.class,
        () ->
            FullNodeMain.runMain(
                () -> {
                  throw new IllegalStateException("a boot abort after the metrics server started");
                },
                exits::add));
    assertEquals(
        List.of(1), exits, "a boot abort exits 1 — main ending alone may leave the JVM up");
    assertEquals(List.of(), halts);
    exits.clear();
    assertThrows(
        OutOfMemoryError.class,
        () ->
            FullNodeMain.runMain(
                () -> {
                  throw new OutOfMemoryError("injected during boot");
                },
                exits::add));
    assertEquals(List.of(NodeFatal.EXIT_CODE), halts, "an Error on main halts the node");
    assertEquals(List.of(), exits, "no exit with shutdown hooks after an Error");
    halts.clear();
    FullNodeMain.runMain(() -> {}, exits::add);
    assertEquals(List.of(), exits);
    assertEquals(List.of(), halts);
  }

  // ---- node-wide: tip-event sinks ---------------------------------------------------------------

  @Test
  @Timeout(30)
  void anErrorInATipEventSinkHaltsTheNode() throws Exception {
    TipEvents tipEvents = new TipEvents();
    AtomicBoolean running = new AtomicBoolean(true);
    try {
      TipEventSinkWiring.start(
          tipEvents,
          List.of(
              event -> {
                throw new StackOverflowError("injected in a tip-event sink");
              }),
          running::get);
      tipEvents.publish(new TipEvent(1L, 1L, new byte[32], 0L));
      awaitHalt("the tip-event-sinks Error reaches NodeFatal");
    } finally {
      running.set(false);
    }
  }

  // ---- node-wide: the async MONITOR worker ------------------------------------------------------

  @Test
  @Timeout(30)
  void aVirtualMachineErrorOnTheMonitorWorkerHaltsTheNodeAndIsStillCounted() throws Exception {
    BlockValidator validator = new BlockValidator(new HashMap<>(), null, -1);
    // The worker reads the job's staleness supplier before each block (WS57 L2a).
    validator.setParentPinClock(
        p ->
            () -> {
              throw new OutOfMemoryError("injected on the MONITOR worker");
            });
    MultiPeerBranchLedgerGate gate =
        MultiPeerBranchLedgerGate.configure(
            validator, MultiPeerBranchLedgerGate.Mode.MONITOR, false);
    try {
      // A decodable (empty) Conway block, so the worker reaches the per-block staleness check.
      byte[] raw = conwayBlock(bare(7, 700, new byte[32]));
      byte[] hash = new byte[32];
      hash[31] = 7;
      ReorgCoordinator.ForkBlock block =
          new ReorgCoordinator.ForkBlock(
              new ChainDb.Block(7, 700, hash, new byte[32], new byte[0], raw),
              new LedgerPoint(700, hash),
              raw);
      gate.enqueueMonitor(
          gate.captureForMonitor(new LedgerPoint(600, new byte[32]), true, List.of(block)));
      awaitHalt("the MONITOR worker's VirtualMachineError reaches NodeFatal");
      assertEquals(1, gate.monitorWorkerFaults(), "the Error is counted before the halt");
    } finally {
      gate.close();
    }
  }

  @Test
  @Timeout(30)
  void aNonVmErrorOnTheMonitorWorkerDisablesTheMonitorAndIsStillCounted() throws Exception {
    BlockValidator validator = new BlockValidator(new HashMap<>(), null, -1);
    // The worker reads the job's staleness supplier before each block (WS57 L2a).
    validator.setParentPinClock(
        p ->
            () -> {
              throw new StackOverflowError("injected on the MONITOR worker");
            });
    MultiPeerBranchLedgerGate gate =
        MultiPeerBranchLedgerGate.configure(
            validator, MultiPeerBranchLedgerGate.Mode.MONITOR, false);
    try {
      // A decodable (empty) Conway block, so the worker reaches the per-block staleness check.
      byte[] raw = conwayBlock(bare(7, 700, new byte[32]));
      byte[] hash = new byte[32];
      hash[31] = 7;
      ReorgCoordinator.ForkBlock block =
          new ReorgCoordinator.ForkBlock(
              new ChainDb.Block(7, 700, hash, new byte[32], new byte[0], raw),
              new LedgerPoint(700, hash),
              raw);
      gate.enqueueMonitor(
          gate.captureForMonitor(new LedgerPoint(600, new byte[32]), true, List.of(block)));
      await(gate::monitorDisabled, "T2: a non-VM Error disables the monitor");
      assertEquals(1, gate.monitorWorkerFaults(), "the Error is still counted");
      assertEquals(List.of(), halts, "T2: the node is not halted");
    } finally {
      gate.close();
    }
  }

  // ---- node-wide: the metrics server ------------------------------------------------------------

  @Test
  @Timeout(30)
  void anErrorRenderingMetricsHaltsTheNode() throws Exception {
    Supplier<LiveMetrics.Snapshot> poisoned =
        () -> {
          throw new StackOverflowError("injected in the metrics render");
        };
    MetricsServer server = new MetricsServer(0, null, poisoned);
    server.start();
    try {
      try {
        HttpClient.newHttpClient()
            .send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/metrics"))
                    .timeout(java.time.Duration.ofSeconds(5))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
      } catch (java.io.IOException closed) {
        // the JDK closes the exchange; the scrape fails
      }
      awaitHalt("the metrics handler's Error reaches NodeFatal");
    } finally {
      server.close();
    }
  }

  // ---- per-connection: a peer's body fetch and a peer's own thread ------------------------------

  @Test
  @Timeout(30)
  void anErrorInAPeersBodyFetchEndsThatConnectionAndDoesNotHalt(@TempDir Path dir)
      throws Exception {
    ChainDb db = ourChain(dir);
    byte[] tip = db.tip().orElseThrow().hash();
    byte[] h4 = hdr(4, 400, tip);
    ScriptedPeer peer =
        new ScriptedPeer(
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(300, tip), ANY_TIP),
                new ChainSyncMessage.RollForward(h4, ANY_TIP),
                new ChainSyncMessage.AwaitReply()),
            Point.at(300, tip));
    peer.fetchError = new StackOverflowError("injected in the BlockFetch read");
    long before = PeerThreadFailures.shared().failures("reorg-body-fetch");
    MultiPeerFollower f = follower(db, peer, new NoopSink());
    f.runPeer("peerA", () -> !peer.exhausted());
    assertEquals(before + 1, PeerThreadFailures.shared().failures("reorg-body-fetch"));
    assertTrue(peer.closes > 0, "the peer's session is closed");
    assertEquals(List.of(), halts, "a per-connection failure does not halt the node");
    assertEquals(3, db.tip().orElseThrow().blockNo(), "nothing was adopted");
  }

  @Test
  @Timeout(30)
  void anErrorOnAPeerThreadEndsThatConnectionAndDoesNotHalt(@TempDir Path dir) throws Exception {
    ScriptedPeer peer = new ScriptedPeer(List.of(), Point.ORIGIN);
    peer.intersectError = new StackOverflowError("injected in ChainSync on the peer thread");
    long before = PeerThreadFailures.shared().failures("peer-follow");
    MultiPeerFollower f = follower(ourChain(dir), peer, new NoopSink());
    AtomicBoolean running = new AtomicBoolean(true);
    Thread follow = Thread.ofVirtual().start(() -> f.follow(List.of("peerA:3001"), running::get));
    try {
      await(
          () -> PeerThreadFailures.shared().failures("peer-follow") > before,
          "the peer thread's Error is counted as a per-connection failure");
      assertTrue(peer.closes > 0, "the peer's session is closed");
      assertEquals(List.of(), halts, "a per-connection failure does not halt the node");
      String text = MetricsServer.renderPrometheus(sample());
      assertTrue(
          text.contains("# TYPE bean_peer_thread_failures_total counter"), "exported: " + text);
      assertTrue(text.contains("bean_peer_thread_failures_total{thread=\"peer-follow\"} "), text);
    } finally {
      running.set(false);
      follow.interrupt();
    }
  }

  private static LiveMetrics.Snapshot sample() {
    return new LiveMetrics(16).snapshot();
  }

  // ---- fixtures (as MultiPeerFollowerTest) -----------------------------------------------------

  private static final byte[] ISSUER = filled(32, 0xA0);
  private static final Tip ANY_TIP = new Tip(Point.ORIGIN, 0);
  private static final List<byte[]> EMPTY_BODY_SEGMENTS =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  private static byte[] bare(long blockNo, long slot, byte[] prevHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeEncoded(prevHash.length == 0 ? new byte[] {(byte) 0xf6} : new CborWriter().writeBytes(prevHash).toByteArray())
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

  private static byte[] hdr(long blockNo, long slot, byte[] prevHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bare(blockNo, slot, prevHash))
        .toByteArray();
  }

  private static byte[] hashOf(byte[] ns8) {
    return BlockHeader.decode(ns8).headerHash();
  }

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

  private static ChainDb.Block toBlock(byte[] ns8) {
    BlockHeader h = BlockHeader.decode(ns8);
    return new ChainDb.Block(
        h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), ns8, new byte[] {0x01});
  }

  /** Our chain h0..h3 in a fresh store. */
  private static ChainDb ourChain(Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    for (int n = 0; n <= 3; n++) {
      byte[] h = hdr(n, 100L * n, prev);
      db.addBlock(toBlock(h));
      prev = hashOf(h);
    }
    return db;
  }

  /** A scripted peer: a fixed intersection, a queue of replies, bodies for what it streamed. */
  private static final class ScriptedPeer extends SplitPeerSessionAdapter {
    private final Deque<ChainSyncMessage> script = new ArrayDeque<>();
    private final List<byte[]> streamed = new ArrayList<>();
    private final Point intersect;
    volatile Error fetchError;
    volatile Error intersectError;
    volatile int closes;

    ScriptedPeer(List<ChainSyncMessage> messages, Point intersect) {
      this.script.addAll(messages);
      this.intersect = intersect;
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      if (intersectError != null) {
        throw intersectError;
      }
      return new ChainSyncMessage.IntersectFound(intersect, ANY_TIP);
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      ChainSyncMessage msg = script.isEmpty() ? new ChainSyncMessage.Done() : script.removeFirst();
      if (msg instanceof ChainSyncMessage.RollForward rf) {
        streamed.add(rf.header());
      }
      return msg;
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      if (fetchError != null) {
        throw fetchError;
      }
      List<byte[]> out = new ArrayList<>();
      for (byte[] ns8 : streamed) {
        BlockHeader h = BlockHeader.decode(ns8);
        if (h.slot() >= from.slotNo() && h.slot() <= to.slotNo()) {
          out.add(conwayBlock(h.rawHeader()));
        }
      }
      return out;
    }

    @Override
    public void close() {
      closes++;
    }

    boolean exhausted() {
      return script.isEmpty();
    }
  }

  private static final class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  private static PraosNonces seedNonces() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  private static Supplier<PeerHeaderValidator> validatorFactory() {
    return () ->
        new PeerHeaderValidator(
            seedNonces(),
            0L,
            new HashMap<>(),
            -1L,
            Map.of(),
            EpochSchedule.forNetwork("preview"),
            100L,
            (raw, nonce, sigma, lead, vrfHash) -> true,
            2160);
  }

  private static MultiPeerFollower follower(
      ChainDb db, MultiPeerFollower.PeerSession peer, BlockSink sink) {
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, sink),
        new MultiPeerSelection(ChainOrder.conway()),
        validatorFactory(),
        8,
        address -> peer,
        Point.ORIGIN,
        0L,
        MultiPeerConfig.defaults());
  }
}
