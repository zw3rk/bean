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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.relay.NodeAppLoopbackBind;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * CON24-1 (MEDIUM) — two off-by-one truncations broke the exact-{@code k} boundary on the
 * single-peer path:
 *
 * <ol>
 *   <li>{@link HeaderMonitor} retained only {@code maxHistory} post-header checkpoints instead of
 *       {@code maxHistory + 1}, so after folding an anchor header and exactly {@code k} successors
 *       the anchor's checkpoint was already evicted: a rollback of exactly {@code k} blocks could
 *       not rewind the header state. Upstream ({@code HeaderStateHistory.hs:89-97}) keeps {@code k}
 *       snapshots plus the anchor.
 *   <li>{@link SinglePeerForkReorg} admitted only {@code maxRollbackDepth} replacement blocks
 *       instead of {@code maxRollbackDepth + 1}, so a strict follower that rolled back {@code k}
 *       local blocks could buffer the {@code k} equal-height blocks but never the {@code (k+1)}-th
 *       block that makes the candidate strictly longer — an exact-{@code k} reorg was refused as
 *       too deep.
 * </ol>
 *
 * <p>The fix retains {@code k + 1} checkpoints / replacement blocks, and the follow's {@code
 * RollBackward} branch now fails closed ({@link ProtocolException}) <em>before</em> the chain store
 * or the ledger is mutated when the header monitor cannot rewind to the rollback point — instead of
 * rewinding both stores first and only then discovering the header state is gone.
 */
final class Regression_con24_1_single_peer_exact_k_rollback_and_reorg {

  private static final int K = 2;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  /**
   * A monitor with security parameter {@code k = 2} (a 160-slot randomness-stabilisation window at
   * {@code f = 1/20} recovers {@code k = 160·(1/20)/4 = 2}) and accept-all crypto, so the fold —
   * not the KES/VRF chain — is what the tests exercise.
   */
  private static HeaderMonitor monitorK2() {
    return new HeaderMonitor(
        seed(),
        0L,
        EpochSchedule.forNetwork("preview"),
        new PoolDistribution(List.of(), 0L),
        Map.of(),
        Ratio.of(1, 20),
        160L,
        129_600,
        62,
        (raw, nonce, sigma, f, kesPeriod, kesEvolutions, leadership, vrfHash) -> true);
  }

