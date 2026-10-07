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
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>F-TICK</b> — the DEF-01 same-tick fall-through must not multiply the #125 fetch budget.
 *
 * <p>#125 bounds one reorg body fetch to {@code REORG_FETCH_BUDGET_MILLIS} (4 s) because the fetch
 * runs inside {@code selectionMonitor}: a hung peer must cost one skipped switch, not a frozen
 * adopted tip. DEF-01 then made a {@code CANNOT_FETCH} fall through, in the same tick, to the next
 * candidate that beats our tip. A budget timeout is a {@code CANNOT_FETCH}, so N candidates on
 * hung peers held the monitor for N × 4 s. The monitor is taken by the selection ticker AND by
 * every peer thread's {@code flush}, so those peers' chain-sync loops stall for the whole hold.
 *
 * <p>The test counts how many hung fetches ONE selection tick starts. It forces the shape
 * deterministically: three peers serve the same chain ahead of ours and park after their first
 * flush (their fragments stay live); only then do their body fetches start to hang, and the test
 * thread runs a single {@code selectAndMaybeSwitch}.
 */
final class Regression_ftick_fallthrough_respects_the_fetch_budget {

  private static final byte[] ISSUER = filled(32, 0xA0);
  private static final Tip PEER_TIP_AHEAD = new Tip(Point.at(1000, filled(32, 0x99)), 10);
  private static final List<byte[]> EMPTY_BODY_SEGMENTS =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  @Test
  @Timeout(60)
  void oneTickStartsAtMostOneHungFetch(@TempDir java.nio.file.Path dir) throws Exception {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    for (int n = 0; n <= 3; n++) {
      byte[] h = hdr(n, 100L * n, prev, 0x40);
      db.addBlock(toBlock(h));
      prev = BlockHeader.decode(h).headerHash();
    }
    byte[] tip3 = db.tip().orElseThrow().hash();
    byte[] h4 = hdr(4, 400, tip3, 0x40);
    byte[] h5 = hdr(5, 500, BlockHeader.decode(h4).headerHash(), 0x40);
    byte[] h6 = hdr(6, 600, BlockHeader.decode(h5).headerHash(), 0x40);

    AtomicBoolean running = new AtomicBoolean(true);
    AtomicBoolean hang = new AtomicBoolean(false);
    AtomicInteger hungFetches = new AtomicInteger();
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(1);
    List<String> names = List.of("peer-a", "peer-b", "peer-c");
    CountDownLatch parked = new CountDownLatch(names.size());

    Map<String, MultiPeerFollower.PeerSession> sessions = new LinkedHashMap<>();
    for (String name : names) {
      sessions.put(
          name,
          new ParkingPeer(
              Point.at(300, tip3),
              List.of(
                  new ChainSyncMessage.RollBackward(Point.at(300, tip3), PEER_TIP_AHEAD),
                  new ChainSyncMessage.RollForward(h4, PEER_TIP_AHEAD),
                  new ChainSyncMessage.RollForward(h5, PEER_TIP_AHEAD),
                  new ChainSyncMessage.RollForward(h6, PEER_TIP_AHEAD),
                  new ChainSyncMessage.AwaitReply()),
              parked,
              done,
              hang,
              hungFetches,
              release));
    }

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

    List<Thread> threads = new ArrayList<>();
    for (String name : names) {
      threads.add(Thread.ofVirtual().start(() -> follower.runPeer(name, running::get)));
    }
    try {
      // Every peer streamed its run, flushed once (a fast refusal, nothing hangs yet) and parked
      // with its fragment still registered.
      assertTrue(parked.await(20, TimeUnit.SECONDS), "all peers parked after their flush");
      assertEquals(3, db.tip().orElseThrow().blockNo(), "nothing adopted: every peer refused");

      hang.set(true);
      follower.selectAndMaybeSwitch();

      assertEquals(
          1,
          hungFetches.get(),
          "one selection tick may spend one fetch budget; falling through to every hung candidate"
              + " holds selectionMonitor for N x 4 s");
    } finally {
      running.set(false);
      release.countDown();
      done.countDown();
      for (Thread t : threads) {
        t.join(10_000);
      }
      db.close();
    }
  }

  /** Streams its script, then parks inside chain-sync until the test ends. */
  private static final class ParkingPeer extends SplitPeerSessionAdapter {
    private final Point intersect;
    private final ArrayDeque<ChainSyncMessage> queue;
    private final CountDownLatch parked;
    private final CountDownLatch done;
    private final AtomicBoolean hang;
    private final AtomicInteger hungFetches;
    private final CountDownLatch release;

    ParkingPeer(
        Point intersect,
        List<ChainSyncMessage> script,
        CountDownLatch parked,
        CountDownLatch done,
        AtomicBoolean hang,
        AtomicInteger hungFetches,
        CountDownLatch release) {
      this.intersect = intersect;
      this.queue = new ArrayDeque<>(script);
      this.parked = parked;
      this.done = done;
      this.hang = hang;
      this.hungFetches = hungFetches;
      this.release = release;
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      return new ChainSyncMessage.IntersectFound(intersect, PEER_TIP_AHEAD);
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      if (queue.isEmpty()) {
        // Reached only after the AwaitReply was handled, i.e. after this peer's flush.
        parked.countDown();
        await(done);
        return new ChainSyncMessage.Done();
      }
      return queue.removeFirst();
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      if (hang.get()) {
        hungFetches.incrementAndGet();
        await(release); // a hung peer: outlives the 4 s budget
      }
      return List.of();
    }

    @Override
    public void close() {}

    private static void await(CountDownLatch latch) {
      try {
        latch.await(60, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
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
