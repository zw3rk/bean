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
import static org.junit.jupiter.api.Assertions.assertNull;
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
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.node.p2p.ShadowGovernor;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for DEF-01 / R-M1b/c: candidate fall-through and CANNOT_FETCH penalization.
 *
 * <p>When the strict fork-choice selection winner fails to serve block bodies ({@code
 * CANNOT_FETCH}), selection must NOT abort and wait 200ms; it must:
 *
 * <ol>
 *   <li>Increment {@code consecutiveCannotFetch} and record failure in {@code peerMetrics}.
 *   <li>Fall through in the SAME tick to the next candidate whose tip beats our chain.
 *   <li>Successfully adopt the chain via the second peer and clear failing state.
 * </ol>
 */
final class Regression_rm1_cannot_fetch_fallthrough {

  private static final byte[] ISSUER = filled(32, 0xA0);
  private static final Tip PEER_TIP_AHEAD = new Tip(Point.at(1000, filled(32, 0x99)), 10);
  private static final List<byte[]> EMPTY_BODY_SEGMENTS =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  @Test
  @Timeout(30)
  void winnerRefusesBodies_fallsThroughToSecondBestCandidateInSameTick(
      @TempDir java.nio.file.Path dir) throws Exception {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    for (int n = 0; n <= 3; n++) {
      byte[] h = hdr(n, 100L * n, prev, 0x40);
      db.addBlock(toBlock(h));
      prev = BlockHeader.decode(h).headerHash();
    }
    byte[] tip3 = db.tip().orElseThrow().hash(); // our tip at block 3

    byte[] h4 = hdr(4, 400, tip3, 0x40);
    byte[] h5 = hdr(5, 500, BlockHeader.decode(h4).headerHash(), 0x40);
    byte[] h6 = hdr(6, 600, BlockHeader.decode(h5).headerHash(), 0x40);

    // peerNExtended: the follower has put h6 on peer N's candidate fragment (see ScriptedPeer). The
    // first selection tick must see BOTH fragments at block 6: had peer2's fragment still been at
    // block 5, the fall-through would adopt only to 5 and a later tick would retry peer1 (a second
    // CANNOT_FETCH) — correct follower behaviour, but not the single-tick schedule pinned here.
    CountDownLatch peer1Extended = new CountDownLatch(1);
    CountDownLatch peer2Extended = new CountDownLatch(1);
    CountDownLatch peer1Flushed = new CountDownLatch(1);

    // Peer 1 (winner in candidateTips TreeMap): advertises 4, 5, 6; refuses bodies (CANNOT_FETCH)
    ScriptedPeer peer1 =
        new ScriptedPeer(
            Point.at(300, tip3),
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(300, tip3), PEER_TIP_AHEAD),
                new ChainSyncMessage.RollForward(h4, PEER_TIP_AHEAD),
                new ChainSyncMessage.RollForward(h5, PEER_TIP_AHEAD),
                new ChainSyncMessage.RollForward(h6, PEER_TIP_AHEAD),
                new ChainSyncMessage.AwaitReply()),
            /* serveBodies= */ false,
            /* onExtended= */ peer1Extended::countDown,
            /* beforeAwaitReply= */ () -> {
              try {
                assertTrue(peer2Extended.await(10, TimeUnit.SECONDS));
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            },
            /* afterFlush= */ peer1Flushed::countDown);

