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

import static com.zw3rk.bean.node.FollowRegressionSupport.conwayBlock;
import static com.zw3rk.bean.node.FollowRegressionSupport.hashOf;
import static com.zw3rk.bean.node.FollowRegressionSupport.hdr;
import static com.zw3rk.bean.node.FollowRegressionSupport.toBlock;
import static com.zw3rk.bean.node.FollowRegressionSupport.validatorFactory;

import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Hand-built fixtures for the tests of chain selection after a block fails at adoption: a sink that
 * throws where arranged, a peer session that serves blocks and records who closed it, a peer that
 * parks in the read like a live idle peer, and a follower wired to them. Test-only.
 */
final class AdoptFailureSupport {

  private AdoptFailureSupport() {}

  static final HexFormat HEX = HexFormat.of();

  /** Advertised far ahead of every scripted header, so a candidate is never "at its tip". */
  static final Tip PEER_TIP_AHEAD =
      new Tip(Point.at(100_000, FollowRegressionSupport.filled(32, 0x99)), 10_000);

  static String hex(byte[] b) {
    return HEX.formatHex(b);
  }

  // ------------------------------------------------------------------ chain fixtures

  /** Blocks 0..n (slots 0, 100, ...; vrf tag 0x40) on an empty store; returns each ns8 header. */
  static List<byte[]> seedChain(ChainDb db, int n) {
    List<byte[]> out = new ArrayList<>();
    byte[] prev = new byte[0];
    for (int i = 0; i <= n; i++) {
      byte[] h = hdr(i, 100L * i, prev, 0x40);
      db.addBlock(toBlock(h));
      out.add(h);
      prev = hashOf(h);
    }
    return out;
  }

  /** A linear branch of ns8 headers on {@code prevHash}: block numbers {@code first..first+n-1}. */
  static List<byte[]> branch(byte[] prevHash, long first, long firstSlot, int n, int vrf) {
    List<byte[]> out = new ArrayList<>();
    byte[] prev = prevHash;
    for (int i = 0; i < n; i++) {
      byte[] h = hdr(first + i, firstSlot + 100L * i, prev, vrf);
      out.add(h);
      prev = hashOf(h);
    }
    return out;
  }

