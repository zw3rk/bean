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
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS81 item 1 (owner decision 2026-10-01): the check of a fetched block body against its header is
 * per-connection work, as upstream's BlockFetch client does it ({@code ouroboros-network-1.2.0.0}
 * {@code ouroboros-network/lib/Ouroboros/Network/BlockFetch/Client.hs:257-258}: {@code unless
 * (blockMatchesHeader header block) $ throwIO BlockFetchProtocolFailureInvalidBody}, on the
 * per-peer client thread, so the connection handler's rethrow policy ends only that peer).
 *
 * <p>Before WS81 the multi-peer path fetched the bodies on the per-connection fetch task but ran
 * the check on the caller: the {@code chain-select} ticker or a peer's flush, inside fork
 * selection, which WS78 made node-wide. So an {@link Error} from one peer's body halted the node,
 * and an invalid body (an exception) only skipped the candidate without ending the connection.
 *
 * <p>Two peers offer a better chain than ours. The winner ({@code peer1}, the longer fork) serves
 * bodies whose check fails; the check is the production sequence ({@link
 * MultiPeerFollower#verifyFetchedForkBlock}), and its D-BSIZE judge ({@link
 * MultiPeerFollower#setBlockBodySizeJudge}) raises the failure for {@code peer1}'s blocks only. The
 * other peer's chain must still be adopted in the same tick, the node must not halt, and {@code
 * peer1}'s connection must end, counted and logged.
 */
final class Regression_ws81_multipeer_body_check_is_per_connection {

  /** The per-connection role a failed body check is counted under. */
  private static final String ROLE = "fetched-body-check";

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

  /** − An Error raised by the check of one peer's body: no halt, that peer ends, the other wins. */
  @Test
  @Timeout(60)
  void anErrorInOnePeersBodyCheckEndsThatConnectionAndTheOtherPeerIsAdopted(@TempDir Path dir)
      throws Exception {
    Outcome o = run(dir, () -> new StackOverflowError("injected in peer1's body check"));
    assertEquals(List.of(), halts, "a peer's body check failing must never halt the node");
    assertEquals(6, o.tipBlockNo, "the other peer's chain is adopted (block 6)");
    assertTrue(o.tipIsPeer2, "the adopted tip is peer2's block 6, not peer1's fork");
    assertTrue(o.peer1EndedByCheck, "peer1's connection ended (closed off its own thread)");
    assertFalse(o.peer2EndedByCheck, "peer2's connection is untouched");
    assertTrue(o.counted >= 1, "the failure is counted under " + ROLE + ": " + o.counted);
  }

  /**
   * − An invalid body (the check throws an exception, as the D-BSIZE judge does under enforcement)
   * ends that peer's connection too, as upstream's {@code throwIO} does — before WS81 it only
   * skipped the candidate and kept the connection.
   */
  @Test
  @Timeout(60)
  void anInvalidBodyEndsThatConnectionAndTheOtherPeerIsAdopted(@TempDir Path dir) throws Exception {
    Outcome o = run(dir, () -> new ProtocolException("injected: peer1's body is invalid"));
    assertEquals(List.of(), halts);
    assertEquals(6, o.tipBlockNo, "the other peer's chain is adopted (block 6)");
    assertTrue(o.tipIsPeer2);
    assertTrue(o.peer1EndedByCheck, "an invalid body ends that peer's connection");
    assertFalse(o.peer2EndedByCheck, "peer2's connection is untouched");
    assertTrue(o.counted >= 1, "the failure is counted under " + ROLE + ": " + o.counted);
  }

  /** + The check runs on the per-connection fetch task, never on a peer's follow thread. */
  @Test
  @Timeout(60)
  void theBodyCheckRunsOnTheFetchTaskNotOnThePeerThread(@TempDir Path dir) throws Exception {
    Outcome o = run(dir, () -> new ProtocolException("injected: peer1's body is invalid"));
    assertFalse(o.checkThreads.isEmpty(), "the check ran");
    for (Thread t : o.checkThreads) {
      assertFalse(
          o.peerThreads.contains(t),
          "the body check ran on a peer's follow thread (" + t + "), not on the fetch task");
    }
  }

  private record Outcome(
      long tipBlockNo,
      boolean tipIsPeer2,
      boolean peer1EndedByCheck,
      boolean peer2EndedByCheck,
      long counted,
      List<Thread> checkThreads,
      Set<Thread> peerThreads) {}

  private Outcome run(Path dir, Supplier<Throwable> peer1Failure) throws Exception {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    try {
      byte[] prev = new byte[0];
      for (int n = 0; n <= 3; n++) {
        byte[] h = hdr(n, 100L * n, prev, 0x40);
        db.addBlock(toBlock(h));
        prev = BlockHeader.decode(h).headerHash();
      }
      byte[] tip3 = db.tip().orElseThrow().hash();

      // peer1: a LONGER fork (4 blocks) — the winner. peer2: 3 blocks on another branch.
      List<byte[]> fork1 = chain(tip3, 4, 0x41);
      List<byte[]> fork2 = chain(tip3, 3, 0x42);
      Set<String> peer1Hashes = ConcurrentHashMap.newKeySet();
      for (byte[] h : fork1) {
        peer1Hashes.add(HexFormat.of().formatHex(BlockHeader.decode(h).headerHash()));
      }

      CountDownLatch peer1Streamed = new CountDownLatch(1);
      CountDownLatch peer2Streamed = new CountDownLatch(1);
      CountDownLatch peer1Flushed = new CountDownLatch(1);
      ScriptedPeer peer1 =
          new ScriptedPeer(
              Point.at(300, tip3),
              fork1,
              peer1Streamed::countDown,
              () -> await(peer2Streamed),
              peer1Flushed::countDown);
      ScriptedPeer peer2 =
          new ScriptedPeer(
              Point.at(300, tip3),
              fork2,
              peer2Streamed::countDown,
              () -> await(peer1Flushed),
              () -> {});
      Map<String, MultiPeerFollower.PeerSession> sessions =
          Map.of("peer1-bad", peer1, "peer2-good", peer2);
      MultiPeerFollower follower =
          new MultiPeerFollower(
              db,
              new ReorgCoordinator(db, new NoopSink()),
              new MultiPeerSelection(ChainOrder.conway()),
              validatorFactory(),
              8,
              sessions::get,
              Point.ORIGIN,
              0L,
              MultiPeerConfig.builder().activeSlotsPerSecond(0.05).build());

      List<Thread> checkThreads = new CopyOnWriteArrayList<>();
      BiConsumer<BlockView, Point> judge =
          (view, point) -> {
            checkThreads.add(Thread.currentThread());
            if (peer1Hashes.contains(HexFormat.of().formatHex(point.hash()))) {
              Throwable t = peer1Failure.get();
              if (t instanceof Error e) {
                throw e;
              }
              throw (RuntimeException) t;
            }
          };
      follower.setBlockBodySizeJudge(judge);

      long before = PeerThreadFailures.shared().failures(ROLE);
      Thread t1 =
          Thread.ofVirtual().start(() -> follower.runPeer("peer1-bad", () -> !peer1.drained()));
      Thread t2 =
          Thread.ofVirtual().start(() -> follower.runPeer("peer2-good", () -> !peer2.drained()));
      t1.join(20_000);
      t2.join(20_000);

      byte[] peer2Tip = BlockHeader.decode(fork2.get(2)).headerHash();
      var tip = db.tip().orElseThrow();
      return new Outcome(
          tip.blockNo(),
          Arrays.equals(peer2Tip, tip.hash()),
          closedOffItsThread(peer1, t1),
          closedOffItsThread(peer2, t2),
          PeerThreadFailures.shared().failures(ROLE) - before,
          checkThreads,
          Set.of(t1, t2));
    } finally {
      db.close();
    }
  }

  /**
   * Whether the session was closed by a thread other than its own follow thread. The follow thread
   * closes its session when it ends (try-with-resources); the body check closes it from the fetch
   * task.
   */
  private static boolean closedOffItsThread(ScriptedPeer peer, Thread followThread) {
    return peer.closers.stream().anyMatch(t -> t != followThread);
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * {@code n} headers on top of {@code parent}, slots 400, 500, … ({@code vrf} tells forks apart).
   */
  private static List<byte[]> chain(byte[] parent, int n, int vrf) {
    List<byte[]> out = new ArrayList<>();
    byte[] prev = parent;
    for (int i = 0; i < n; i++) {
      byte[] h = hdr(4 + i, 400L + 100L * i, prev, vrf);
      out.add(h);
      prev = BlockHeader.decode(h).headerHash();
    }
    return out;
  }

  // ---- fixtures (as Regression_rm1_cannot_fetch_fallthrough) ---------------------------------

  private static final byte[] ISSUER = filled(32, 0xA0);
  private static final Tip PEER_TIP_AHEAD = new Tip(Point.at(1000, filled(32, 0x99)), 10);
  private static final List<byte[]> EMPTY_BODY_SEGMENTS =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  /** Streams its headers, then (after the choreography hook) AwaitReply; serves their bodies. */
  private static final class ScriptedPeer extends SplitPeerSessionAdapter {
    private final Point intersect;
    private final ArrayDeque<ChainSyncMessage> queue = new ArrayDeque<>();
    private final List<byte[]> streamed = new ArrayList<>();
    private final int forwards;
    private final Runnable onStreamed;
    private final Runnable beforeAwaitReply;
    private final Runnable afterFlush;
    final List<Thread> closers = new CopyOnWriteArrayList<>();

    ScriptedPeer(
        Point intersect,
        List<byte[]> headers,
        Runnable onStreamed,
        Runnable beforeAwaitReply,
        Runnable afterFlush) {
      this.intersect = intersect;
      queue.add(new ChainSyncMessage.RollBackward(intersect, PEER_TIP_AHEAD));
      for (byte[] h : headers) {
        queue.add(new ChainSyncMessage.RollForward(h, PEER_TIP_AHEAD));
      }
      queue.add(new ChainSyncMessage.AwaitReply());
      this.forwards = headers.size();
      this.onStreamed = onStreamed;
      this.beforeAwaitReply = beforeAwaitReply;
      this.afterFlush = afterFlush;
    }

    boolean drained() {
      return queue.isEmpty();
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      return new ChainSyncMessage.IntersectFound(intersect, PEER_TIP_AHEAD);
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      if (queue.isEmpty()) {
        afterFlush.run();
        return new ChainSyncMessage.Done();
      }
      if (queue.peek() instanceof ChainSyncMessage.AwaitReply) {
        beforeAwaitReply.run();
      }
      ChainSyncMessage msg = queue.removeFirst();
      if (msg instanceof ChainSyncMessage.RollForward rf) {
        streamed.add(rf.header());
        if (streamed.size() == forwards) {
          onStreamed.run();
        }
      }
      return msg;
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      List<byte[]> out = new ArrayList<>();
      for (byte[] ns8 : streamed) {
        BlockHeader h = BlockHeader.decode(ns8);
        if (h.slot() >= from.slotNo() && h.slot() <= to.slotNo()) {
          out.add(bodyFor(h));
        }
      }
      return out;
    }

    @Override
    public void close() {
      closers.add(Thread.currentThread());
    }
  }

  private static byte[] bodyFor(BlockHeader h) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(h.rawHeader())
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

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

  private static byte[] bare(long blockNo, long slot, byte[] prevHash, int vrf) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeEncoded(prevHash.length == 0 ? new byte[] {(byte) 0xf6} : new CborWriter().writeBytes(prevHash).toByteArray())
        .writeBytes(ISSUER)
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

  private static byte[] hdr(long blockNo, long slot, byte[] prevHash, int vrf) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bare(blockNo, slot, prevHash, vrf))
        .toByteArray();
  }

  private static ChainDb.Block toBlock(byte[] ns8) {
    BlockHeader h = BlockHeader.decode(ns8);
    return new ChainDb.Block(
        h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), ns8, new byte[] {0x01});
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

  private static final class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }
}
