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
import static com.zw3rk.bean.node.FollowRegressionSupport.ourChain;
import static com.zw3rk.bean.node.FollowRegressionSupport.toBlock;
import static com.zw3rk.bean.node.FollowRegressionSupport.validatorFactory;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.storage.ChainDb;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for the 1-block reorg wedge (live: {@code SHORT fetch — got 0/1 bodies} → {@code
 * CANNOT_FETCH} with {@code shape=reorg rollbackDepth=1 bodiesFetched=false} at equal height,
 * then a frozen orphaned tip and, after reconnects, {@code no intersection found among the 16
 * points we offered}).
 *
 * <p>A 1-block competing fork at EQUAL height is invisible to every height-gated recovery: {@code
 * peerAheadByHeight} is strict-{@code >} (so #69 treats it as a quiet stall and preserves
 * diffusion, #177 never fires) and {@link AdoptStuckWatchdog} needs a lead of 3 blocks (the lead
 * here is 0). Before the fix the selection retried the identical stale fetch every tick forever —
 * the peer's ChainSync advertised a header whose body it would not serve ({@code MsgNoBlocks}: a
 * header-before-body race or a tip flap that never resolved) — and a later re-intersect failure
 * BANNED even operator-trusted seeds, with no unban path.
 *
 * <ol>
 *   <li>Five consecutive SHORT fetches of the identical (peer, candidate tip) drop that peer's
 *       stale fragment and re-handshake it (close + reconnect + re-intersect) — never banned —
 *       and the re-served body then adopts.
 *   <li>A trusted seed that answers {@code IntersectNotFound} is held WITHOUT a ban and
 *       re-intersects on the live session; an untrusted peer is still banned.
 * </ol>
 */
final class Regression_short_fetch_one_block_reorg_wedge {

  /** Our block 4 (VRF 0x40); the network's competing block 4 (VRF 0x30, smaller ⇒ preferred). */
  private static final long OUR_SLOT = 400;

  /** The competing block 4, 2 slots away — inside the Conway 5-slot VRF window. */
  private static final long NET_SLOT = 402;

  /** A scripted session whose body fetch always comes up short (the peer's MsgNoBlocks). */
  private static final class ShortPeer extends SplitPeerSessionAdapter {
    final AtomicBoolean closed = new AtomicBoolean();

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      throw new UnsupportedOperationException("wired directly, never intersecting");
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      throw new UnsupportedOperationException("wired directly, never streaming");
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      return List.of(); // the peer serves 0/1 bodies ⇒ CheckedFetch.Short ⇒ CANNOT_FETCH
    }

