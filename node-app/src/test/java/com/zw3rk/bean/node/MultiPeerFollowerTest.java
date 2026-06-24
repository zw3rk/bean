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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.node.p2p.PeerHealth;
import com.zw3rk.bean.node.p2p.PeerHealthMonitor;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Stage E orchestration: {@link MultiPeerFollower} drives one scripted peer through connect →
 * intersect → follow, maintaining its candidate and running cross-peer selection — adopting a
 * genuinely longer chain, and banning a peer that serves an invalid header. The socket factory is a
 * scripted stub; the live mux-backed path is exercised by the (owner-gated) soak.
 */
final class MultiPeerFollowerTest {

  private static final byte[] ISSUER = filled(32, 0xA0);
  private static final Tip ANY_TIP = new Tip(Point.ORIGIN, 0);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] bare(long blockNo, long slot, byte[] prevHash, int vrf) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeBytes(prevHash)
        .writeBytes(ISSUER)
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, vrf))
        .writeBytes(filled(80, 0x44))
        .writeUInt(1)
        .writeBytes(filled(32, 0xEE))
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

  private static byte[] hashOf(byte[] ns8) {
    return BlockHeader.decode(ns8).headerHash();
  }

  /**
   * An era-tagged Conway block [7, [bareHeader, [], [], {}, []]] — its headerHash matches the
   * header.
   */
  private static byte[] conwayBlock(byte[] bareHeader) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(bareHeader)
        .writeArrayHeader(0) // transaction_bodies
        .writeArrayHeader(0) // transaction_witness_sets
        .writeMapHeader(0) // auxiliary_data_set
        .writeArrayHeader(0) // invalid_transactions
        .toByteArray();
  }

  private static ChainDb.Block toBlock(byte[] ns8) {
    BlockHeader h = BlockHeader.decode(ns8);
    return new ChainDb.Block(
        h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), ns8, new byte[] {0x01});
  }

  /** A scripted peer: a fixed findIntersect reply, a queue of requestNext messages, stub bodies. */
  private static final class ScriptedPeer implements MultiPeerFollower.PeerSession {
    private final Point intersect;
    private final Deque<ChainSyncMessage> script = new ArrayDeque<>();
    private final List<byte[]> streamed = new ArrayList<>(); // ns8 headers sent via RollForward
    final List<List<Point>> intersectOffers =
        new ArrayList<>(); // #67: the point lists we were sent

    ScriptedPeer(Point intersect, List<ChainSyncMessage> messages) {
      this.intersect = intersect;
      this.script.addAll(messages);
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      intersectOffers.add(List.copyOf(points));
      return new ChainSyncMessage.IntersectFound(intersect, ANY_TIP);
    }

    @Override
    public ChainSyncMessage requestNext() {
      ChainSyncMessage msg = script.isEmpty() ? new ChainSyncMessage.Done() : script.removeFirst();
      if (msg instanceof ChainSyncMessage.RollForward rf) {
        streamed.add(rf.header());
      }
      return msg;
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      // Return the real block for each streamed header whose slot is in [from, to], in order — so
      // the follower's CONS-3 body↔header check passes (the body's headerHash matches the header).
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
    public void close() {}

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

  /** Build our chain h0..h3 in a fresh ChainDb and return (db, tipHash). */
  private static ChainDb ourChain(java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    for (int n = 0; n <= 3; n++) {
      byte[] h = hdr(n, 100L * n, prev, 0x40);
      db.addBlock(toBlock(h));
      prev = hashOf(h);
    }
    return db;
  }

  private static PraosNonces seedNonces() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  /** A per-peer validator factory whose crypto chain is stubbed to {@code cryptoAccept}. */
  private static Supplier<PeerHeaderValidator> validatorFactory(boolean cryptoAccept) {
    return () ->
        new PeerHeaderValidator(
            seedNonces(),
            0L,
            new HashMap<>(),
            -1L, // no snapshot-epoch leadership in the test
            Map.of(),
            EpochSchedule.forNetwork("preview"),
            100L,
            (raw, nonce, sigma, lead) -> cryptoAccept,
            2160);
  }

  private static MultiPeerFollower follower(
      ChainDb db, boolean cryptoAccept, MultiPeerFollower.PeerSession peer) {
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, new NoopSink()),
        new MultiPeerSelection(ChainOrder.conway()),
        validatorFactory(cryptoAccept),
        8,
        address -> peer,
        Point.ORIGIN,
        0L);
  }

  @Test
  @Timeout(10)
  void adoptsAGenuinelyLongerChainFromAPeer(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir);
    byte[] tip = db.tip().orElseThrow().hash();
    byte[] h4 = hdr(4, 400, tip, 0x40);
    byte[] h5 = hdr(5, 500, hashOf(h4), 0x40);
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.at(300, tip),
            List.of(
                new ChainSyncMessage.RollBackward(
                    Point.at(300, tip), ANY_TIP), // cursor positioning
                new ChainSyncMessage.RollForward(h4, ANY_TIP),
                new ChainSyncMessage.RollForward(h5, ANY_TIP),
                new ChainSyncMessage.AwaitReply())); // peer at tip → flush the buffered run

    follower(db, true, peer).runPeer("peerA", () -> !peer.exhausted());

    assertEquals(5, db.tip().orElseThrow().blockNo(), "the longer chain was adopted");
    assertArrayEquals(hashOf(h5), db.tip().orElseThrow().hash());
  }

  /** #137 (T4): an adopted run publishes the new tip on the {@link TipEvents} bus. */
  @Test
  @Timeout(10)
  void adoptionPublishesTheNewTipEvent(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir);
    byte[] tip = db.tip().orElseThrow().hash();
    byte[] h4 = hdr(4, 400, tip, 0x40);
    byte[] h5 = hdr(5, 500, hashOf(h4), 0x40);
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.at(300, tip),
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(300, tip), ANY_TIP),
                new ChainSyncMessage.RollForward(h4, ANY_TIP),
                new ChainSyncMessage.RollForward(h5, ANY_TIP),
                new ChainSyncMessage.AwaitReply()));
    MultiPeerFollower f = follower(db, true, peer);
    TipEvents bus = new TipEvents();
    f.setTipEvents(bus);

    f.runPeer("peerA", () -> !peer.exhausted());

    TipEvent e = bus.latest();
    assertNotNull(e, "the adoption published a tip event");
    assertEquals(5, e.blockNo(), "the event carries the adopted tip's block number");
    assertEquals(500, e.slot(), "the event carries the adopted tip's slot");
  }

  /** #137 (T4): a follow that adopts nothing publishes no tip event (no spurious wakeups). */
  @Test
  @Timeout(10)
  void noAdoptionPublishesNothing(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir);
    byte[] tip = db.tip().orElseThrow().hash();
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.at(300, tip),
            List.of( // peer offers nothing past our tip ⇒ no switch ⇒ no publish
                new ChainSyncMessage.RollBackward(Point.at(300, tip), ANY_TIP),
                new ChainSyncMessage.AwaitReply()));
    MultiPeerFollower f = follower(db, true, peer);
    TipEvents bus = new TipEvents();
    f.setTipEvents(bus);

    f.runPeer("peerA", () -> !peer.exhausted());

    assertNull(bus.latest(), "no adoption ⇒ no tip event");
  }

  /**
   * #88 fast peer-quality eviction wiring: a peer that falls sustainedly behind the others is
   * retired (its wanted flag cleared) by {@link MultiPeerFollower#healthTick}, while the peers
   * keeping up stay wanted. Height-injected so it is deterministic (no live registry/threads).
   */
  @Test
  @Timeout(10)
  void healthTickRetiresAPeerThatFellBehindTheField(@TempDir java.nio.file.Path dir) {
    MultiPeerFollower f =
        follower(ourChain(dir), true, new ScriptedPeer(Point.at(0, ZERO32), List.of()));
    var health = new PeerHealthMonitor(new PeerHealth.Thresholds(3, 8_000, 30_000, 4), 60_000);
    Map<String, AtomicBoolean> wanted = new ConcurrentHashMap<>();
    for (String p : List.of("best", "ok1", "ok2", "ok3", "slow")) {
      wanted.put(p, new AtomicBoolean(true));
    }
    long now = 0;
    f.healthTick(health, heights(100, "best", "ok1", "ok2", "ok3", "slow"), wanted, now); // warm-up
    // Accumulate across ticks: once 'slow' is retired it leaves the active set, so it is flagged
    // exactly once — within ~grace+tick (≈12 s), far below the 150 s stall backstop.
    Set<String> everEvicted = new java.util.HashSet<>();
    for (int i = 1; i <= 4; i++) {
      now += 4_000; // 4s,8s,12s,16s — the field climbs, 'slow' stays at 100
      Map<String, Long> h = heights(100 + i, "best", "ok1", "ok2", "ok3");
      h.put("slow", 100L);
      everEvicted.addAll(f.healthTick(health, h, wanted, now));
    }
    assertEquals(Set.of("slow"), everEvicted, "the laggard is evicted once past the grace window");
    assertFalse(wanted.get("slow").get(), "the evicted peer is retired (wanted flag cleared)");
    assertTrue(wanted.get("best").get(), "peers keeping up stay wanted");
  }

  private static Map<String, Long> heights(long h, String... peers) {
    Map<String, Long> m = new HashMap<>();
    for (String p : peers) {
      m.put(p, h);
    }
    return m;
  }

  private static final byte[] ZERO32 = new byte[32];

  /**
   * Bug (2026-06-17): under the multi-peer follow the block producer's η came from the shared
   * HeaderMonitor — which {@code followMultiPeer} never feeds — so {@code forEpoch} returned null
   * at the live epoch and the producer forged NOTHING (a predicted BEAN6 slot was silently missed
   * on Preview). The follower must publish the SELECTED chain's η — by construction the winning
   * validator's, which folded every block of that chain — to a {@link LiveEpochNonce} the producer
   * reads, the multi-peer equivalent of {@code NodeFollower} feeding the HeaderMonitor.
   */
  @Test
  @Timeout(10)
  void publishesTheSelectedChainEpochNonceToTheProducerAfterAdoption(
      @TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir);
    byte[] tip = db.tip().orElseThrow().hash();
    byte[] h4 = hdr(4, 400, tip, 0x40);
    byte[] h5 = hdr(5, 500, hashOf(h4), 0x40);
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.at(300, tip),
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(300, tip), ANY_TIP),
                new ChainSyncMessage.RollForward(h4, ANY_TIP),
                new ChainSyncMessage.RollForward(h5, ANY_TIP),
                new ChainSyncMessage.AwaitReply()));

    // Capture the per-peer validator the factory hands out, so we can read the η it evolved to.
    Supplier<PeerHeaderValidator> base = validatorFactory(true);
    List<PeerHeaderValidator> created = new ArrayList<>();
    Supplier<PeerHeaderValidator> capturing =
        () -> {
          PeerHeaderValidator v = base.get();
          created.add(v);
          return v;
        };

    LiveEpochNonce producerEta = new LiveEpochNonce();
    MultiPeerFollower follower =
        new MultiPeerFollower(
            db,
            new ReorgCoordinator(db, new NoopSink()),
            new MultiPeerSelection(ChainOrder.conway()),
            capturing,
            8,
            address -> peer,
            Point.ORIGIN,
            0L);
    follower.setLiveEpochNonce(producerEta);

    follower.runPeer("peerA", () -> !peer.exhausted());

    assertEquals(5, db.tip().orElseThrow().blockNo(), "adopted the longer chain");
    PeerHeaderValidator winner = created.get(0);
    byte[] published = producerEta.forEpoch(winner.currentEpoch());
    assertNotNull(
        published,
        "producer η is available for the selected chain's epoch after adoption (was null — the"
            + " bug)");
    assertArrayEquals(
        winner.epochNonce(), published, "published η == the winning validator's selected-chain η");
    assertNull(
        producerEta.forEpoch(winner.currentEpoch() + 1),
        "η is epoch-gated: null for an epoch the selected chain has not reached");
  }

  /**
   * #67 — the BEAN6 4400466 wedge: when our tip is a block we forged that LOST the height race, it
   * is an orphan no peer has. A single-point findIntersect at that tip returns IntersectNotFound
   * and the follow re-offers the same dead tip forever (the node sat 33 min frozen on the orphan).
   * The MULTI-point intersect offers the tip plus spaced ancestors, so the peer anchors on the
   * deepest common ancestor and its longer chain is fetched and adopted — recovery instead of a
   * wedge.
   */
  @Test
  @Timeout(10)
  void recoversFromAnOffChainTipViaMultiPointIntersect(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir); // h0..h3
    byte[] h3 = db.tip().orElseThrow().hash();
    byte[] orphan =
        hdr(4, 401, h3, 0x4F); // our losing fork off h3 (distinct slot+vrf ⇒ distinct hash)
    db.addBlock(toBlock(orphan));
    assertEquals(4, db.tip().orElseThrow().blockNo(), "our tip is the orphan we forged");

    // The peer's chain forks at h3 and is genuinely longer: h4'(slot 400), h5'(slot 500).
    byte[] h4 = hdr(4, 400, h3, 0x40);
    byte[] h5 = hdr(5, 500, hashOf(h4), 0x40);
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.at(
                300, h3), // the peer matches the COMMON ANCESTOR h3 — it does NOT have our orphan
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(300, h3), ANY_TIP),
                new ChainSyncMessage.RollForward(h4, ANY_TIP),
                new ChainSyncMessage.RollForward(h5, ANY_TIP),
                new ChainSyncMessage.AwaitReply()));

    follower(db, true, peer).runPeer("peerA", () -> !peer.exhausted());

    // The offer led with the dead tip but carried spaced ancestors, so the peer could anchor on h3.
    List<Point> offered = peer.intersectOffers.get(0);
    assertTrue(offered.size() > 1, "offered a multi-point intersect, not just the (orphan) tip");
    assertTrue(
        offered.stream().anyMatch(p -> Arrays.equals(p.hash(), hashOf(orphan))),
        "the offer still leads with our own tip (the normal on-chain case is unchanged)");
    assertTrue(
        offered.stream().anyMatch(p -> Arrays.equals(p.hash(), h3)),
        "and reaches back to the common ancestor h3");
    // Recovered: rolled back off the orphan and adopted the peer's longer chain.
    assertEquals(
        5,
        db.tip().orElseThrow().blockNo(),
        "recovered onto the longer chain (reorg off the orphan)");
    assertArrayEquals(hashOf(h5), db.tip().orElseThrow().hash());
  }

  /** #76: the peer whose run is adopted is stamped as a tip-server (the stickiness signal). */
  @Test
  @Timeout(10)
  void recordsDeliveryRecencyForTheAdoptedRunPeer(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir);
    byte[] tip = db.tip().orElseThrow().hash();
    byte[] h4 = hdr(4, 400, tip, 0x40);
    byte[] h5 = hdr(5, 500, hashOf(h4), 0x40);
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.at(300, tip),
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(300, tip), ANY_TIP),
                new ChainSyncMessage.RollForward(h4, ANY_TIP),
                new ChainSyncMessage.RollForward(h5, ANY_TIP),
                new ChainSyncMessage.AwaitReply()));

    MultiPeerFollower follower = follower(db, true, peer);
    long before = System.currentTimeMillis();
    follower.runPeer("peerA", () -> !peer.exhausted());

    assertEquals(5, db.tip().orElseThrow().blockNo(), "adopted the run");
    assertTrue(
        follower.servedAtMillis("peerA") >= before,
        "the adopted-run peer is stamped as a recent tip-server");
    assertEquals(
        Long.MIN_VALUE, follower.servedAtMillis("never-seen"), "an unknown peer ⇒ MIN_VALUE");
  }

  @Test
  @Timeout(10)
  void bansAPeerThatServesAnInvalidHeader(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir);
    byte[] tip = db.tip().orElseThrow().hash();
    byte[] h4 = hdr(4, 400, tip, 0x40);
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.at(300, tip),
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(300, tip), ANY_TIP),
                new ChainSyncMessage.RollForward(h4, ANY_TIP)));

    MultiPeerFollower follower = follower(db, false, peer); // verifier rejects every header
    follower.runPeer("badPeer", () -> true); // returns once the peer is banned

    assertTrue(follower.registry().isBanned("badPeer"), "an invalid header bans the peer");
    assertEquals(3, db.tip().orElseThrow().blockNo(), "our chain is untouched");
  }
}