  private static BlockHeader header(long slot, int vrfFill, byte[] prevHash) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        slot, // blockNo (irrelevant to the fold)
        slot,
        prevHash,
        filled(28, 0xA1),
        filled(64, vrfFill), // per-block-distinct VRF output ⇒ a distinct fold
        1L,
        filled(32, 0x44),
        0L, // opcert counter
        9L,
        0L,
        new byte[] {(byte) vrfFill, (byte) slot}); // opaque rawHeader
  }

  private static LedgerPoint pointOf(BlockHeader h) {
    return new LedgerPoint(h.slot(), h.headerHash());
  }

  // ------------------------------------------------- HeaderMonitor: the exact-k boundary (+/-)

  @Test
  void rollingBackExactlyKBlocksKeepsTheAnchorCheckpointAndRestoresItsNonce() {
    BlockHeader b0 = header(100, 0x20, filled(32, 0x66));
    BlockHeader own1 = header(200, 0x21, b0.headerHash());
    BlockHeader own2 = header(300, 0x22, own1.headerHash());

    HeaderMonitor live = monitorK2();
    live.check(b0);
    live.check(own1);
    live.check(own2);

    // The anchor's checkpoint survives k = 2 successors (k + 1 retained checkpoints)...
    assertTrue(
        live.canRollbackTo(pointOf(b0)),
        "with k = 2 the anchor must stay rewindable after folding b0 + 2 successors");
    assertTrue(
        live.rollbackTo(pointOf(b0)),
        "rolling back exactly k = 2 blocks to the anchor must succeed");

    // ...and the rewind restores the anchor's own nonce state, not just a success flag.
    HeaderMonitor reference = monitorK2();
    reference.check(b0);
    assertEquals(
        reference.nonces(),
        live.nonces(),
        "η after the rollback must match a from-scratch fold of the anchor alone");
    assertArrayEquals(
        reference.liveEpochNonce(),
        live.liveEpochNonce(),
        "the producer-visible epoch nonce must be the anchor's");
  }

  @Test
  void rollingBackMoreThanKBlocksIsStillRefused() {
    BlockHeader b0 = header(100, 0x20, filled(32, 0x66));
    BlockHeader b1 = header(200, 0x21, b0.headerHash());
    BlockHeader b2 = header(300, 0x22, b1.headerHash());
    BlockHeader b3 = header(400, 0x23, b2.headerHash());

    HeaderMonitor live = monitorK2();
    live.check(b0);
    live.check(b1);
    live.check(b2);
    live.check(b3);

    // k + 1 = 3 blocks back is outside the retained window: the monitor must fail closed.
    assertFalse(live.canRollbackTo(pointOf(b0)), "b0 fell out of the k + 1 retained checkpoints");
    assertFalse(live.rollbackTo(pointOf(b0)), "a rollback deeper than k must still be refused");
    // The nearer boundary is intact: k blocks back (b1) still rewinds.
    assertTrue(live.canRollbackTo(pointOf(b1)), "exactly k blocks back stays rewindable");
    assertTrue(live.rollbackTo(pointOf(b1)), "rolling back exactly k blocks must succeed");
  }

  // ------------------------------------------ SinglePeerForkReorg: the exact-k boundary (+/-)

  /** A sink recording applied/rolled-back points (mirrors SinglePeerForkReorgTest's). */
  private static class RecordingSink implements BlockSink {
    final List<LedgerPoint> applied = new ArrayList<>();
    int rollbacks;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      rollbacks++;
      applied.removeIf(applied -> applied.slot() > point.slot());
    }
  }

  private static byte[] hashV(int n, int variant) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) variant;
    return h;
  }

  private static byte[] hash(int n) {
    return hashV(n, 0);
  }

  private static ChainDb.Block storedBlock(int n, int variant, byte[] prev) {
    return new ChainDb.Block(
        n, 100L * n, hashV(n, variant), prev, new byte[] {(byte) n}, new byte[] {(byte) (n + 50)});
  }

  private static ReorgCoordinator.ForkBlock fork(int n, int variant, byte[] prev) {
    return new ReorgCoordinator.ForkBlock(
        storedBlock(n, variant, prev),
        new LedgerPoint(100L * n, hashV(n, variant)),
        new byte[] {(byte) (n + 200)});
  }

  private static ChainDb openK2(Path dir) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), K);
  }

  /** Seed our own chain 0..tip into the ChainDb + sink. */
  private static void seedOurChain(ChainDb db, RecordingSink sink, int tip) {
    for (int n = 0; n <= tip; n++) {
      byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
      db.addBlock(storedBlock(n, 0, prev));
      sink.applyBlock(new LedgerPoint(100L * n, hash(n)), new byte[] {(byte) n});
    }
  }

  @Test
  void strictFollowerBuffersKBlocksThenSwitchesOnTheKPlusOneThBlock(@TempDir Path dir) {
    try (ChainDb db = openK2(dir)) {
      RecordingSink sink = new RecordingSink();
      // Our tip is own2 (block 2): the anchor b0 plus k = 2 successors.
      seedOurChain(db, sink, 2);
      // Strict Praos: abandonOurForkAtEqualHeight = false.
      SinglePeerForkReorg follower = new SinglePeerForkReorg(db, sink, false);

      // The competing branch anchored at b0, of length k + 1 = 3.
      assertEquals(
          SinglePeerForkReorg.Result.BUFFERED,
          follower.offer(fork(1, 1, hash(0)), null),
          "cand1 (shorter than our tip) is buffered");
      assertEquals(
          SinglePeerForkReorg.Result.BUFFERED,
          follower.offer(fork(2, 1, hashV(1, 1)), null),
          "cand2 (equal height, strict follower keeps ours on a tie) is buffered");
      assertEquals(
          SinglePeerForkReorg.Result.SWITCHED,
          follower.offer(fork(3, 1, hashV(2, 1)), null),
          "cand3 makes the branch strictly longer: an exact-k reorg must switch");
      assertArrayEquals(
          hashV(3, 1), db.tip().orElseThrow().hash(), "the tip is now the competing branch");
    }
  }

  @Test
  void forkAnchoredDeeperThanKIsRejectedTooDeep(@TempDir Path dir) {
    try (ChainDb db = openK2(dir)) {
      RecordingSink sink = new RecordingSink();
      // Our tip is b3 (block 3): the anchor b0 is k + 1 = 3 blocks behind it.
      seedOurChain(db, sink, 3);
      SinglePeerForkReorg follower = new SinglePeerForkReorg(db, sink, false);

      assertEquals(
          SinglePeerForkReorg.Result.REJECTED_TOO_DEEP,
          follower.offer(fork(1, 1, hash(0)), null),
          "a fork anchored more than k blocks behind our tip is refused");
      assertArrayEquals(
          hash(3), db.tip().orElseThrow().hash(), "the chain is untouched by the refused fork");
    }
  }

  // --------------------------------- the pre-mutation guard (fails closed before any mutation)

  @Test
  void guardThrowsForAnUnrewindablePointWhileLeavingBothStoresUntouched(@TempDir Path dir) {
    BlockHeader b0 = header(100, 0x20, filled(32, 0x66));
    BlockHeader b1 = header(200, 0x21, b0.headerHash());
    BlockHeader b2 = header(300, 0x22, b1.headerHash());
    BlockHeader b3 = header(400, 0x23, b2.headerHash());

    HeaderMonitor monitor = monitorK2();
    monitor.check(b0);
    monitor.check(b1);
    monitor.check(b2);
    monitor.check(b3);

    RecordingSink sink = new RecordingSink();
    byte[] b3hash;
    try (ChainDb chainDb = openK2(dir)) {
      for (BlockHeader h : List.of(b0, b1, b2, b3)) {
        chainDb.addBlock(
            new ChainDb.Block(
                (int) (h.slot() / 100) - 1,
                h.slot(),
                h.headerHash(),
                h.prevHash(),
                new byte[] {(byte) h.slot()},
                new byte[] {(byte) (h.slot() + 1)}));
        sink.applyBlock(pointOf(h), new byte[] {(byte) h.slot()});
      }
      b3hash = chainDb.tip().orElseThrow().hash();
      PraosNonces before = monitor.nonces();

      // The monitor cannot rewind to b0 (evicted from the k + 1 window): the guard — the exact
      // check the live RollBackward branch runs before touching either store — must throw...
      Point rollbackTarget = Point.at(b0.slot(), b0.headerHash());
      assertThrows(
          ProtocolException.class,
          () -> NodeFollower.guardHeaderStateRewindable(monitor, rollbackTarget),
          "an un-rewindable rollback point must fail closed");

      // ...and neither store may have moved.
      assertArrayEquals(b3hash, chainDb.tip().orElseThrow().hash(), "the chain store is untouched");
      assertEquals(0, sink.rollbacks, "the ledger sink is untouched");
      assertEquals(before, monitor.nonces(), "the header state itself is untouched");
    }
  }

  @Test
  void guardLetsRewindablePointsNullMonitorAndOriginThrough() {
    BlockHeader b0 = header(100, 0x20, filled(32, 0x66));
    BlockHeader b1 = header(200, 0x21, b0.headerHash());
    HeaderMonitor monitor = monitorK2();
    monitor.check(b0);
    monitor.check(b1);

    // A retained point, a point at/above the last folded slot, a missing monitor and ORIGIN are
    // all accepted: the guard only fires when state would actually be lost.
    NodeFollower.guardHeaderStateRewindable(monitor, Point.at(100, b0.headerHash()));
    NodeFollower.guardHeaderStateRewindable(monitor, Point.at(200, b1.headerHash()));
    NodeFollower.guardHeaderStateRewindable(monitor, Point.at(500, filled(32, 0x09)));
    NodeFollower.guardHeaderStateRewindable(null, Point.at(50, filled(32, 0x7E)));
    NodeFollower.guardHeaderStateRewindable(monitor, Point.ORIGIN);
  }

  // ------------------------------------------------- live: a RollBackward past the window (-)

  /**
   * A sink that also reports its live applied point, so the follow resumes from it like a real
   * overlay sink.
   */
  private static final class LiveSink extends RecordingSink {
    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return applied.isEmpty() ? Optional.empty() : Optional.of(applied.getLast());
    }
  }

  /**
   * (−) The peer serves {@code b0..b3} (folded, adopted), then reorgs below the monitor's retained
   * window — rolling its own chain back to {@code b0} and serving a replacement branch. The first
   * {@code RollBackward} to {@code b0} must fail closed with a {@link ProtocolException} (killing
   * only that connection: the follow reconnects) while the chain store keeps {@code b3}, the ledger
   * is never rolled back, and the header nonces still describe the adopted chain.
   *
   * <p>Pre-fix this fails: with no pre-mutation guard the follow rolls the chain store back to
   * {@code b0} (and rewinds the ledger) before the header state refuses — the tip assertion below
   * observes {@code b0}, not {@code b3}.
   */
  @Test
  @Timeout(120)
  void liveRollBackwardBeyondRetainedHistoryLeavesBothStoresUntouched(@TempDir Path dir)
      throws Exception {
    List<ChainDb.Block> peer = peerChain();
    ChainDb.Block b0 = peer.get(0);
    ChainDb.Block b3 = peer.get(3);
    HeaderMonitor live = monitorK2();
    LiveSink sink = new LiveSink();
    List<Integer> halts = new CopyOnWriteArrayList<>();
    NodeFatal.Halter previous = NodeFatal.arm(halts::add);
    // Note: the client chain store keeps a WIDE rollback window on purpose. With a
    // store window as narrow as the monitor's, the store itself would refuse the 3-deep
    // rollback and the test would never reach the header-state guard — the defect the guard
    // closes is exactly a store that accepts a rollback the monitor cannot rewind.
    try (ChainDb serverChain = serverChain(dir, peer);
        ChainDb clientChain = new ChainDb(new ImmutableDb(dir.resolve("client")), 2160)) {
      Upstream upstream = new Upstream(serverChain);
      AtomicBoolean running = new AtomicBoolean(true);
      AtomicReference<Throwable> escaped = new AtomicReference<>();
      Thread follower = null;
      try {
        FollowParams params =
            FollowParams.builder(
                    NodeAppLoopbackBind.host(), upstream.port(), 2L, clientChain, running::get, 200)
                .withFallbackStart(Point.ORIGIN)
                .withHeaderMonitor(live)
                .withLedger(sink)
                .withDumpDir(dir.resolve("dump"))
                .build();
        follower =
            Thread.ofVirtual()
                .name("test-con24-1-single-peer")
                .start(
                    () -> {
                      try {
                        NodeFollower.follow(params);
                      } catch (Throwable t) {
                        escaped.set(t);
                      }
                    });
        await(() -> tipNo(clientChain) == 3, 30_000);
        assertEquals(3, tipNo(clientChain), "precondition: the peer's chain b0..b3 is adopted");
        assertEquals(4L, live.checkedCount(), "precondition: every header was folded once");

        // The peer reorgs below the monitor's retained window: back to b0, then a new branch.
        assertTrue(serverChain.rollbackTo(b0.hash()), "fixture: the server rolls back to b0");
        ChainDb.Block b1p = block(bare(1, 200, b0.hash(), 0x51));
        ChainDb.Block b2p = block(bare(2, 300, b1p.hash(), 0x52));
        assertTrue(serverChain.addBlock(b1p), "fixture: the server extends its new branch");
        assertTrue(serverChain.addBlock(b2p), "fixture: the server extends its new branch");

        // The guard's ProtocolException ends the connection; the follow reconnects. A second
        // server-side connection proves the RollBackward was delivered and refused.
        await(() -> upstream.connections() >= 2, 30_000);
        assertTrue(
            upstream.connections() >= 2,
            "the refused RollBackward must drop the connection and the follow must reconnect");
        // Let the reconnect settle (re-anchor at the new fork, refuse it as too deep, idle).
        Thread.sleep(4_000);

        assertArrayEquals(
            b3.hash(),
            clientChain.tip().orElseThrow().hash(),
            "the chain store still holds b3: the refused rollback mutated nothing");
        assertEquals(0, sink.rollbacks, "the ledger was never rolled back");
        HeaderMonitor reference = monitorK2();
        for (ChainDb.Block block : peer) {
          reference.check(BlockHeader.decode(block.header()));
        }
        assertEquals(
            reference.nonces(),
            live.nonces(),
            "the header nonces still describe the adopted chain b0..b3");
      } finally {
        running.set(false);
        upstream.close();
        if (follower != null) {
          follower.interrupt();
          follower.join(20_000);
        }
      }
      assertTrue(follower != null && !follower.isAlive(), "the follow has stopped");
      assertNull(escaped.get(), "the follow did not fail");
      assertEquals(List.of(), halts, "nothing halted the node");
    } finally {
      NodeFatal.arm(previous);
    }
  }

  // ---------------- S4b follow-level rollback order: the rewind runs first (+/-) ---------------

  /**
   * A sink that pins the S4b rewind-then-ledger-rollback order at the instant the real follow
   * rolls the ledger back: it asserts the header monitor is ALREADY rewound (its nonces equal a
   * from-scratch fold of the rollback target, and the frozen next-epoch η is unfrozen again)
   * while the ledger rollback runs. If the order regressed (ledger first, monitor after), the sink
   * would observe the rolled-off tip's η. Failures are captured, never thrown: throwing on the
   * follow thread would drop the connection instead of reporting the order violation.
   */
  private static final class RewindOrderSink extends RecordingSink {
    final HeaderMonitor live;
    final BlockHeader rollbackTarget;
    final AtomicBoolean rolledBack = new AtomicBoolean();
    final AtomicReference<AssertionError> orderFailure = new AtomicReference<>();

    RewindOrderSink(HeaderMonitor live, BlockHeader rollbackTarget) {
      this.live = live;
      this.rollbackTarget = rollbackTarget;
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return applied.isEmpty() ? Optional.empty() : Optional.of(applied.getLast());
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      if (point.slot() >= 0) {
        try {
          HeaderMonitor reference = monitorK2();
          reference.check(rollbackTarget);
          assertEquals(
              reference.nonces(),
              live.nonces(),
              "the monitor is rewound before the ledger rolls back");
          assertTrue(
              live.epochSnapshot().forEpoch(live.currentEpoch() + 1) == null,
              "the rewound η is unfrozen again: the next epoch's η is not determined at the target");
        } catch (AssertionError order) {
          orderFailure.set(order);
        }
      }
      super.rollbackTo(point);
      // After the super call: the main thread wakes on this flag and reads the plain
      // applied/rollbacks fields, which must already reflect the rollback (load flake).
      rolledBack.set(true);
    }
  }

  /**
   * The peer's chain b0..b2 hugging preview's epoch-5 boundary (first slot 432000, epoch length
   * 86400): b0 at 431700 sits before the 160-slot randomness-stabilisation window (epoch 5's η
   * unfrozen), b1 at 431850 and b2 at 431900 sit past it (frozen). A rollback from b2 to b0
   * drops exactly k = 2 blocks and crosses the freeze.
   */
  private static List<ChainDb.Block> peerChainNearFreeze() {
    List<ChainDb.Block> chain = new ArrayList<>();
    byte[] prev = GENESIS_MARKER;
    long[] slots = {431_700L, 431_850L, 431_900L};
    int[] vrf = {0x20, 0x21, 0x22};
    for (int n = 0; n < 3; n++) {
      ChainDb.Block block = block(bare(n, slots[n], prev, vrf[n]));
      chain.add(block);
      prev = block.hash();
    }
    return chain;
  }

  /**
   * S4b follow-level rollback order (Fable R2 nit 1): the real follow rewinds the header monitor
   * BEFORE the ledger rollback across the η freeze, and the ledger rollback still runs.
   *
   * <p>Positive: the peer serves b0..b2 (b0 unfrozen, b1/b2 with epoch 5's η frozen), then rolls
   * back to b0. Inside the ledger's {@code rollbackTo} the monitor must already name b0 — the
   * republished tip carries the rewound η, not the rolled-off tip's.
   *
   * <p>Negative: the rewind-first reorder keeps the ledger rollback — the sink records exactly
   * one rollback trimmed to b0 while the monitor rests rewound. (A rewind that itself throws
   * past the guard is unreachable with real components: the guard and the rewind agree by
   * construction and both callees are non-throwing — so the reachable half of the compensation
   * contract is that a successful rewind never drops the ledger rollback.)
   */
  @Test
  @Timeout(120)
  void rollbackAcrossTheFreezeRewindsTheMonitorBeforeTheLedgerRollsBack(@TempDir Path dir)
      throws Exception {
    List<ChainDb.Block> peer = peerChainNearFreeze();
    ChainDb.Block b0 = peer.get(0);
    BlockHeader b0header = BlockHeader.decode(b0.header());
    HeaderMonitor live = monitorK2();
    RewindOrderSink sink = new RewindOrderSink(live, b0header);
    List<Integer> halts = new CopyOnWriteArrayList<>();
    NodeFatal.Halter previous = NodeFatal.arm(halts::add);
    try (ChainDb serverChain = serverChain(dir, peer);
        ChainDb clientChain = new ChainDb(new ImmutableDb(dir.resolve("client")), 2160)) {
      Upstream upstream = new Upstream(serverChain);
      AtomicBoolean running = new AtomicBoolean(true);
      AtomicReference<Throwable> escaped = new AtomicReference<>();
      Thread follower = null;
      try {
        FollowParams params =
            FollowParams.builder(
                    NodeAppLoopbackBind.host(), upstream.port(), 2L, clientChain, running::get, 200)
                .withFallbackStart(Point.ORIGIN)
                .withHeaderMonitor(live)
                .withLedger(sink)
                .withDumpDir(dir.resolve("dump"))
                .build();
        follower =
            Thread.ofVirtual()
                .name("test-con24-1-rollback-order")
                .start(
                    () -> {
                      try {
                        NodeFollower.follow(params);
                      } catch (Throwable t) {
                        escaped.set(t);
                      }
                    });
        await(() -> tipNo(clientChain) == 2 && sink.applied.size() == 3, 30_000);
        assertEquals(3L, live.checkedCount(), "precondition: every header was folded once");
        assertEquals(4L, live.currentEpoch(), "precondition: the chain sits in preview epoch 4");
        // Precondition: the freeze was crossed — epoch 5's η is frozen at the tip...
        assertTrue(
            live.epochSnapshot().forEpoch(5) != null,
            "precondition: epoch 5's η is frozen at the tip b2");
        // ...but b0 sits before the window, so a from-scratch fold of b0 leaves it unfrozen.
        HeaderMonitor atB0 = monitorK2();
        atB0.check(b0header);
        assertTrue(
            atB0.epochSnapshot().forEpoch(5) == null,
            "precondition: the rollback crosses the η freeze");

        assertTrue(serverChain.rollbackTo(b0.hash()), "fixture: the server rolls back to b0");
        await(sink.rolledBack::get, 30_000);

        // Positive: the monitor was already rewound when the ledger rolled back.
        assertNull(sink.orderFailure.get(), "the rewind ran before the ledger rollback");
        // Negative: the ledger rollback still ran, trimmed to the rollback point.
        assertEquals(1, sink.rollbacks, "the rewind-first reorder keeps the ledger rollback");
        assertEquals(
            List.of(pointOf(b0header)),
            sink.applied,
            "the ledger rests trimmed to the rollback point");
        assertEquals(atB0.nonces(), live.nonces(), "the monitor rests rewound at b0");
      } finally {
        running.set(false);
        upstream.close();
        if (follower != null) {
          follower.interrupt();
          follower.join(20_000);
        }
      }
      assertTrue(follower != null && !follower.isAlive(), "the follow has stopped");
      assertNull(escaped.get(), "the follow did not fail");
      assertEquals(List.of(), halts, "nothing halted the node");
    } finally {
      NodeFatal.arm(previous);
    }
  }

  // ---- the live-follow harness (as Regression_d1_first_followed_block_header_state) ------------

  private static long tipNo(ChainDb chain) {
    return chain.tip().map(b -> b.blockNo()).orElse(-1L);
  }

  private static void await(BooleanSupplier cond, long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    while (!cond.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
  }

  /**
   * The peer's store: its whole chain from the genesis. Opened with a large rollback window so the
   * fixture itself can reorg deeply mid-test; the <em>client's</em> k = 2 window is what the test
   * exercises.
   */
  private static ChainDb serverChain(Path dir, List<ChainDb.Block> chain) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("server")), 2160);
    for (ChainDb.Block block : chain) {
      assertTrue(db.addBlock(block), "fixture: the peer's chain links");
    }
    return db;
  }

  /** A ServerSocket upstream serving {@code chain} over ChainSync and BlockFetch. */
  private static final class Upstream implements AutoCloseable {
    private final ServerSocket serverSocket;
    private final ChainDbChainReader reader;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final AtomicInteger connections = new AtomicInteger();

    Upstream(ChainDb chain) throws Exception {
      this.serverSocket = NodeAppLoopbackBind.serverSocket();
      this.reader = new ChainDbChainReader(chain);
      Thread.ofVirtual().name("con24-1-upstream-accept").start(this::acceptLoop);
    }

    int port() {
      return serverSocket.getLocalPort();
    }

    int connections() {
      return connections.get();
    }

    private void acceptLoop() {
      while (running.get()) {
        try {
          Socket socket = serverSocket.accept();
          Thread.ofVirtual().name("con24-1-upstream-serve").start(() -> serve(socket));
        } catch (Exception closed) {
          return;
        }
      }
    }

    private void serve(Socket socket) {
      connections.incrementAndGet();
      try {
        socket.setTcpNoDelay(true);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        HandshakeResult hs =
            HandshakeServer.respond(mux.responderChannel(MiniProtocolId.HANDSHAKE), 2L);
        if (!(hs instanceof HandshakeResult.Accepted)) {
          return;
        }
        Thread.ofVirtual()
            .start(new KeepAliveServer(mux.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);
        Thread.ofVirtual()
            .start(
                new ChainSyncServer(mux.responderChannel(MiniProtocolId.CHAIN_SYNC), reader)::run);
        Thread.ofVirtual()
            .start(
                new BlockFetchServer(mux.responderChannel(MiniProtocolId.BLOCK_FETCH), reader)
                    ::run);
        while (running.get() && !mux.isClosed()) {
          Thread.sleep(50);
        }
      } catch (Exception ended) {
        // the follow dropped us / we were closed
      } finally {
        try {
          socket.close();
        } catch (Exception ignored) {
          // best effort
        }
      }
    }

    @Override
    public void close() {
      running.set(false);
      try {
        serverSocket.close();
      } catch (Exception ignored) {
        // best effort
      }
    }
  }

  // ---- blocks (as Regression_d1_first_followed_block_header_state) ------------------------------

  private static final List<byte[]> EMPTY_BODY_SEGMENTS =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  private static final byte[] GENESIS_MARKER = new byte[0]; // prev_hash encoded as CBOR null

  /**
   * The peer's chain from the genesis: blocks 0 to 3 at slots 100 to 400. Block 0 has a null
   * prev_hash; each block has its own VRF output, so each fold is distinct.
   */
  private static List<ChainDb.Block> peerChain() {
    List<ChainDb.Block> chain = new ArrayList<>();
    byte[] prev = GENESIS_MARKER;
    int[] vrf = {0x20, 0x21, 0x22, 0x23};
    for (int n = 0; n <= 3; n++) {
      ChainDb.Block block = block(bare(n, 100L * (n + 1), prev, vrf[n]));
      chain.add(block);
      prev = block.hash();
    }
    return chain;
  }

  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  /** A bare Conway header {@code [header_body(10), kes_signature]}. */
  private static byte[] bare(long blockNo, long slot, byte[] prevHash, int vrf) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeEncoded(
            prevHash.length == 0
                ? new byte[] {(byte) 0xf6}
                : new CborWriter().writeBytes(prevHash).toByteArray())
        .writeBytes(filled(32, 0xA0))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, vrf))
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

  /** The stored block: the ns8 ChainSync header and the Conway block BlockFetch serves. */
  private static ChainDb.Block block(byte[] bare) {
    byte[] ns8 =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockHeader.CONWAY_ERA)
            .writeEncoded(bare)
            .toByteArray();
    BlockHeader h = BlockHeader.decode(ns8);
    byte[] body =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(bare)
            .writeArrayHeader(0)
            .writeArrayHeader(0)
            .writeMapHeader(0)
            .writeArrayHeader(0)
            .toByteArray();
    return new ChainDb.Block(h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), ns8, body);
  }
}