    @Override
    public void close() {
      closed.set(true);
    }
  }

  /** A scripted session that serves the one advertised body (the peer caught up its store). */
  private static final class GoodPeer extends SplitPeerSessionAdapter {
    private final byte[] body;
    final AtomicBoolean closed = new AtomicBoolean();

    GoodPeer(byte[] candidateNs8) {
      this.body = conwayBlock(BlockHeader.decode(candidateNs8).rawHeader());
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      throw new UnsupportedOperationException("wired directly, never intersecting");
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      throw new UnsupportedOperationException("wired directly, never streaming");
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      return List.of(body);
    }

    @Override
    public void close() {
      closed.set(true);
    }
  }

  /** Register the one-block candidate fragment + session, as the follow's openFragment does. */
  private static void wire(MultiPeerFollower f, byte[] ancestorHash, byte[] candidateNs8,
      MultiPeerFollower.PeerSession session, String peer) {
    CandidateFragment frag = new CandidateFragment(ancestorHash, header -> true, 2160);
    frag.extend(BlockHeader.decode(candidateNs8));
    f.registry().register(peer, frag);
    f.putSessionForTest(peer, session);
  }

  private static MultiPeerFollower follower(ChainDb db, MultiPeerFollower.PeerSession session) {
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, new FollowRegressionSupport.NoopSink()),
        new MultiPeerSelection(ChainOrder.conway()),
        validatorFactory(true),
        8,
        addr -> session,
        Point.ORIGIN,
        0L);
  }

  @Test
  @Timeout(30)
  void identicalShortFetchRehandshakesThePeerAndTheResentBodyAdopts(
      @TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir); // blocks 0..3, tip block 3 at slot 300
    byte[] ancestor = db.tip().orElseThrow().hash();

    // Our tip: our own block 4 (the orphan the live node froze on).
    byte[] our4 = hdr(4, OUR_SLOT, ancestor, 0x40);
    db.addBlock(toBlock(our4));

    // The peer's competing block 4: same height, strictly preferred by the VRF tiebreak.
    byte[] net4 = hdr(4, NET_SLOT, ancestor, 0x30);

    ShortPeer shortSession = new ShortPeer();
    MultiPeerFollower f = follower(db, shortSession);
    wire(f, ancestor, net4, shortSession, "P");

    // Four identical SHORT attempts: counted, fragment kept, session untouched, tip frozen.
    for (int i = 1; i <= MultiPeerFollower.STALE_SHORT_REHANDSHAKE_AFTER - 1; i++) {
      f.selectAndMaybeSwitch();
      assertEquals(i, f.staleShortStreak("P"), "SHORT streak grows while the tip is frozen");
      assertTrue(
          f.registry().candidateTips().containsKey("P"), "fragment kept below the threshold");
      assertFalse(shortSession.closed.get(), "session untouched below the threshold");
      assertArrayEquals(hashOf(our4), db.tip().orElseThrow().hash(), "still on our block 4");
    }

    // The threshold attempt: stale fragment dropped + that exact session closed (never banned).
    f.selectAndMaybeSwitch();
    assertEquals(0, f.staleShortStreak("P"), "streak resets on re-handshake");
    assertFalse(
        f.registry().candidateTips().containsKey("P"), "stale fragment dropped on re-handshake");
    assertTrue(shortSession.closed.get(), "the stale session is closed for re-handshake");
    assertFalse(f.registry().isBanned("P"), "an unfetchable advertisement never bans");
    assertArrayEquals(hashOf(our4), db.tip().orElseThrow().hash(), "nothing adopted yet");

    // The reconnect re-intersects the same advertisement from a FRESH session: its own streak
    // starts over (the stored session no longer matches), so one SHORT is just counted.
    ShortPeer freshShort = new ShortPeer();
    wire(f, ancestor, net4, freshShort, "P");
    f.selectAndMaybeSwitch();
    assertEquals(1, f.staleShortStreak("P"), "a fresh session gets its own streak");
    assertFalse(freshShort.closed.get(), "no re-handshake after a single SHORT");

    // The peer's store catches up and serves the body: the same candidate adopts — recovery.
    GoodPeer goodSession = new GoodPeer(net4);
    f.putSessionForTest("P", goodSession);
    f.registry().remove("P");
    wire(f, ancestor, net4, goodSession, "P");
    f.selectAndMaybeSwitch();
    assertArrayEquals(hashOf(net4), db.tip().orElseThrow().hash(), "re-served body adopts");
    assertEquals(0, f.staleShortStreak("P"), "adoption clears the streak");
    assertEquals(0, f.consecutiveCannotFetch("P"), "adoption clears the CANNOT_FETCH count");
    assertFalse(goodSession.closed.get(), "the serving session is left alone");
    assertFalse(f.registry().isBanned("P"), "still never banned");

    db.close();
  }

  @Test
  @Timeout(30)
  void staleRehandshakeNeverRemovesAFreshFragmentOrClosesAFreshSession(
      @TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir);
    byte[] ancestor = db.tip().orElseThrow().hash();
    byte[] our4 = hdr(4, OUR_SLOT, ancestor, 0x40);
    db.addBlock(toBlock(our4));
    byte[] net4 = hdr(4, NET_SLOT, ancestor, 0x30);

    // The stale session + fragment a re-handshake is about to clean up.
    ShortPeer stale = new ShortPeer();
    MultiPeerFollower f = follower(db, stale);
    wire(f, ancestor, net4, stale, "P");
    CandidateFragment staleFrag = f.registry().fragment("P").orElseThrow();
    String tipHex = HexFormat.of().formatHex(hashOf(net4));

    // A concurrent reconnect registers a FRESH fragment + session before the stale
    // re-handshake runs (runPeer/openFragment do not hold selectionMonitor).
    ShortPeer fresh = new ShortPeer();
    wire(f, ancestor, net4, fresh, "P");
    CandidateFragment freshFrag = f.registry().fragment("P").orElseThrow();
    assertNotSame(staleFrag, freshFrag, "the reconnect registered a fresh fragment");

    // The stale re-handshake must NOT touch the fresh generation.
    f.rehandshakeStalePeer("P", stale, staleFrag, tipHex, 5);

    assertSame(
        freshFrag,
        f.registry().fragment("P").orElseThrow(),
        "a stale re-handshake never removes a fragment registered by a newer session");
    assertFalse(fresh.closed.get(), "a stale re-handshake never closes the fresh session");
    assertFalse(stale.closed.get(), "the detached stale session is only closed by its owner");
    assertFalse(f.registry().isBanned("P"), "re-handshake never bans");

    db.close();
  }

  @Test
  @Timeout(60)
  void truncatedShortFetchesOnTheSameCandidateStillRehandshake(
      @TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir); // tip block 3 at slot 300
    byte[] ancestor = db.tip().orElseThrow().hash();

    // A 3-block forward candidate whose fetched batch is truncated to its leading chunk: the
    // ledger gate cuts every multi-block chunk to 1, so the SHORT mark's chunk endpoint (block
    // 4) differs from the candidate tip (block 6) on every tick. The streak must still grow on
    // the candidate tip and re-handshake after the threshold — never reset by the truncation.
    List<byte[]> chain = new ArrayList<>();
    byte[] prev = ancestor;
    for (int n = 4; n <= 6; n++) {
      byte[] h = hdr(n, 400L + 2L * (n - 4), prev, 0x30);
      chain.add(h);
      prev = hashOf(h);
    }
    ShortPeer shortSession = new ShortPeer();
    MultiPeerFollower f = follower(db, shortSession);
    f.setBranchLedgerValidator(
        new ChainDbReorgExecutor.BranchLedgerValidator() {
          @Override
          public ChainDbReorgExecutor.BranchLedgerValidator.Verdict validate(
              boolean forwardExtend, List<ReorgCoordinator.ForkBlock> branch) {
            return ChainDbReorgExecutor.BranchLedgerValidator.Verdict.valid();
          }

          @Override
          public int judgeablePrefix(boolean forwardExtend, long[] slots) {
            return slots.length > 1 ? 1 : slots.length;
          }
        });
    CandidateFragment frag = new CandidateFragment(ancestor, header -> true, 2160);
    for (byte[] ns8 : chain) {
      frag.extend(BlockHeader.decode(ns8));
    }
    f.registry().register("P", frag);
    f.putSessionForTest("P", shortSession);

    for (int i = 1; i < MultiPeerFollower.STALE_SHORT_REHANDSHAKE_AFTER; i++) {
      f.selectAndMaybeSwitch();
      assertEquals(i, f.staleShortStreak("P"), "SHORT streak grows on the truncated candidate");
      assertTrue(
          f.registry().candidateTips().containsKey("P"), "fragment kept below the threshold");
      assertFalse(shortSession.closed.get(), "session untouched below the threshold");
      assertEquals(
          3, db.tip().orElseThrow().blockNo(), "nothing adopted while the chunk is short");
    }

    f.selectAndMaybeSwitch();
    assertEquals(0, f.staleShortStreak("P"), "streak resets on re-handshake");
    assertFalse(
        f.registry().candidateTips().containsKey("P"), "stale fragment dropped on re-handshake");
    assertTrue(shortSession.closed.get(), "the stale session is closed for re-handshake");
    assertFalse(f.registry().isBanned("P"), "an unfetchable advertisement never bans");

    db.close();
  }

  /** A session that refuses intersection {@code notFounds} times, then anchors at a stored tip. */
  private static final class FlappingIntersectPeer extends SplitPeerSessionAdapter {
    private final Point anchor;
    private final int notFounds;
    final AtomicInteger findIntersects = new AtomicInteger();

    FlappingIntersectPeer(Point anchor, int notFounds) {
      this.anchor = anchor;
      this.notFounds = notFounds;
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      if (findIntersects.incrementAndGet() <= notFounds) {
        return new ChainSyncMessage.IntersectNotFound(new Tip(Point.at(9999, new byte[32]), 9999));
      }
      return new ChainSyncMessage.IntersectFound(anchor, new Tip(anchor, 3));
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      return new ChainSyncMessage.Done(); // nothing new after the anchor: reconnect
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      return List.of();
    }

    @Override
    public void close() {}
  }

  /**
   * A fork-aware scripted seed: it intersects ONLY points it actually holds (the canonical chain
   * {@code [0..3, net4]}), initially refuses the first {@code notFounds} intersections, then serves
   * the canonical {@code net4} block. It rejects our orphaned block 4 by never matching it —
   * callers assert the first match is the ancestor block 3.
   */
  private static final class ForkAwareSeedPeer extends SplitPeerSessionAdapter {
    private final Set<Point> held;
    private final Point orphanTip;
    private final byte[] net4header;
    private final Point net4point;
    private final int notFounds;
    final AtomicInteger findIntersects = new AtomicInteger();
    volatile Point firstMatched;
    volatile boolean sawOrphanOffered;
    private volatile boolean served;

    ForkAwareSeedPeer(
        Set<Point> held, Point orphanTip, byte[] net4header, Point net4point, int notFounds) {
      this.held = held;
      this.orphanTip = orphanTip;
      this.net4header = net4header;
      this.net4point = net4point;
      this.notFounds = notFounds;
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      if (points.contains(orphanTip)) {
        sawOrphanOffered = true;
      }
      if (findIntersects.incrementAndGet() <= notFounds) {
        return new ChainSyncMessage.IntersectNotFound(new Tip(net4point, 4));
      }
      for (Point p : points) {
        if (held.contains(p)) {
          if (firstMatched == null) {
            firstMatched = p;
          }
          return new ChainSyncMessage.IntersectFound(p, new Tip(net4point, 4));
        }
      }
      return new ChainSyncMessage.IntersectNotFound(new Tip(net4point, 4));
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      if (!served) {
        served = true;
        return new ChainSyncMessage.RollForward(net4header, new Tip(net4point, 4));
      }
      return new ChainSyncMessage.Done(); // caught up: reconnect
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      return List.of(conwayBlock(BlockHeader.decode(net4header).rawHeader()));
    }

    @Override
    public void close() {}
  }

  @Test
  @Timeout(30)
  void trustedSeedIntersectNotFoundHoldsWithoutBanAndReintersects(
      @TempDir java.nio.file.Path dir) throws Exception {
    ChainDb db = ourChain(dir);
    Point ancestorPoint = FollowRegressionSupport.tipPoint(db); // block 3, stored ⇒ seedable
    byte[] ancestor = db.tip().orElseThrow().hash();

    // Our tip: our own block 4 (the orphan the live node froze on).
    byte[] our4 = hdr(4, OUR_SLOT, ancestor, 0x40);
    db.addBlock(toBlock(our4));
    Point our4point = Point.at(OUR_SLOT, hashOf(our4));

    // The seed's canonical block 4: same height, strictly preferred by the VRF tiebreak.
    byte[] net4 = hdr(4, NET_SLOT, ancestor, 0x30);
    Point net4point = Point.at(NET_SLOT, hashOf(net4));

    // The seed holds the canonical chain [0..3, net4] — never our orphaned block 4. It refuses
    // the first two intersections (transient divergence), then intersects ONLY at points it
    // holds (ancestor block 3 first), then serves canonical net4.
    ForkAwareSeedPeer session =
        new ForkAwareSeedPeer(Set.of(ancestorPoint, net4point), our4point, net4, net4point, 2);
    MultiPeerFollower f =
        new MultiPeerFollower(
            db,
            new ReorgCoordinator(db, new FollowRegressionSupport.NoopSink()),
            new MultiPeerSelection(ChainOrder.conway()),
            validatorFactory(true),
            8,
            addr -> session,
            Point.ORIGIN,
            0L,
            MultiPeerConfig.builder().seedPeers(Set.of("seed")).pipelineDepth(1).build());

    AtomicBoolean running = new AtomicBoolean(true);
    Thread t = Thread.ofVirtual().start(() -> f.runPeer("seed", running::get));
    // runPeer's flush calls selectAndMaybeSwitch on the peer thread, so adoption happens
    // off-test-thread: wait for the actual db.tip() to become the seed's canonical net4.
    long deadline = System.currentTimeMillis() + 10_000;
    while (System.currentTimeMillis() < deadline) {
      if (Arrays.equals(db.tip().orElseThrow().hash(), hashOf(net4))) {
        break;
      }
      Thread.sleep(5);
    }
    running.set(false);
    t.join(10_000);

    assertArrayEquals(
        hashOf(net4), db.tip().orElseThrow().hash(), "the seed's canonical net4 is adopted");
    assertFalse(f.registry().isBanned("seed"), "a trusted seed is NEVER banned on NotFound");
    assertTrue(
        session.findIntersects.get() >= 3,
        "the seed is re-intersected after IntersectNotFound (got "
            + session.findIntersects.get()
            + ")");
    assertTrue(session.sawOrphanOffered, "our orphaned block 4 was offered to the seed");
    assertEquals(
        ancestorPoint,
        session.firstMatched,
        "the seed intersects ONLY a point it holds (ancestor block 3), rejecting our orphan");

    db.close();
  }

  @Test
  @Timeout(30)
  void untrustedIntersectNotFoundStillBans(@TempDir java.nio.file.Path dir) throws Exception {
    ChainDb db = ourChain(dir);
    Point anchor = FollowRegressionSupport.tipPoint(db);
    FlappingIntersectPeer session = new FlappingIntersectPeer(anchor, 99); // always refuses
    MultiPeerFollower f =
        new MultiPeerFollower(
            db,
            new ReorgCoordinator(db, new FollowRegressionSupport.NoopSink()),
            new MultiPeerSelection(ChainOrder.conway()),
            validatorFactory(true),
            8,
            addr -> session,
            Point.ORIGIN,
            0L,
            MultiPeerConfig.builder().pipelineDepth(1).build());

    AtomicBoolean running = new AtomicBoolean(true);
    Thread t = Thread.ofVirtual().start(() -> f.runPeer("evil", running::get));
    long deadline = System.currentTimeMillis() + 10_000;
    while (!f.registry().isBanned("evil") && System.currentTimeMillis() < deadline) {
      Thread.sleep(5);
    }
    running.set(false);
    t.join(10_000);

    assertTrue(f.registry().isBanned("evil"), "untrusted NotFound still bans");
    assertEquals(1, session.findIntersects.get(), "no retry loop for a banned peer");

    db.close();
  }
}