    // Peer 2: advertises 4, 5, 6; serves bodies (SWITCHED)
    ScriptedPeer peer2 =
        new ScriptedPeer(
            Point.at(300, tip3),
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(300, tip3), PEER_TIP_AHEAD),
                new ChainSyncMessage.RollForward(h4, PEER_TIP_AHEAD),
                new ChainSyncMessage.RollForward(h5, PEER_TIP_AHEAD),
                new ChainSyncMessage.RollForward(h6, PEER_TIP_AHEAD),
                new ChainSyncMessage.AwaitReply()),
            /* serveBodies= */ true,
            /* onExtended= */ peer2Extended::countDown,
            /* beforeAwaitReply= */ () -> {
              try {
                assertTrue(peer1Flushed.await(10, TimeUnit.SECONDS));
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            },
            /* afterFlush= */ () -> {});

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
            // Depth 1 (the default) is what ScriptedPeer's extended signal relies on.
            MultiPeerConfig.builder().activeSlotsPerSecond(0.05).pipelineDepth(1).build());

    AtomicBoolean run1 = new AtomicBoolean(true);
    AtomicBoolean run2 = new AtomicBoolean(true);

    Thread t1 =
        Thread.ofVirtual()
            .start(
                () -> {
                  follower.runPeer("peer1-bad", () -> run1.get() && !peer1.drained());
                });
    Thread t2 =
        Thread.ofVirtual()
            .start(
                () -> {
                  follower.runPeer("peer2-good", () -> run2.get() && !peer2.drained());
                });

    // Assert on a quiescent follower: both peer threads have finished (bounded by @Timeout).
    t1.join();
    t2.join();

    // Assertions:
    // (1) In the first selection tick (whichever peer's flush runs it), peer1 wins the equal-tip
    // tie by name, refuses bodies, and the fall-through adopted block 6 via peer2 in that tick
    assertEquals(6, db.tip().orElseThrow().blockNo(), "adopted peer2's chain to block 6");

    // (2) peer1 was penalized with CANNOT_FETCH
    assertEquals(
        1,
        follower.consecutiveCannotFetch("peer1-bad"),
        "peer1 recorded 1 consecutive CANNOT_FETCH");
    assertEquals(
        1,
        follower.peerMetrics().failures(ShadowGovernor.addressFor("peer1-bad")),
        "peer1 recorded failure in peerMetrics");

    // (3) peer2 succeeded and has 0 consecutive CANNOT_FETCH
    assertEquals(
        0, follower.consecutiveCannotFetch("peer2-good"), "peer2 has 0 consecutive CANNOT_FETCH");

    // (4) Successful adoption cleared the failing outcome
    assertNull(follower.lastAdoptStuckOutcome(), "successful adoption cleared failing outcome");

    db.close();
  }

  private static final class ScriptedPeer extends SplitPeerSessionAdapter {
    private final Point intersect;
    private final ArrayDeque<ChainSyncMessage> queue;
    private final List<byte[]> streamed = new ArrayList<>();
    private final boolean serveBodies;
    private final Runnable onExtended;
    private boolean extendedSignalled;
    private final Runnable beforeAwaitReply;
    private final Runnable afterFlush;

    ScriptedPeer(
        Point intersect,
        List<ChainSyncMessage> script,
        boolean serveBodies,
        Runnable onExtended,
        Runnable beforeAwaitReply,
        Runnable afterFlush) {
      this.intersect = intersect;
      this.queue = new ArrayDeque<>(script);
      this.serveBodies = serveBodies;
      this.onExtended = onExtended;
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
      // With pipeline depth 1 the follower requests the next message only after handle() returned
      // for the previous one, so the request after the third RollForward proves h6 is on this
      // peer's fragment. Signalling when h6 is merely handed out (before it is extended) let the
      // other peer's selection tick see this fragment one block short.
      if (streamed.size() == 3 && !extendedSignalled) {
        extendedSignalled = true;
        onExtended.run();
      }
      if (queue.isEmpty()) {
        afterFlush.run();
        return new ChainSyncMessage.Done();
      }
      ChainSyncMessage peek = queue.peek();
      if (peek instanceof ChainSyncMessage.AwaitReply) {
        beforeAwaitReply.run();
      }
      ChainSyncMessage msg = queue.removeFirst();
      if (msg instanceof ChainSyncMessage.RollForward rf) {
        streamed.add(rf.header());
      }
      return msg;
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      if (!serveBodies) {
        return List.of();
      }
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
    public void close() {}
  }

  private static byte[] bodyFor(BlockHeader h) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(com.zw3rk.bean.network.protocols.blockfetch.BlockView.CONWAY_BLOCK)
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