  static ChainDb openDb(Path dir, int k) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), k);
  }

  static String tip(ChainDb db) {
    return db.tip().map(b -> "block " + b.blockNo() + "@slot " + b.slotNo()).orElse("-");
  }

  // ------------------------------------------------------------------ the sink

  /** Records every call; throws where arranged. */
  static final class Sink implements BlockSink {
    final Map<String, Supplier<Throwable>> failApply = new ConcurrentHashMap<>();
    final Map<Long, Integer> failApplyOfSlotFromNth = new ConcurrentHashMap<>();
    final Map<Long, AtomicInteger> appliesOfSlot = new ConcurrentHashMap<>();
    volatile Supplier<Throwable> failAllApplies;
    volatile Supplier<Throwable> failRollback;
    final List<String> events = new CopyOnWriteArrayList<>();

    /** Fails with {@code failure} when the block with this ns8 header is applied. */
    Sink failing(byte[] ns8, Supplier<Throwable> failure) {
      failApply.put(hex(hashOf(ns8)), failure);
      return this;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      int nth =
          appliesOfSlot.computeIfAbsent(point.slot(), s -> new AtomicInteger()).incrementAndGet();
      Supplier<Throwable> f = failApply.get(hex(point.hash()));
      if (f == null) {
        Integer from = failApplyOfSlotFromNth.get(point.slot());
        if (from != null && nth >= from) {
          f = () -> new IllegalStateException("synthetic re-apply failure at slot " + point.slot());
        }
      }
      if (f == null) {
        f = failAllApplies;
      }
      events.add("apply:" + point.slot() + (f == null ? "" : ":THROW"));
      raise(f);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      Supplier<Throwable> f = failRollback;
      events.add("rollback:" + point.slot() + (f == null ? "" : ":THROW"));
      raise(f);
    }

    long applies() {
      return events.stream().filter(e -> e.startsWith("apply:")).count();
    }

    private static void raise(Supplier<Throwable> f) {
      if (f == null) {
        return;
      }
      Throwable t = f.get();
      if (t instanceof Error e) {
        throw e;
      }
      throw (RuntimeException) t;
    }
  }

  // ------------------------------------------------------------------ a directly registered peer

  /** Serves the blocks of a candidate by slot range; records fetches and who closed it. */
  static final class FetchSession extends SplitPeerSessionAdapter {
    final AtomicInteger fetches = new AtomicInteger();
    final List<String> closers = new CopyOnWriteArrayList<>();
    private final Map<Long, byte[]> blocksBySlot = new ConcurrentHashMap<>();

    FetchSession(List<byte[]> ns8Headers, Function<BlockHeader, byte[]> blockMaker) {
      for (byte[] ns8 : ns8Headers) {
        BlockHeader h = BlockHeader.decode(ns8);
        blocksBySlot.put(h.slot(), blockMaker.apply(h));
      }
    }

    FetchSession(List<byte[]> ns8Headers) {
      this(ns8Headers, h -> conwayBlock(h.rawHeader()));
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      return new ChainSyncMessage.Done();
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      return new ChainSyncMessage.Done();
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      fetches.incrementAndGet();
      List<byte[]> out = new ArrayList<>();
      blocksBySlot.entrySet().stream()
          .filter(e -> e.getKey() >= from.slotNo() && e.getKey() <= to.slotNo())
          .sorted(Map.Entry.comparingByKey())
          .forEach(e -> out.add(e.getValue()));
      return out;
    }

    @Override
    public void close() {
      closers.add(Thread.currentThread().getName());
    }
  }

  /** Registers {@code peer}'s candidate (headers on {@code anchorHash}) with its session. */
  static void register(
      MultiPeerFollower follower,
      String peer,
      byte[] anchorHash,
      List<byte[]> ns8Headers,
      MultiPeerFollower.PeerSession session) {
    CandidateFragment frag = new CandidateFragment(anchorHash, header -> true, 2160);
    for (byte[] ns8 : ns8Headers) {
      frag.extend(BlockHeader.decode(ns8));
    }
    follower.registry().register(peer, frag);
    follower.putSessionForTest(peer, session);
  }

  static MultiPeerFollower follower(
      ChainDb db,
      BlockSink sink,
      Map<String, MultiPeerFollower.PeerSession> sessions,
      long reconnectBackoffMillis,
      MultiPeerConfig config) {
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, sink),
        new MultiPeerSelection(ChainOrder.conway()),
        validatorFactory(true),
        8,
        sessions::get,
        Point.ORIGIN,
        reconnectBackoffMillis,
        config);
  }

  static MultiPeerFollower follower(
      ChainDb db,
      BlockSink sink,
      Map<String, MultiPeerFollower.PeerSession> sessions,
      long reconnectBackoffMillis) {
    return follower(
        db,
        sink,
        sessions,
        reconnectBackoffMillis,
        MultiPeerConfig.builder().activeSlotsPerSecond(0.05).build());
  }

  // ------------------------------------------------------------------ a parked, threaded peer

  /**
   * A peer that streams its headers and then stays idle in the read, like a live peer with nothing
   * new, until {@link #releaseTipHeader} delivers one more header AT its advertised tip (which
   * makes the follower flush, and so select, on this peer's own thread). Reconnectable: every
   * {@code findIntersect} re-arms the script. A closed session's read throws, as a closed mux does.
   */
  static final class ParkedPeer extends SplitPeerSessionAdapter {
    final Point intersect;
    final List<byte[]> ns8Headers;
    final byte[] heldBack;
    private final Function<BlockHeader, byte[]> blockMaker;
    private final ArrayDeque<ChainSyncMessage> queue = new ArrayDeque<>();
    final AtomicInteger connects = new AtomicInteger();
    final AtomicInteger fetches = new AtomicInteger();
    final AtomicInteger parks = new AtomicInteger();
    final List<String> closers = new CopyOnWriteArrayList<>();
    volatile boolean closed;
    volatile boolean tipHeaderReleased;

    ParkedPeer(
        Point intersect,
        List<byte[]> ns8Headers,
        byte[] heldBack,
        Function<BlockHeader, byte[]> blockMaker) {
      this.intersect = intersect;
      this.ns8Headers = ns8Headers;
      this.heldBack = heldBack;
      this.blockMaker = blockMaker;
    }

    ParkedPeer(Point intersect, List<byte[]> ns8Headers, byte[] heldBack) {
      this(intersect, ns8Headers, heldBack, h -> conwayBlock(h.rawHeader()));
    }

    void releaseTipHeader() {
      tipHeaderReleased = true;
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      connects.incrementAndGet();
      synchronized (this) {
        queue.clear();
        queue.add(new ChainSyncMessage.RollBackward(intersect, PEER_TIP_AHEAD));
        for (byte[] hdr : ns8Headers) {
          queue.add(new ChainSyncMessage.RollForward(hdr, PEER_TIP_AHEAD));
        }
      }
      closed = false;
      return new ChainSyncMessage.IntersectFound(intersect, PEER_TIP_AHEAD);
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      ChainSyncMessage m;
      synchronized (this) {
        m = queue.pollFirst();
      }
      if (m != null) {
        return m;
      }
      parks.incrementAndGet();
      while (!closed) {
        if (tipHeaderReleased && heldBack != null) {
          tipHeaderReleased = false;
          BlockHeader h = BlockHeader.decode(heldBack);
          return new ChainSyncMessage.RollForward(
              heldBack, new Tip(Point.at(h.slot(), h.headerHash()), h.blockNo()));
        }
        try {
          Thread.sleep(10);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new MuxException("test: interrupted");
        }
      }
      throw new MuxException("test: session closed");
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      fetches.incrementAndGet();
      List<byte[]> all = new ArrayList<>(ns8Headers);
      if (heldBack != null) {
        all.add(heldBack);
      }
      List<byte[]> out = new ArrayList<>();
      for (byte[] ns8 : all) {
        BlockHeader h = BlockHeader.decode(ns8);
        if (h.slot() >= from.slotNo() && h.slot() <= to.slotNo()) {
          out.add(blockMaker.apply(h));
        }
      }
      return out;
    }

    @Override
    public void close() {
      closers.add(Thread.currentThread().getName());
      closed = true;
    }
  }

  static Thread start(
      MultiPeerFollower follower, String peer, java.util.concurrent.atomic.AtomicBoolean stop) {
    return Thread.ofVirtual()
        .name("peer-thread-" + peer)
        .start(() -> follower.runPeer(peer, () -> !stop.get()));
  }

  static void awaitTrue(java.util.function.BooleanSupplier cond, long millis)
      throws InterruptedException {
    long deadline = System.currentTimeMillis() + millis;
    while (!cond.getAsBoolean() && System.currentTimeMillis() < deadline) {
      Thread.sleep(20);
    }
    if (!cond.getAsBoolean()) {
      throw new AssertionError("condition not reached within " + millis + " ms");
    }
  }
}
