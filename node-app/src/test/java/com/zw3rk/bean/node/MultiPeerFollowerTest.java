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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.node.p2p.PeerHealth;
import com.zw3rk.bean.node.p2p.PeerHealthMonitor;
import com.zw3rk.bean.observability.trace.LocliTraceEmitter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ChainExtension;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

  private static byte[] bare(long blockNo, long slot, byte[] prevHash, int vrf) {
    return bare(blockNo, slot, prevHash, vrf, 1L);
  }

  private static byte[] bare(long blockNo, long slot, byte[] prevHash, int vrf, long bodySize) {
    return bare(blockNo, slot, prevHash, ISSUER, vrf, bodySize);
  }

  private static byte[] bare(
      long blockNo, long slot, byte[] prevHash, byte[] issuer, int vrf, long bodySize) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeEncoded(prevHash.length == 0 ? new byte[] {(byte) 0xf6} : new CborWriter().writeBytes(prevHash).toByteArray())
        .writeBytes(issuer)
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, vrf))
        .writeBytes(filled(80, 0x44))
        .writeUInt(bodySize)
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
    return hdr(blockNo, slot, prevHash, vrf, 1L);
  }

  private static byte[] hdr(long blockNo, long slot, byte[] prevHash, int vrf, long bodySize) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bare(blockNo, slot, prevHash, vrf, bodySize))
        .toByteArray();
  }

  /** As {@link #hdr(long, long, byte[], int)} but with an explicit issuer (a competing forge). */
  private static byte[] hdrWithIssuer(
      long blockNo, long slot, byte[] prevHash, byte[] issuer, int vrf) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bare(blockNo, slot, prevHash, issuer, vrf, 1L))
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
  private static final class ScriptedPeer extends SplitPeerSessionAdapter {
    private final Point intersect;
    private final Deque<ChainSyncMessage> script = new ArrayDeque<>();
    private final List<byte[]> streamed = new ArrayList<>(); // ns8 headers sent via RollForward
    final List<List<Point>> intersectOffers =
        new ArrayList<>(); // #67: the point lists we were sent
    // #64: per-method call counters (a WARM-held peer must call NONE of the consume protocols) +
    // a close counter (a hot→warm demotion must NOT close the session). Atomic so the test thread
    // can read them while runPeer drives the peer on its own virtual thread.
    final java.util.concurrent.atomic.AtomicInteger requestNextCalls =
        new java.util.concurrent.atomic.AtomicInteger();
    final java.util.concurrent.atomic.AtomicInteger fetchRangeCalls =
        new java.util.concurrent.atomic.AtomicInteger();
    final java.util.concurrent.atomic.AtomicInteger closeCount =
        new java.util.concurrent.atomic.AtomicInteger();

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
    protected ChainSyncMessage receiveSentRequest() {
      requestNextCalls.incrementAndGet();
      ChainSyncMessage msg = script.isEmpty() ? new ChainSyncMessage.Done() : script.removeFirst();
      if (msg instanceof ChainSyncMessage.RollForward rf) {
        streamed.add(rf.header());
      }
      return msg;
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      fetchRangeCalls.incrementAndGet();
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
    public void close() {
      closeCount.incrementAndGet();
    }

    int findIntersectCalls() {
      return intersectOffers.size();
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

  /** An in-memory settled UTxO backing for the H2 gate-world sink. */
  private static final class MemorySettled implements SettledStore {
    private final Map<com.zw3rk.bean.storage.UtxoKey, UtxoLookup> values = new HashMap<>();
    private long slot = Long.MIN_VALUE;

    @Override
    public UtxoLookup lookup(byte[] txId, long ix) {
      return values.getOrDefault(
          new com.zw3rk.bean.storage.UtxoKey(txId, ix), UtxoLookup.ABSENT);
    }

    @Override
    public void put(byte[] txId, long ix, byte[] value, long slot) {
      values.put(new com.zw3rk.bean.storage.UtxoKey(txId, ix), new UtxoLookup.Present(value));
    }

    @Override
    public void delete(byte[] txId, long ix, long slot) {
      values.put(new com.zw3rk.bean.storage.UtxoKey(txId, ix), UtxoLookup.TOMBSTONE);
    }

    @Override
    public UtxoRun flush(long slot) {
      this.slot = slot;
      return null;
    }

    @Override
    public long highestFlushedSlot() {
      return slot;
    }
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
            (raw, nonce, sigma, lead, vrfHash) -> cryptoAccept,
            2160);
  }

  private static MultiPeerFollower follower(
      ChainDb db, boolean cryptoAccept, MultiPeerFollower.PeerSession peer) {
    return follower(db, cryptoAccept, peer, MultiPeerConfig.defaults());
  }

  /** As above but with an explicit {@link MultiPeerConfig} (REUSE-4 construction-time wiring). */
  private static MultiPeerFollower follower(
      ChainDb db,
      boolean cryptoAccept,
      MultiPeerFollower.PeerSession peer,
      MultiPeerConfig config) {
    return follower(db, cryptoAccept, peer, config, new NoopSink());
  }

  private static MultiPeerFollower follower(
      ChainDb db,
      boolean cryptoAccept,
      MultiPeerFollower.PeerSession peer,
      MultiPeerConfig config,
      BlockSink sink) {
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, sink),
        new MultiPeerSelection(ChainOrder.conway()),
        validatorFactory(cryptoAccept),
        8,
        address -> peer,
        Point.ORIGIN,
        0L,
        config);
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
    TipEvents bus = new TipEvents();
    MultiPeerFollower f =
        follower(db, true, peer, MultiPeerConfig.builder().tipEvents(bus).build());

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
    TipEvents bus = new TipEvents();
    MultiPeerFollower f =
        follower(db, true, peer, MultiPeerConfig.builder().tipEvents(bus).build());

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
   * at the live epoch and the producer forged NOTHING (a predicted leader slot was silently missed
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
    // #201: FOLLOW-6 only claims anything about an η(E+1) the winner has actually FROZEN, so this
    // test's validator gets a randomness-stabilisation window wide enough that its fold (tip slot
    // 500) is past epoch 1's freeze point — otherwise η(E+1) is a still-moving projection and the
    // follow is required to withhold it. Only the premise changes; the FOLLOW-6 assertion below is
    // unchanged. The shared validatorFactory keeps its narrow 100-slot window for the other tests.
    Supplier<PeerHeaderValidator> base =
        () ->
            new PeerHeaderValidator(
                seedNonces(),
                0L,
                new HashMap<>(),
                -1L,
                Map.of(),
                EpochSchedule.forNetwork("preview"),
                EpochSchedule.forNetwork("preview").firstSlotOf(1), // ⇒ epoch 1's η is frozen
                (raw, nonce, sigma, lead, vrfHash) -> true,
                2160);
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
            0L,
            MultiPeerConfig.builder().liveEpochNonce(producerEta).build());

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
    // FOLLOW-6: the IMMEDIATE next epoch is served from the winner's nextNonce (η(E+1) is finalized
    // a
    // randomness-stability window before the boundary), so the producer does not forfeit the first
    // slots of E+1; two epochs ahead is still genuinely unreached ⇒ null.
    assertArrayEquals(
        winner.nextEpochNonce(),
        producerEta.forEpoch(winner.currentEpoch() + 1),
        "nextNonce is served for the immediate next epoch (FOLLOW-6)");
    assertNull(
        producerEta.forEpoch(winner.currentEpoch() + 2),
        "η is epoch-gated: null two epochs ahead — that η is not yet knowable");
  }

  /**
   * #67 — the 4400466 wedge: when our tip is a block we forged that LOST the height race, it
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

  /** Build a fresh, EMPTY ChainDb (no blocks) — the fresh-from-snapshot bootstrap state. */
  private static ChainDb emptyChain(java.nio.file.Path dir) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
  }

  /** A follower seeded to begin from {@code fallbackStart} when its chain store is empty. */
  private static MultiPeerFollower followerFrom(
      ChainDb db, boolean cryptoAccept, MultiPeerFollower.PeerSession peer, Point fallbackStart) {
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, new NoopSink()),
        new MultiPeerSelection(ChainOrder.conway()),
        validatorFactory(cryptoAccept),
        8,
        address -> peer,
        fallbackStart,
        0L);
  }

  /**
   * Incident #52 — a PREVIEW node ADOPTED the PREPROD chain on catch-up. The outbound network magic
   * IS enforced (the foreign peer passed the magic-2 handshake via cross-testnet config); the gap
   * is on the chain-ADOPT path: bean had NO genesis/provenance check. A peer can return ANY hash as
   * the ChainSync intersection — one bean never offered and that is NOT on bean's chain. From an
   * empty store (fresh from a snapshot) the executor's bootstrap path then adopts the whole foreign
   * branch with no ancestor check, so a longer FOREIGN-GENESIS chain is taken wholesale.
   *
   * <p>The fix's invariant: bean only ever adopts a chain that intersects its OWN chain at a real,
   * verified point — the returned intersection MUST be one of the points bean offered. A foreign
   * anchor is rejected at fragment-open and the peer is banned, regardless of the magic handshake
   * or the Praos crypto check passing. Here the longer foreign chain MUST NOT be adopted (the store
   * stays empty) and the offending peer MUST be banned.
   */
  @Test
  @Timeout(10)
  void rejectsAForeignGenesisChainOnBootstrapFromAnEmptyStore(@TempDir java.nio.file.Path dir) {
    ChainDb db = emptyChain(dir);
    // The trusted snapshot point we would legitimately begin from (the only point we offer here).
    Point snapshotStart = Point.at(1_000, filled(32, 0x11));
    // A FOREIGN chain off a hash we never offered and that is not on our chain (the preprod genesis
    // analogue), genuinely longer — it would win Praos longest-chain if it were ever considered.
    byte[] foreignAnchor = filled(32, 0xBE); // not snapshotStart, not in our (empty) store
    byte[] f1 = hdr(4_000_001, 100_000_001L, foreignAnchor, 0x40);
    byte[] f2 = hdr(4_000_002, 100_000_002L, hashOf(f1), 0x40);
    byte[] f3 = hdr(4_000_003, 100_000_003L, hashOf(f2), 0x40);
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.at(100_000_000L, foreignAnchor), // the peer LIES: returns a hash we never offered
            List.of(
                new ChainSyncMessage.RollForward(f1, ANY_TIP),
                new ChainSyncMessage.RollForward(f2, ANY_TIP),
                new ChainSyncMessage.RollForward(f3, ANY_TIP),
                new ChainSyncMessage.AwaitReply()));

    MultiPeerFollower follower = followerFrom(db, true, peer, snapshotStart);
    follower.runPeer(
        "foreignPeer", () -> !peer.exhausted() && !follower.registry().isBanned("foreignPeer"));

    assertTrue(
        db.tip().isEmpty(), "the FOREIGN-genesis chain was NOT adopted — our store stays empty");
    assertTrue(
        follower.registry().isBanned("foreignPeer"),
        "the peer offering a non-descending (foreign) chain is banned");
  }

  /**
   * Incident #52, the running-node variant: with a non-empty chain, a peer that returns an
   * intersection point bean never offered (not on bean's chain) is rejected AT FRAGMENT-OPEN — no
   * candidate fragment is ever registered for it and it is banned — before any header is streamed
   * or fork choice runs. Our chain is left untouched.
   */
  @Test
  @Timeout(10)
  void rejectsAndBansAPeerWhoseIntersectionIsNotOnOurChain(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir); // h0..h3
    byte[] ourTip = db.tip().orElseThrow().hash();
    byte[] foreignAnchor = filled(32, 0xBE); // a hash we never offered / is not on our chain
    byte[] f4 = hdr(4_000_001, 100_000_001L, foreignAnchor, 0x40);
    byte[] f5 = hdr(4_000_002, 100_000_002L, hashOf(f4), 0x40);
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.at(100_000_000L, foreignAnchor),
            List.of(
                new ChainSyncMessage.RollForward(f4, ANY_TIP),
                new ChainSyncMessage.RollForward(f5, ANY_TIP),
                new ChainSyncMessage.AwaitReply()));

    MultiPeerFollower follower = follower(db, true, peer);
    follower.runPeer(
        "foreignPeer", () -> !peer.exhausted() && !follower.registry().isBanned("foreignPeer"));

    assertEquals(3, db.tip().orElseThrow().blockNo(), "our chain is untouched by the foreign peer");
    assertArrayEquals(ourTip, db.tip().orElseThrow().hash(), "our tip is unchanged");
    assertTrue(
        follower.registry().isBanned("foreignPeer"), "the foreign-intersection peer is banned");
    assertTrue(
        follower.registry().fragment("foreignPeer").isEmpty(),
        "no candidate fragment was ever registered for the foreign peer (rejected at open)");
  }

  /**
   * Positive (must still work): a legitimate longer chain that DOES intersect our chain at a real,
   * offered point is still adopted. The provenance gate must reject foreign chains WITHOUT breaking
   * valid same-network reorgs.
   */
  @Test
  @Timeout(10)
  void stillAdoptsALongerChainThatIntersectsOurChainAtARealPoint(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir); // h0..h3
    byte[] tip = db.tip().orElseThrow().hash();
    byte[] h4 = hdr(4, 400, tip, 0x40);
    byte[] h5 = hdr(5, 500, hashOf(h4), 0x40);
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.at(300, tip), // the peer returns OUR tip — a real, offered intersection point
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(300, tip), ANY_TIP),
                new ChainSyncMessage.RollForward(h4, ANY_TIP),
                new ChainSyncMessage.RollForward(h5, ANY_TIP),
                new ChainSyncMessage.AwaitReply()));

    follower(db, true, peer).runPeer("peerA", () -> !peer.exhausted());

    assertEquals(5, db.tip().orElseThrow().blockNo(), "the valid same-network reorg still adopts");
    assertArrayEquals(hashOf(h5), db.tip().orElseThrow().hash());
  }

  // FOLLOW-10: the follower's eager per-candidate ledger seam (setEagerCandidateLedger) was removed
  // as dead code — it was never wired into any production follow. Its former wiring test
  // (eagerlyAppliesEachCandidateAndPublishesTheWinnerOnAdoption) went with it. The standalone
  // MultiForkCandidateLedger component keeps its own coverage in MultiForkCandidateLedgerTest and
  // SyntheticMultiForkSoakIT, which drive it directly rather than through the follower.

  /**
   * Positive (bootstrap): a fresh-from-snapshot empty store that begins at its trusted snapshot
   * point (an OFFERED point) and is then served the chain extending it still bootstraps normally —
   * the gate accepts the offered fallback-start anchor.
   */
  @Test
  @Timeout(10)
  void stillBootstrapsFromTheOfferedSnapshotStart(@TempDir java.nio.file.Path dir) {
    Point snapshotStart = Point.at(1_000, filled(32, 0x11));
    // M3: production positions the snapshot start (FullNodeMain.openChainDb: the snapshot tip is the
    // bootstrap parent); a hash-only anchor is refused. Block 0 at slot 1000, so b1 is block 1.
    ChainDb db =
        new ChainDb(
            new ImmutableDb(dir.resolve("immutable")),
            2160,
            new com.zw3rk.bean.storage.ChainExtension.Parent(0, 1_000, snapshotStart.hash()),
            false);
    // The chain extends the snapshot point itself (its prevHash == the snapshot anchor hash).
    byte[] b1 = hdr(1, 1_001, snapshotStart.hash(), 0x40);
    byte[] b2 = hdr(2, 1_002, hashOf(b1), 0x40);
    ScriptedPeer peer =
        new ScriptedPeer(
            snapshotStart, // returns the OFFERED snapshot start — a legitimate bootstrap anchor
            List.of(
                new ChainSyncMessage.RollForward(b1, ANY_TIP),
                new ChainSyncMessage.RollForward(b2, ANY_TIP),
                new ChainSyncMessage.AwaitReply()));

    MultiPeerFollower follower = followerFrom(db, true, peer, snapshotStart);
    follower.runPeer("peerA", () -> !peer.exhausted());

    assertEquals(
        2, db.tip().orElseThrow().blockNo(), "bootstrapped from the offered snapshot start");
    assertFalse(follower.registry().isBanned("peerA"), "a legitimate bootstrap peer is not banned");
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

  /**
   * #64 Stage 1 — the warm/hot seam. A peer driven with {@code hot == false} CONNECTS (its session
   * is held — the per-connection N2nDuplex keeps diffusing our chain) but never runs the CONSUME
   * protocols: no findIntersect, no requestNext, no fetchRange, and no candidate fragment is ever
   * registered — so it is never a fork-choice candidate and a longer chain it WOULD have served is
   * ignored. This is what lets the split grow diffusion reach while shrinking the consume set.
   */
  @Test
  @Timeout(10)
  void warmHeldPeerKeepsItsSessionButDoesNotConsume(@TempDir java.nio.file.Path dir)
      throws Exception {
    ChainDb db = ourChain(dir); // h0..h3
    byte[] tip = db.tip().orElseThrow().hash();
    byte[] h4 = hdr(4, 400, tip, 0x40);
    byte[] h5 = hdr(5, 500, hashOf(h4), 0x40);
    // a peer that WOULD serve a genuinely longer chain if consumed — to prove the warm peer ignores
    // it.
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.at(300, tip),
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(300, tip), ANY_TIP),
                new ChainSyncMessage.RollForward(h4, ANY_TIP),
                new ChainSyncMessage.RollForward(h5, ANY_TIP),
                new ChainSyncMessage.AwaitReply()));
    MultiPeerFollower f = follower(db, true, peer);

    java.util.concurrent.atomic.AtomicBoolean run =
        new java.util.concurrent.atomic.AtomicBoolean(true);
    Thread t = Thread.ofVirtual().start(() -> f.runPeer("warm", run::get, () -> false)); // WARM
    long deadline = System.currentTimeMillis() + 5_000;
    while (!f.connectedPeers().contains("warm") && System.currentTimeMillis() < deadline) {
      Thread.sleep(5);
    }
    assertTrue(
        f.connectedPeers().contains("warm"), "the warm peer connected (its session is held)");
    Thread.sleep(60); // a beat — a HOT peer would have consumed + adopted h5 by now

    assertEquals(0, peer.findIntersectCalls(), "warm: no findIntersect (no consume)");
    assertEquals(0, peer.requestNextCalls.get(), "warm: no requestNext (no consume)");
    assertEquals(0, peer.fetchRangeCalls.get(), "warm: never a BlockFetch source");
    assertTrue(f.registry().fragment("warm").isEmpty(), "warm: no candidate fragment registered");
    assertEquals(3, db.tip().orElseThrow().blockNo(), "our chain is untouched (no adoption)");

    run.set(false);
    t.interrupt(); // break the warm-hold poll sleep so the thread exits promptly
    t.join(2_000);
  }

  // -----------------------------------------------------------------------------------------------
  // #110 — make multi-peer follow safe for the from-genesis leios producer (the 32 h tip-rollback).
  // -----------------------------------------------------------------------------------------------

  /**
   * #110 bug 1 (STALE INTERSECT). A from-genesis producer seeds the per-peer validators from its
   * own η-fold — but that seed point must NEVER anchor the intersect. The findIntersect offer must
   * lead with the node's REAL current chain tip (recentCheckpoints), so a peer holding the same
   * recent chain intersects RECENT, not at the (older) fold seed — the defect that rolled the leios
   * tip back 32 h onto a stale point. Here {@code fallbackStart} is an OLD seed slot; the offer
   * must still lead with our real tip and never carry the seed as an anchor while the store holds a
   * real chain.
   */
  @Test
  @Timeout(10)
  void fromGenesisSeedNeverAnchorsIntersectAheadOfTheRealTip(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir); // recent chain h0..h3, tip = block 3 @ slot 300
    byte[] tip = db.tip().orElseThrow().hash();
    // The from-genesis η-fold seed is the producer's tip AT BOOT — a REAL earlier stored block that
    // the live follow has since grown past. Here it is block 1 (@ slot 100), while the chain is now
    // at block 3. It must seed only the validator η/σ, NEVER anchor the intersect ahead of the tip.
    byte[] boot0 = hdr(0, 0, new byte[0], 0x40);
    byte[] boot1 = hdr(1, 100, hashOf(boot0), 0x40);
    Point oldSeed = Point.at(100, hashOf(boot1)); // block 1 — the stale boot tip (a real ancestor)
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.at(300, tip), // the peer has our recent chain and returns our real tip
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(300, tip), ANY_TIP),
                new ChainSyncMessage.AwaitReply()));

    MultiPeerFollower f =
        followerFrom(db, true, peer, oldSeed); // fallbackStart = the OLD boot seed
    f.runPeer("peerA", () -> !peer.exhausted());

    List<Point> offered = peer.intersectOffers.get(0);
    assertArrayEquals(
        tip, offered.get(0).hash(), "the intersect LEADS with the node's real tip, not the seed");
    assertEquals(
        300,
        offered.get(0).slotNo(),
        "the lead intersect is the recent tip slot (300), not the stale from-genesis seed slot"
            + " (100)");
    assertFalse(
        f.registry().isBanned("peerA"),
        "a same-chain peer intersecting at the real recent tip is followed, not banned");
  }

  /**
   * <b>P4a</b> ({@code lode/plan/leios-fork-recovery.md}) — the seed point must also be OFFERED.
   * The seed is a state-consistent settled checkpoint; a peer that picks it can be seeded exactly
   * ({@code fastForwardToAnchor}'s seed-point fast path), whereas a peer whose best common ancestor
   * is below the seed is refused and banned for the process lifetime — the fork trap. Offering the
   * seed point LAST (lowest priority: findIntersect takes the first offered point the peer holds)
   * cannot pull the anchor down while a recent point matches, so #110's real-tip lead is preserved.
   */
  @Test
  @Timeout(10)
  void theSeedCheckpointPointIsAlsoOfferedAsALastResortIntersection(
      @TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir); // recent chain h0..h3, tip = block 3 @ slot 300
    byte[] tip = db.tip().orElseThrow().hash();
    // Block 0 is on our chain but sits at offset 3 from the tip, which recentCheckpoints'
    // exponential ladder (0, 1, 2, 4, …) skips — so it is NOT already among the offered points.
    Point seed = Point.at(0, hashOf(hdr(0, 0, new byte[0], 0x40)));
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.at(300, tip),
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(300, tip), ANY_TIP),
                new ChainSyncMessage.AwaitReply()));

    MultiPeerFollower f = followerFrom(db, true, peer, seed);
    f.runPeer("peerA", () -> !peer.exhausted());

    List<Point> offered = peer.intersectOffers.get(0);
    assertArrayEquals(
        tip, offered.get(0).hash(), "#110 preserved: the offer still LEADS with the real tip");
    Point last = offered.get(offered.size() - 1);
    // F10: while the immutable tip is still genesis, Origin takes the final slot after the
    // seed — so the seed is second-to-last here, still offered as the seedable last resort.
    assertTrue(
        last.isOrigin(), "Origin is offered LAST while the immutable tip is still genesis");
    Point seedSlot = offered.get(offered.size() - 2);
    assertEquals(
        seed.slotNo(),
        seedSlot.slotNo(),
        "the seed checkpoint point is offered just before Origin, so a peer that shares"
            + " nothing more recent can still intersect at a point we can seed exactly");
    assertArrayEquals(seed.hash(), seedSlot.hash());
  }

  /**
   * F10 (round 6, owner-approved "Offer Origin while young"): a 1-block local chain whose immutable
   * tip is still genesis meets an empty peer. Upstream's ChainSync client anchors its fragment at
   * genesis until k blocks are immutable, so genesis must stay selectable: the offer carries
   * Origin last, the empty peer answers Origin, no ban fires, and the peer's later blocks (built
   * on our tip, which it adopted from us) are adopted through the genesis-anchored fragment.
   */
  @Test
  @Timeout(10)
  void youngChainIntersectsAnEmptyPeerAtOriginWithoutBanAndAdoptsItsLaterBlocks(
      @TempDir java.nio.file.Path dir) {
    ChainDb db = emptyChain(dir);
    byte[] b0 = hdr(0, 0, new byte[0], 0x40);
    assertTrue(db.addBlock(toBlock(b0)), "the genesis block is appended");
    assertTrue(
        db.settledTip().isEmpty(), "nothing settled yet: the immutable tip is still genesis");
    byte[] b1 = hdr(1, 100, hashOf(b0), 0x40);
    byte[] b2 = hdr(2, 200, hashOf(b1), 0x40);
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.ORIGIN, // the empty peer holds nothing but genesis
            List.of(
                new ChainSyncMessage.RollBackward(Point.ORIGIN, ANY_TIP),
                new ChainSyncMessage.RollForward(b0, ANY_TIP),
                new ChainSyncMessage.RollForward(b1, ANY_TIP),
                new ChainSyncMessage.RollForward(b2, ANY_TIP),
                new ChainSyncMessage.AwaitReply()));

    // fallbackStart null = the production cold from-genesis boot (empty store at boot, so the
    // boot seed point is null and the per-peer validators carry the genesis η₀/epoch seed).
    MultiPeerFollower f = followerFrom(db, true, peer, null);
    f.runPeer("peerA", () -> !peer.exhausted());

    List<Point> offered = peer.intersectOffers.get(0);
    assertTrue(offered.size() > 1, "more than the lone tip is offered while young");
    assertArrayEquals(
        hashOf(b0), offered.get(0).hash(), "the offer still LEADS with the real tip");
    assertTrue(
        offered.get(offered.size() - 1).isOrigin(),
        "Origin is offered LAST while the immutable tip is still genesis");
    assertFalse(
        f.registry().isBanned("peerA"),
        "an empty peer intersecting at the offered Origin is not banned");
    assertEquals(2, db.tip().orElseThrow().blockNo(), "the peer's later blocks are adopted");
    assertArrayEquals(hashOf(b2), db.tip().orElseThrow().hash());
  }

  /**
   * F10 converse: once the immutable tip is past genesis (blocks settled k-deep), Origin leaves
   * the offer — a peer can no longer anchor at genesis, and the seed point (when not already on
   * the ladder) is the last resort again.
   */
  @Test
  @Timeout(30)
  void originIsNotOfferedOnceTheImmutableTipIsPastGenesis(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1);
    byte[] prev = new byte[0];
    for (int n = 0; n <= 2; n++) {
      byte[] h = hdr(n, 100L * n, prev, 0x40);
      assertTrue(db.addBlock(toBlock(h)), "block " + n + " appended");
      prev = hashOf(h);
    }
    db.awaitSettled();
    assertTrue(
        db.settledTip().isPresent(), "blocks settled k-deep: the immutable tip is past genesis");
    byte[] tip = db.tip().orElseThrow().hash();
    // A settled-checkpoint-style seed, as production passes once a checkpoint exists.
    Point seed = Point.at(100, db.settledTip().orElseThrow().hash());
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.at(200, tip),
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(200, tip), ANY_TIP),
                new ChainSyncMessage.AwaitReply()));

    MultiPeerFollower f = followerFrom(db, true, peer, seed);
    f.runPeer("peerA", () -> !peer.exhausted());

    List<Point> offered = peer.intersectOffers.get(0);
    assertTrue(
        offered.stream().noneMatch(Point::isOrigin),
        "Origin is NOT offered once the immutable tip is past genesis");
    assertFalse(
        f.registry().isBanned("peerA"), "a same-chain peer is still followed, not banned");
  }

  /**
   * Round 8 item 1 (owner-approved genesis-fork fix): two nodes each forge their own block 0
   * before peering (the P7 partition). While the immutable tip is still genesis (nothing
   * settled) and the seed is genesis-compatible (null = the production cold from-genesis boot),
   * Origin is a valid common ancestor: the loser rolls its 1-block fork back to genesis and
   * adopts the VRF-preferred chain as an ordinary sub-k switch — no ban, no STUCK.
   */
  @Test
  @Timeout(30)
  void genesisRootedForksConvergeWhileYoung(@TempDir java.nio.file.Path dir) {
    ChainDb db =
        new ChainDb(
            new ImmutableDb(dir.resolve("immutable")),
            3,
            new ChainExtension.Parent(-1, -1, new byte[0]),
            false);
    // Our own block 0: a big VRF output, so the peer's block wins the equal-height tiebreak.
    byte[] ours = hdrWithIssuer(0, 100, new byte[0], filled(32, 0xA1), 0xFF);
    assertTrue(db.addBlock(toBlock(ours)), "our own block 0 is stored");
    assertTrue(db.settledTip().isEmpty(), "nothing settled yet: the immutable tip is genesis");
    // The peer's competing block 0: same slot, different issuer, numerically smaller VRF output.
    byte[] peerBlock = hdrWithIssuer(0, 100, new byte[0], filled(32, 0xB2), 0x01);
    Tip peerTip = new Tip(Point.at(100, hashOf(peerBlock)), 0);
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.ORIGIN,
            List.of(
                new ChainSyncMessage.RollBackward(Point.ORIGIN, peerTip),
                new ChainSyncMessage.RollForward(peerBlock, peerTip),
                new ChainSyncMessage.AwaitReply()));

    // fallbackStart null = the production cold from-genesis boot.
    MultiPeerFollower f = followerFrom(db, true, peer, null);
    f.runPeer("peerA", () -> !peer.exhausted());

    assertFalse(
        f.registry().isBanned("peerA"), "the preferred fork is adopted, not banned");
    assertNull(
        f.lastAdoptStuckOutcome(), "the switch completes at once — no STUCK outcome recorded");
    assertEquals(0, db.tip().orElseThrow().blockNo(), "the loser is back on a block 0");
    assertArrayEquals(
        hashOf(peerBlock), db.tip().orElseThrow().hash(), "the loser adopts the preferred fork");
  }

  /**
   * M1 (round-11 review): the sibling of {@link #genesisRootedForksConvergeWhileYoung} that pins
   * the adoption kind. The loser displaces its own block 0 for the preferred fork, so the
   * switch is traced {@code SwitchedToAFork} — as upstream does ({@code ChainSel} classifies by
   * {@code getRollback chainDiff > 0}) — and locli counts the P7 partition convergence as an
   * adoption.
   * Before the fix the empty (Origin) ancestor was treated as "never a displacement" and the same
   * switch was traced {@code AddedToCurrentChain}.
   */
  @Test
  @Timeout(30)
  void genesisRootedForkConvergenceEmitsSwitchedToAFork(@TempDir java.nio.file.Path dir) {
    try (TraceCapture trace = new TraceCapture()) {
      ChainDb db =
          new ChainDb(
              new ImmutableDb(dir.resolve("immutable")),
              3,
              new ChainExtension.Parent(-1, -1, new byte[0]),
              false);
      // Our own block 0: a big VRF output, so the peer's block wins the equal-height tiebreak.
      byte[] ours = hdrWithIssuer(0, 100, new byte[0], filled(32, 0xA1), 0xFF);
      assertTrue(db.addBlock(toBlock(ours)), "our own block 0 is stored");
      assertTrue(db.settledTip().isEmpty(), "nothing settled yet: the immutable tip is genesis");
      // The peer's competing block 0: same slot, different issuer, numerically smaller VRF output.
      byte[] peerBlock = hdrWithIssuer(0, 100, new byte[0], filled(32, 0xB2), 0x01);
      Tip peerTip = new Tip(Point.at(100, hashOf(peerBlock)), 0);
      ScriptedPeer peer =
          new ScriptedPeer(
              Point.ORIGIN,
              List.of(
                  new ChainSyncMessage.RollBackward(Point.ORIGIN, peerTip),
                  new ChainSyncMessage.RollForward(peerBlock, peerTip),
                  new ChainSyncMessage.AwaitReply()));

      // fallbackStart null = the production cold from-genesis boot.
      MultiPeerFollower f = followerFrom(db, true, peer, null);
      f.runPeer("peerA", () -> !peer.exhausted());

      assertFalse(
          f.registry().isBanned("peerA"), "the preferred fork is adopted, not banned");
      assertArrayEquals(
          hashOf(peerBlock), db.tip().orElseThrow().hash(), "the loser adopts the preferred fork");
      List<String> lines = trace.adoption();
      assertEquals(1, lines.size(), trace.out.toString());
      assertTrue(
          lines.get(0).contains("\"ns\":\"ChainDB.AddBlockEvent.SwitchedToAFork\""),
          "a displacing switch is SwitchedToAFork: " + lines);
      assertTrue(
          lines.get(0).contains("\"newtip\":\"" + newtip(peerBlock) + "\""),
          "the adopted tip: " + lines);
      assertFalse(lines.get(0).contains("AddedToCurrentChain"), "not a plain extension: " + lines);
    }
  }

  /**
   * Round 8 item 1 converse: once the immutable tip is past genesis, a genesis-rooted fork is
   * still refused — the empty anchor no longer fast-forwards, the fragment never opens, and the
   * peer is banned exactly as before (SEC-F-3 unchanged).
   */
  @Test
  @Timeout(30)
  void genesisRootedForkStillRefusedOnceSettled(@TempDir java.nio.file.Path dir) {
    ChainDb db =
        new ChainDb(
            new ImmutableDb(dir.resolve("immutable")),
            3,
            new ChainExtension.Parent(-1, -1, new byte[0]),
            false);
    byte[] prev = new byte[0];
    for (int n = 0; n <= 4; n++) {
      byte[] h = hdr(n, 100L * (n + 1), prev, 0x40);
      assertTrue(db.addBlock(toBlock(h)), "block " + n + " appended");
      prev = hashOf(h);
    }
    db.awaitSettled();
    assertTrue(
        db.settledTip().isPresent(), "blocks settled k-deep: the immutable tip is past genesis");
    byte[] ourTip = db.tip().orElseThrow().hash();
    // A competing block 0 off genesis — the fork root the young chain would have adopted.
    byte[] forkBlock = hdrWithIssuer(0, 100, new byte[0], filled(32, 0xB2), 0x01);
    Tip forkTip = new Tip(Point.at(100, hashOf(forkBlock)), 0);
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.ORIGIN,
            List.of(
                new ChainSyncMessage.RollBackward(Point.ORIGIN, forkTip),
                new ChainSyncMessage.RollForward(forkBlock, forkTip),
                new ChainSyncMessage.AwaitReply()));

    MultiPeerFollower f = followerFrom(db, true, peer, null);
    f.runPeer("peerA", () -> !peer.exhausted() && !f.registry().isBanned("peerA"));

    assertTrue(
        f.registry().isBanned("peerA"), "a genesis-rooted fork is refused once settled");
    assertArrayEquals(ourTip, db.tip().orElseThrow().hash(), "our chain is untouched");
  }

  /**
   * H2 (round-9 review): the sibling of {@link #genesisRootedForksConvergeWhileYoung} with a real
   * ENFORCE {@link ChainDbReorgExecutor.BranchLedgerValidator} and a from-genesis {@link
   * MultiForkUtxoSink} behind the gate. Before the fix the gate held the peer's block 0 as
   * HELD_UNJUDGED for ever — the fork never converged; after it the switch completes exactly like
   * the gateless path.
   */
  @Test
  @Timeout(30)
  void genesisRootedForkConvergesUnderEnforceGate(@TempDir java.nio.file.Path dir) {
    ChainDb db =
        new ChainDb(
            new ImmutableDb(dir.resolve("immutable")),
            3,
            new ChainExtension.Parent(-1, -1, new byte[0]),
            false);
    // Our own block 0: a big VRF output, so the peer's block wins the equal-height tiebreak.
    byte[] ours = hdrWithIssuer(0, 100, new byte[0], filled(32, 0xA1), 0xFF);
    assertTrue(db.addBlock(toBlock(ours)), "our own block 0 is stored");
    assertTrue(db.settledTip().isEmpty(), "nothing settled yet: the immutable tip is genesis");

    // The gate's world: a from-genesis sink and trackers holding our block 0, behind ENFORCE.
    MemorySettled settled = new MemorySettled();
    MultiForkUtxoSink gateSink =
        new MultiForkUtxoSink(
            new MultiForkUtxo(settled, "main"), "main", null, LedgerPoint.GENESIS, 8, 8);
    LedgerStateTracker gateTracker =
        new LedgerStateTracker(
            new LedgerState(), EpochSchedule.forNetwork("preview"), 0, 0, 0, 16);
    GovernanceTracker gateGov =
        new GovernanceTracker(GovState.EMPTY, VoteDelegationState.EMPTY);
    // Mirror PastPointWiring on a from-genesis boot: the state before the first block is named
    // ORIGIN before anything is folded.
    gateTracker.seedOriginAnchor();
    gateGov.seedPointStateAnchor(LedgerPoint.ORIGIN);
    LedgerPoint ourPoint = new LedgerPoint(100, hashOf(ours));
    byte[] ourBlock = conwayBlock(BlockHeader.decode(ours).rawHeader());
    gateSink.applyBlock(ourPoint, ourBlock);
    gateTracker.applyBlock(ourPoint, ourBlock);
    gateGov.applyBlock(ourPoint, ourBlock);
    BlockValidator gateValidator =
        new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0);
    gateValidator.setEpochOfSlot(EpochSchedule.forNetwork("preview")::epochOf);
    MultiPeerBranchLedgerGate gate =
        MultiPeerBranchLedgerGate.configure(
            gateValidator,
            MultiPeerBranchLedgerGate.Mode.ENFORCE,
            false,
            new AnchoredBranchLedger(gateSink, gateValidator, gateTracker, gateGov));

    // The peer's competing block 0: same slot, different issuer, numerically smaller VRF output.
    byte[] peerBlock = hdrWithIssuer(0, 100, new byte[0], filled(32, 0xB2), 0x01);
    Tip peerTip = new Tip(Point.at(100, hashOf(peerBlock)), 0);
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.ORIGIN,
            List.of(
                new ChainSyncMessage.RollBackward(Point.ORIGIN, peerTip),
                new ChainSyncMessage.RollForward(peerBlock, peerTip),
                new ChainSyncMessage.AwaitReply()));

    // fallbackStart null = the production cold from-genesis boot.
    MultiPeerFollower f = followerFrom(db, true, peer, null);
    f.setBranchLedgerValidator(gate);
    f.runPeer("peerA", () -> !peer.exhausted());

    assertFalse(
        f.registry().isBanned("peerA"), "the preferred fork is adopted, not banned");
    assertNull(
        f.lastAdoptStuckOutcome(), "the switch completes at once — no STUCK outcome recorded");
    assertEquals(0, db.tip().orElseThrow().blockNo(), "the loser is back on a block 0");
    assertArrayEquals(
        hashOf(peerBlock), db.tip().orElseThrow().hash(), "the loser adopts the preferred fork");
  }

  /**
   * Round 8 item 2 (owner-approved boot redial): early redials start fast (~1 s), double per
   * consecutive quick failure, and stay bounded by the configured steady-state backoff; a zero
   * cap (tests) stays zero, and a session that lived at least the bound resets the growth.
   */
  @Test
  void earlyRedialsStartFastGrowAndStayBounded() {
    assertEquals(1_000L, MultiPeerFollower.reconnectDelayMillis(0, 5_000L));
    assertEquals(2_000L, MultiPeerFollower.reconnectDelayMillis(1, 5_000L));
    assertEquals(4_000L, MultiPeerFollower.reconnectDelayMillis(2, 5_000L));
    assertEquals(5_000L, MultiPeerFollower.reconnectDelayMillis(3, 5_000L));
    assertEquals(5_000L, MultiPeerFollower.reconnectDelayMillis(30, 5_000L));
    assertEquals(0L, MultiPeerFollower.reconnectDelayMillis(9, 0L));
    assertEquals(0, MultiPeerFollower.nextQuickFailures(6_000L, 5_000L, 7));
    assertEquals(0, MultiPeerFollower.nextQuickFailures(5_000L, 5_000L, 7));
    assertEquals(8, MultiPeerFollower.nextQuickFailures(100L, 5_000L, 7));
    assertEquals(0, MultiPeerFollower.nextQuickFailures(0L, 0L, 3));
  }

  /**
   * M1 (round-9 review): the early-redial backoff reset every fourth redial — the session's
   * "lived" time was read after the backoff sleep, so the sleep counted as lived time and a
   * bound-length sleep reset the growth. Against an always-instantly-failing peer the delays now
   * go 1, 2, 4, 5, 5… s, never resetting.
   *
   * <p>The sleeper parks for real: with a no-op sleep the ordering bug is unobservable (nothing
   * accrues lived time either way). Five iterations park 1+2+4+5+5 = 17 s.
   */
  @Test
  @Timeout(120)
  void earlyRedialDelaysGrowToTheBoundWithoutResetting(@TempDir java.nio.file.Path dir) {
    ChainDb db = emptyChain(dir);
    List<Long> delays = Collections.synchronizedList(new ArrayList<>());
    MultiPeerFollower f =
        new MultiPeerFollower(
            db,
            new ReorgCoordinator(db, new NoopSink()),
            new MultiPeerSelection(ChainOrder.conway()),
            validatorFactory(false),
            8,
            peer -> {
              throw new RuntimeException("test: the peer always fails instantly");
            },
            null,
            5_000L);
    // Record each delay, then park for real — the lived-time bug needs real sleeping to show.
    f.setRedialSleeperForTest(
        millis -> {
          delays.add(millis);
          try {
            Thread.sleep(millis);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    f.runPeer("peerA", () -> delays.size() < 5);

    assertEquals(
        List.of(1_000L, 2_000L, 4_000L, 5_000L, 5_000L),
        delays,
        "instant failures back off to the bound and stay there — the sleep never resets");
  }

  /**
   * #110 bug 2 (FAST-EVICT KILLS THE HUB / strands the follow). On a single-hub net (all magic-164
   * stake advertises ONE relay) the node's only path forward is that one peer; a freshly-connected
   * peer streams forward from an old intersect and looks "behind the field" for a beat. Evicting
   * the last/only peer strands the follow (the tip froze 32 h behind). The never-strand floor keeps
   * ≥1 peer every tick regardless of {@code minKeep} — here the sole peer is silent (no headers)
   * with {@code minKeep = 0}, and must still NOT be evicted.
   */
  @Test
  @Timeout(10)
  void neverEvictsTheLastOrOnlyPeer(@TempDir java.nio.file.Path dir) {
    MultiPeerFollower f =
        follower(ourChain(dir), true, new ScriptedPeer(Point.at(0, ZERO32), List.of()));
    var health = new PeerHealthMonitor(new PeerHealth.Thresholds(3, 8_000, 30_000, 0), 60_000);
    Map<String, AtomicBoolean> wanted = new ConcurrentHashMap<>();
    wanted.put("only", new AtomicBoolean(true));
    long now = 0;
    // The sole peer delivers NO headers (absent from the heights map) → a silence candidate past
    // the
    // 30 s window. Without the floor, minKeep=0 would drop it (stranding the follow to zero peers).
    f.healthTick(health, Map.of(), wanted, now); // firstSeen = 0
    Set<String> everEvicted = new java.util.HashSet<>();
    for (int i = 1; i <= 5; i++) {
      now += 40_000; // 40s, 80s, … — far past the 30 s silent window
      everEvicted.addAll(f.healthTick(health, Map.of(), wanted, now));
    }
    assertTrue(
        everEvicted.isEmpty(),
        "the last/only peer is NEVER evicted (that would strand the follow)");
    assertTrue(wanted.get("only").get(), "the sole peer stays wanted");
  }

  /**
   * #110 bug 2 (companion): a peer BEHIND the field but still ADVANCING is catching up, not stalled
   * — it must NOT be evicted. Only genuine no-progress (silent / non-advancing) peers are shed.
   * This is what lets a peer that anchored behind the node's tip stream forward to the network tip
   * in peace.
   */
  @Test
  @Timeout(10)
  void aBehindButAdvancingPeerIsNotEvicted(@TempDir java.nio.file.Path dir) {
    MultiPeerFollower f =
        follower(ourChain(dir), true, new ScriptedPeer(Point.at(0, ZERO32), List.of()));
    var health = new PeerHealthMonitor(new PeerHealth.Thresholds(3, 8_000, 30_000, 1), 60_000);
    Map<String, AtomicBoolean> wanted = new ConcurrentHashMap<>();
    for (String p : List.of("best", "catchup")) {
      wanted.put(p, new AtomicBoolean(true));
    }
    long now = 0;
    f.healthTick(health, heights(100, "best", "catchup"), wanted, now); // warm-up
    Set<String> everEvicted = new java.util.HashSet<>();
    for (int i = 1; i <= 5; i++) {
      now += 4_000;
      Map<String, Long> h = new HashMap<>();
      h.put("best", 100 + 10L * i); // the field climbs by 10/tick
      h.put("catchup", 100 + 5L * i); // behind the field by ≥3 blocks BUT advancing every tick
      everEvicted.addAll(f.healthTick(health, h, wanted, now));
    }
    assertTrue(
        everEvicted.isEmpty(),
        "a peer behind the field but still ADVANCING is catching up — never evicted (#110)");
    assertTrue(wanted.get("catchup").get(), "the catching-up peer stays wanted");
  }

  /**
   * #110 bug 3 (DESTRUCTIVE DEEP ROLLBACK — the serious one). A peer that RollBackwards to a point
   * deeper than k below our adopted tip is offering a fork honest Praos never produces. The follow
   * must DROP (ban) it and truncate NOTHING — never destructively rewind settled history (the leios
   * follow adopted a ≈117 000-slot / ≫k rollback and lost 32 h of chain). k is injected small so
   * the guard is exercised without a k-deep chain; a shallow reorg is unaffected (covered
   * elsewhere).
   */
  @Test
  @Timeout(10)
  void deepRollbackBeyondKBansThePeerAndKeepsSettledChain(@TempDir java.nio.file.Path dir) {
    // our chain h0..h5 (tip = block 5 @ slot 500), capturing block 1's identity hash as we build.
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    byte[] block1 = null;
    byte[] tip = null;
    for (int n = 0; n <= 5; n++) {
      byte[] h = hdr(n, 100L * n, prev, 0x40);
      db.addBlock(toBlock(h));
      prev = hashOf(h);
      if (n == 1) {
        block1 = hashOf(h);
      }
      if (n == 5) {
        tip = hashOf(h);
      }
    }
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.at(500, tip), // intersect at our real tip (block 5)
            List.of(
                new ChainSyncMessage.RollBackward(
                    Point.at(500, tip), ANY_TIP), // cursor positioning
                new ChainSyncMessage.RollBackward(
                    Point.at(100, block1), ANY_TIP))); // deep roll to block 1 (depth 4)
    MultiPeerFollower f =
        follower(db, true, peer, MultiPeerConfig.builder().securityParamK(2).build());

    f.runPeer("deepPeer", () -> !peer.exhausted());

    assertTrue(f.registry().isBanned("deepPeer"), "a k+-deep rollback bans the peer (#110)");
    assertEquals(
        5,
        db.tip().orElseThrow().blockNo(),
        "the settled chain is untouched — no destructive truncation");
  }

  /**
   * HC62 (−): the #110 guard measured depth from the CURRENT tip, while the authoritative ChainDb
   * gate (CON-22) measures from the high-water mark. After a rollback lowered the tip, a chained
   * walk of {@code <= k} steps passed the follower and was refused only by the store. With k = 2:
   * high-water 5, tip rolled back to 4, a peer rolling to block 2 is 3 below the high-water mark
   * (refused by both gates now) though only 2 below the tip. (+) Rolling to block 3 — 2 below the
   * mark — is not banned.
   */
  @Test
  @Timeout(10)
  void deepRollbackDepthIsMeasuredFromTheHighWaterMark(@TempDir java.nio.file.Path dir) {
    for (int target : new int[] {2, 3}) {
      ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable-" + target)), 2);
      byte[] prev = new byte[0];
      byte[][] hashes = new byte[6][];
      for (int n = 0; n <= 5; n++) {
        byte[] h = hdr(n, 100L * n, prev, 0x40);
        db.addBlock(toBlock(h));
        prev = hashOf(h);
        hashes[n] = prev;
      }
      assertTrue(db.rollbackTo(hashes[4]), "setup: a shallow rollback lowers the tip to 4");
      assertEquals(5, db.highWaterBlockNo());
      ScriptedPeer peer =
          new ScriptedPeer(
              Point.at(400, hashes[4]),
              List.of(
                  new ChainSyncMessage.RollBackward(Point.at(400, hashes[4]), ANY_TIP),
                  new ChainSyncMessage.RollBackward(
                      Point.at(100L * target, hashes[target]), ANY_TIP)));
      MultiPeerFollower f =
          follower(db, true, peer, MultiPeerConfig.builder().securityParamK(2).build());

      f.runPeer("chainedPeer", () -> !peer.exhausted());

      assertEquals(
          target == 2,
          f.registry().isBanned("chainedPeer"),
          "rollback to block " + target + " with high-water 5 and k = 2");
      assertEquals(4, db.tip().orElseThrow().blockNo(), "the store is untouched either way");
    }
  }

  /**
   * #183 (LF-2), test (a)/(c). The SAME k+-deep RollBackward from an operator-TRUSTED seed
   * (configured via {@code --peers} / {@code --target}) must NOT ban it — the seed is
   * authoritative, so a deep divergence means bean is on the wrong fork and must re-anchor, not
   * remove the one peer holding canonical (which wedged the live leios follow: seed banned "fork
   * deeper than k", frozen at block 17246 while the seed held block 18431). The settled chain is
   * still never truncated at this ChainSync gate; the committed re-anchor happens in
   * selectAndMaybeSwitch.
   */
  @Test
  @Timeout(10)
  void deepRollbackFromATrustedSeedIsNeverBanned(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    byte[] block1 = null;
    byte[] tip = null;
    for (int n = 0; n <= 5; n++) {
      byte[] h = hdr(n, 100L * n, prev, 0x40);
      db.addBlock(toBlock(h));
      prev = hashOf(h);
      if (n == 1) {
        block1 = hashOf(h);
      }
      if (n == 5) {
        tip = hashOf(h);
      }
    }
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.at(500, tip),
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(500, tip), ANY_TIP),
                new ChainSyncMessage.RollBackward(Point.at(100, block1), ANY_TIP))); // depth 4 > k
    MultiPeerFollower f =
        follower(
            db,
            true,
            peer,
            MultiPeerConfig.builder().securityParamK(2).seedPeers(Set.of("trustedSeed")).build());

    f.runPeer("trustedSeed", () -> !peer.exhausted());

    assertFalse(
        f.registry().isBanned("trustedSeed"),
        "an operator-trusted seed is NEVER banned on a >k rollback (#183)");
    assertTrue(f.registry().isTrusted("trustedSeed"), "the seed is recognised as a trust anchor");
    assertEquals(
        5,
        db.tip().orElseThrow().blockNo(),
        "the settled chain is still untouched at the ChainSync gate — no destructive truncation");
  }

  /**
   * Captures locli lines for one test. The slot clock stays clear so a scripted body fetch, which
   * has no real arrival instant, does not emit {@code CompletedBlockFetch}.
   */
  private static final class TraceCapture implements AutoCloseable {
    final StringBuilder out = new StringBuilder();
    private final LocliTraceEmitter previous;

    TraceCapture() {
      previous = LocliTraceHookup.setInstalledForTests(new LocliTraceEmitter(out));
      LocliBlockFetchTrace.clearSlotClockForTests();
    }

    List<String> adoption() {
      return out.toString().lines().filter(line -> line.contains("AddBlockEvent")).toList();
    }

    List<String> kind(String kind) {
      String needle = "\"kind\":\"" + kind + "\"";
      return out.toString().lines().filter(line -> line.contains(needle)).toList();
    }

    @Override
    public void close() {
      if (previous == null) {
        LocliTraceHookup.clearInstalledForTests();
      } else {
        LocliTraceHookup.setInstalledForTests(previous);
      }
      LocliBlockFetchTrace.clearSlotClockForTests();
    }
  }

  private static String newtip(byte[] ns8) {
    BlockHeader header = BlockHeader.decode(ns8);
    return LocliTraceHookup.hex(header.headerHash()) + "@" + header.slot();
  }

  /** A tip slot past every header in these tests, so a run buffers until {@code AwaitReply}. */
  private static final Tip AHEAD = new Tip(Point.at(50_000, filled(32, 0)), 100);

  private static void setReanchorPauses(ChainDb db, int pauses) {
    try {
      Field field = ChainDb.class.getDeclaredField("reanchorPauses");
      field.setAccessible(true);
      synchronized (db) {
        field.setInt(db, pauses);
      }
    } catch (ReflectiveOperationException e) {
      throw new AssertionError("reanchorPauses", e);
    }
  }

  @Test
  @Timeout(10)
  void oneBlockForwardExtensionEmitsAddedToCurrentChainOnly(@TempDir java.nio.file.Path dir) {
    try (TraceCapture trace = new TraceCapture()) {
      ChainDb db = ourChain(dir);
      byte[] tip = db.tip().orElseThrow().hash();
      byte[] h4 = hdr(4, 400, tip, 0x40);
      ScriptedPeer peer =
          new ScriptedPeer(
              Point.at(300, tip),
              List.of(
                  new ChainSyncMessage.RollBackward(Point.at(300, tip), ANY_TIP),
                  new ChainSyncMessage.RollForward(h4, ANY_TIP),
                  new ChainSyncMessage.AwaitReply()));

      follower(db, true, peer).runPeer("peerA", () -> !peer.exhausted());

      List<String> lines = trace.adoption();
      assertEquals(1, lines.size(), trace.out.toString());
      assertTrue(lines.get(0).contains("\"ns\":\"ChainDB.AddBlockEvent.AddedToCurrentChain\""));
      assertTrue(lines.get(0).contains("\"kind\":\"AddedToCurrentChain\""));
      assertTrue(lines.get(0).contains("\"newtip\":\"" + newtip(h4) + "\""));
      assertFalse(lines.get(0).contains("SwitchedToAFork"));
      assertFalse(lines.get(0).contains("chainLengthDelta"));
      assertFalse(lines.get(0).contains("newSuffixSelectView"));
      assertFalse(trace.out.toString().contains("AdoptedBlock"));
    }
  }

  @Test
  @Timeout(10)
  void alreadyOnChainSwitchEmitsNothing(@TempDir java.nio.file.Path dir) {
    try (TraceCapture trace = new TraceCapture()) {
      ChainDb db = ourChain(dir);
      byte[] prev = new byte[0];
      List<BlockHeader> branch = new ArrayList<>();
      for (int n = 0; n <= 3; n++) {
        byte[] ns8 = hdr(n, 100L * n, prev, 0x40);
        branch.add(BlockHeader.decode(ns8));
        prev = hashOf(ns8);
      }
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(
              db,
              new ReorgCoordinator(db, new NoopSink()),
              headers -> Optional.of(List.of()));
      ChainDbReorgExecutor.ExecReport report =
          executor.executeReport(branch.get(0).headerHash(), branch);

      assertEquals(ChainSelection.Outcome.SWITCHED, report.outcome());
      assertEquals(ChainDbReorgExecutor.Appended.NOTHING, report.appended());
      assertNull(report.committed());
      MultiPeerFollower.traceCommitted(report);

      assertEquals("", trace.out.toString());
    }
  }

  @Test
  @Timeout(10)
  void rejectedForwardExtensionEmitsTheKeptPrefixOnly(@TempDir java.nio.file.Path dir) {
    try (TraceCapture trace = new TraceCapture()) {
      ChainDb db = ourChain(dir);
      byte[] tip = db.tip().orElseThrow().hash();
      byte[] h4 = hdr(4, 400, tip, 0x40);
      byte[] h5 = hdr(5, 500, hashOf(h4), 0x40);
      byte[] rejected = hashOf(h5);
      BlockSink sink =
          new BlockSink() {
            @Override
            public void applyBlock(LedgerPoint point, byte[] rawBlock) {
              if (Arrays.equals(point.hash(), rejected)) {
                throw new IllegalStateException("reject the second block");
              }
            }

            @Override
            public void rollbackTo(LedgerPoint point) {}
          };
      ScriptedPeer peer =
          new ScriptedPeer(
              Point.at(300, tip),
              List.of(
                  new ChainSyncMessage.RollBackward(Point.at(300, tip), AHEAD),
                  new ChainSyncMessage.RollForward(h4, AHEAD),
                  new ChainSyncMessage.RollForward(h5, AHEAD),
                  new ChainSyncMessage.AwaitReply()));

      follower(db, true, peer, MultiPeerConfig.defaults(), sink)
          .runPeer("peerA", () -> !peer.exhausted());

      assertEquals(4, db.tip().orElseThrow().blockNo(), "the valid prefix stayed appended");
      assertArrayEquals(hashOf(h4), db.tip().orElseThrow().hash());
      List<String> lines = trace.adoption();
      assertEquals(1, lines.size(), trace.out.toString());
      assertTrue(lines.get(0).contains("\"kind\":\"AddedToCurrentChain\""));
      assertTrue(lines.get(0).contains("\"newtip\":\"" + newtip(h4) + "\""));
      // The rejected header was queued, so its DownloadedHeader line is in the file. The adoption
      // line is the kept prefix only.
      assertFalse(lines.get(0).contains(LocliTraceHookup.hex(rejected)));
      assertFalse(lines.get(0).contains("SwitchedToAFork"));
      assertFalse(trace.out.toString().contains("AdoptedBlock"));
    }
  }

  @Test
  @Timeout(10)
  void forkSwitchEmitsSwitchedToAForkNotAddedToCurrentChain(@TempDir java.nio.file.Path dir) {
    try (TraceCapture trace = new TraceCapture()) {
      ChainDb db = ourChain(dir);
      byte[] h3 = db.tip().orElseThrow().hash();
      db.addBlock(toBlock(hdr(4, 401, h3, 0x4F)));
      byte[] h4 = hdr(4, 400, h3, 0x40);
      byte[] h5 = hdr(5, 500, hashOf(h4), 0x40);
      ScriptedPeer peer =
          new ScriptedPeer(
              Point.at(300, h3),
              List.of(
                  new ChainSyncMessage.RollBackward(Point.at(300, h3), AHEAD),
                  new ChainSyncMessage.RollForward(h4, AHEAD),
                  new ChainSyncMessage.RollForward(h5, AHEAD),
                  new ChainSyncMessage.AwaitReply()));

      follower(db, true, peer).runPeer("peerA", () -> !peer.exhausted());

      assertArrayEquals(hashOf(h5), db.tip().orElseThrow().hash());
      List<String> lines = trace.adoption();
      assertEquals(1, lines.size(), trace.out.toString());
      assertTrue(lines.get(0).contains("\"ns\":\"ChainDB.AddBlockEvent.SwitchedToAFork\""));
      assertTrue(lines.get(0).contains("\"kind\":\"TraceAddBlockEvent.SwitchedToAFork\""));
      assertTrue(lines.get(0).contains("\"newtip\":\"" + newtip(h5) + "\""));
      assertFalse(lines.get(0).contains("AddedToCurrentChain"));
      assertFalse(trace.out.toString().contains("AdoptedBlock"));
    }
  }

  /**
   * CN24 (owner ruling 2026-12-06): by DEFAULT a trusted seed's chain that forks deeper than k below
   * our tip is not switched to — the reference never makes such a switch. The opt-in is exercised
   * by {@link #trustedDeepSwitchEmitsTheDeepChunksTip}. The seed stays unbanned.
   */
  @Test
  @Timeout(20)
  void cn24_defaultRefusesTheDeepSwitchOntoATrustedSeed(@TempDir java.nio.file.Path dir) {
    System.clearProperty(MultiPeerFollower.DEEP_TRUSTED_REANCHOR_PROPERTY);
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2);
    setReanchorPauses(db, 1);
    try {
      byte[] prev = new byte[0];
      for (int n = 0; n <= 5; n++) {
        byte[] ns8 = hdr(n, 100L * n, prev, 0x40);
        db.addBlock(toBlock(ns8));
        prev = hashOf(ns8);
      }
      ChainExtension.Parent anchor =
          db.recentCheckpointParents(16).stream()
              .filter(parent -> parent.blockNo() == 1)
              .findFirst()
              .orElseThrow();
      byte[] forkPrev = anchor.hash();
      List<ChainSyncMessage> script = new ArrayList<>();
      script.add(new ChainSyncMessage.RollBackward(Point.at(anchor.slotNo(), anchor.hash()), AHEAD));
      for (int n = 2; n <= 6; n++) {
        byte[] ns8 = hdr(n, 100L * n + 1, forkPrev, 0x41, 9_000_000L);
        forkPrev = hashOf(ns8);
        script.add(new ChainSyncMessage.RollForward(ns8, AHEAD));
      }
      script.add(new ChainSyncMessage.AwaitReply());
      ScriptedPeer peer = new ScriptedPeer(Point.at(anchor.slotNo(), anchor.hash()), script);
      MultiPeerFollower f =
          follower(db, true, peer, MultiPeerConfig.builder().seedPeers(Set.of("peerA")).securityParamK(4).build());

      f.runPeer("peerA", () -> !peer.exhausted());

      assertEquals(5, db.tip().orElseThrow().blockNo(), "bean keeps its own chain, as the reference");
      assertFalse(f.registry().isBanned("peerA"), "the trusted seed is held, never banned");
    } finally {
      setReanchorPauses(db, 0);
      db.close();
    }
  }

  /**
   * ChainDb {@code k} is 2 and the settler is paused, so block 1 stays in the volatile fragment and
   * a fork from it is deeper than {@code k}. The trusted seed's deep report chunks on the declared
   * body size, so the committed tip is the first fork header, not the fragment tip.
   */
  @Test
  @Timeout(20)
  void trustedDeepSwitchEmitsTheDeepChunksTip(@TempDir java.nio.file.Path dir) {
    // CN24: the deep re-anchor onto a trusted seed is an explicit operator opt-in (default off).
    System.setProperty(MultiPeerFollower.DEEP_TRUSTED_REANCHOR_PROPERTY, "true");
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2);
    setReanchorPauses(db, 1);
    try (TraceCapture trace = new TraceCapture()) {
      byte[] prev = new byte[0];
      for (int n = 0; n <= 5; n++) {
        byte[] ns8 = hdr(n, 100L * n, prev, 0x40);
        db.addBlock(toBlock(ns8));
        prev = hashOf(ns8);
      }
      ChainExtension.Parent anchor =
          db.recentCheckpointParents(16).stream()
              .filter(parent -> parent.blockNo() == 1)
              .findFirst()
              .orElseThrow();
      assertEquals(2, db.maxRollbackDepth());
      assertTrue(db.get(anchor.hash()).isPresent(), "the deep ancestor is still stored");
      long bodySize = 9_000_000L;
      byte[] forkPrev = anchor.hash();
      List<byte[]> fork = new ArrayList<>();
      List<ChainSyncMessage> script = new ArrayList<>();
      script.add(new ChainSyncMessage.RollBackward(Point.at(anchor.slotNo(), anchor.hash()), AHEAD));
      for (int n = 2; n <= 6; n++) {
        byte[] ns8 = hdr(n, 100L * n + 1, forkPrev, 0x41, bodySize);
        assertEquals(bodySize, BlockHeader.decode(ns8).bodySize());
        fork.add(ns8);
        forkPrev = hashOf(ns8);
        script.add(new ChainSyncMessage.RollForward(ns8, AHEAD));
      }
      script.add(new ChainSyncMessage.AwaitReply());
      ScriptedPeer peer =
          new ScriptedPeer(Point.at(anchor.slotNo(), anchor.hash()), script);

      follower(
              db,
              true,
              peer,
              MultiPeerConfig.builder().seedPeers(Set.of("peerA")).securityParamK(4).build())
          .runPeer("peerA", () -> !peer.exhausted());

      assertEquals(2, db.tip().orElseThrow().blockNo(), "the deep chunk is the first fork block");
      assertArrayEquals(hashOf(fork.get(0)), db.tip().orElseThrow().hash());
      List<String> lines = trace.adoption();
      assertEquals(1, lines.size(), trace.out.toString());
      assertTrue(lines.get(0).contains("\"kind\":\"TraceAddBlockEvent.SwitchedToAFork\""));
      assertTrue(lines.get(0).contains("\"newtip\":\"" + newtip(fork.get(0)) + "\""));
      assertFalse(lines.get(0).contains(LocliTraceHookup.hex(hashOf(fork.get(fork.size() - 1)))));
      assertFalse(lines.get(0).contains("AddedToCurrentChain"));
      assertFalse(trace.out.toString().contains("AdoptedBlock"));
    } finally {
      System.clearProperty(MultiPeerFollower.DEEP_TRUSTED_REANCHOR_PROPERTY);
      setReanchorPauses(db, 0);
      db.close();
    }
  }

  /**
   * The sink rejects the fork block at block number 5. The store switch has already applied the
   * longer fork, so {@code maxTipBlockNo} is 6, and the failure rollback (not deep-capable) only
   * reaches a target within {@code k} of that mark. Block 4 is inside that window, the displaced
   * chain is strictly longer, and the restore puts our tip back. An earlier rejection target is
   * refused and leaves the switched fork in place.
   */
  @Test
  @Timeout(20)
  void trustedDeepRejectionThatRestoresOurChainEmitsNothing(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2);
    setReanchorPauses(db, 1);
    try (TraceCapture trace = new TraceCapture()) {
      byte[] prev = new byte[0];
      byte[] ourTip = null;
      for (int n = 0; n <= 5; n++) {
        byte[] ns8 = hdr(n, 100L * n, prev, 0x40);
        db.addBlock(toBlock(ns8));
        prev = hashOf(ns8);
        ourTip = prev;
      }
      ChainExtension.Parent anchor =
          db.recentCheckpointParents(16).stream()
              .filter(parent -> parent.blockNo() == 1)
              .findFirst()
              .orElseThrow();
      byte[] forkPrev = anchor.hash();
      byte[] rejected = null;
      List<ChainSyncMessage> script = new ArrayList<>();
      script.add(new ChainSyncMessage.RollBackward(Point.at(anchor.slotNo(), anchor.hash()), AHEAD));
      for (int n = 2; n <= 6; n++) {
        byte[] ns8 = hdr(n, 100L * n + 1, forkPrev, 0x41);
        if (n == 5) {
          rejected = hashOf(ns8);
        }
        forkPrev = hashOf(ns8);
        script.add(new ChainSyncMessage.RollForward(ns8, AHEAD));
      }
      script.add(new ChainSyncMessage.AwaitReply());
      byte[] rejectHash = rejected;
      BlockSink sink =
          new BlockSink() {
            @Override
            public void applyBlock(LedgerPoint point, byte[] rawBlock) {
              if (Arrays.equals(point.hash(), rejectHash)) {
                throw new IllegalStateException("reject the deep block at block number 5");
              }
            }

            @Override
            public void rollbackTo(LedgerPoint point) {}
          };
      ScriptedPeer peer = new ScriptedPeer(Point.at(anchor.slotNo(), anchor.hash()), script);

      follower(
              db,
              true,
              peer,
              MultiPeerConfig.builder().seedPeers(Set.of("peerA")).securityParamK(4).build(),
              sink)
          .runPeer("peerA", () -> !peer.exhausted());

      assertEquals(5, db.tip().orElseThrow().blockNo(), "our chain was put back");
      assertArrayEquals(ourTip, db.tip().orElseThrow().hash(), "our chain was put back");
      assertEquals(List.of(), trace.adoption(), trace.out.toString());
      assertFalse(trace.out.toString().contains("AdoptedBlock"));
      assertFalse(trace.out.toString().contains("SwitchedToAFork"));
      assertFalse(trace.out.toString().contains("AddedToCurrentChain"));
    } finally {
      setReanchorPauses(db, 0);
      db.close();
    }
  }

  /**
   * The branch extends the tip, so the depth taken before the body fetch is 0. During that fetch a
   * block lands on the tip. The candidate is strictly longer, the default commit guard still
   * switches, and the landed block is displaced. Locli must count that as a fork.
   */
  @Test
  @Timeout(20)
  void preFetchRollbackDepthZeroDisplacesABlockLandedDuringFetchAndEmitsSwitchedToAFork(
      @TempDir java.nio.file.Path dir) {
    try (TraceCapture trace = new TraceCapture()) {
      ChainDb db = ourChain(dir);
      byte[] tip = db.tip().orElseThrow().hash();
      byte[] h4 = hdr(4, 400, tip, 0x40);
      byte[] h5 = hdr(5, 500, hashOf(h4), 0x40);
      byte[] local = hdr(4, 401, tip, 0x4F);
      List<BlockHeader> branch = List.of(BlockHeader.decode(h4), BlockHeader.decode(h5));
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(
              db,
              new ReorgCoordinator(db, new NoopSink()),
              headers -> {
                assertTrue(
                    db.addBlock(toBlock(local)),
                    "a local block lands on the tip during the body fetch");
                List<ReorgCoordinator.ForkBlock> out = new ArrayList<>();
                for (BlockHeader h : headers) {
                  byte[] hashBytes = h.headerHash();
                  out.add(
                      new ReorgCoordinator.ForkBlock(
                          new ChainDb.Block(
                              h.blockNo(),
                              h.slot(),
                              hashBytes,
                              h.prevHash(),
                              h.rawHeader(),
                              new byte[] {0x01}),
                          new LedgerPoint(h.slot(), hashBytes),
                          new byte[] {0x02}));
                }
                return Optional.of(out);
              });

      ChainDbReorgExecutor.ExecReport report = executor.executeReport(tip, branch);

      assertEquals(0L, report.rollbackDepth(), "depth is taken before the fetch");
      assertTrue(report.displacedChain(), "the block that landed during the fetch was displaced");
      assertTrue(
          report.appended() != ChainDbReorgExecutor.Appended.NOTHING,
          "the guarded commit still switched");
      assertEquals(ChainSelection.Outcome.SWITCHED, report.outcome());
      assertEquals(5L, db.tip().orElseThrow().blockNo());
      assertArrayEquals(hashOf(h5), db.tip().orElseThrow().hash());
      assertTrue(db.get(hashOf(local)).isEmpty(), "the mid-fetch block is no longer on chain");
      MultiPeerFollower.traceCommitted(report);

      List<String> lines = trace.adoption();
      assertEquals(1, lines.size(), trace.out.toString());
      assertTrue(lines.get(0).contains("\"ns\":\"ChainDB.AddBlockEvent.SwitchedToAFork\""));
      assertTrue(lines.get(0).contains("\"kind\":\"TraceAddBlockEvent.SwitchedToAFork\""));
      assertTrue(lines.get(0).contains("\"newtip\":\"" + newtip(h5) + "\""));
      assertFalse(lines.get(0).contains("AddedToCurrentChain"));
    }
  }

  private static final Instant LOCLI_CLOCK_START = Instant.parse("2022-06-20T00:00:00Z");

  /** TraceCapture clears the slot clock; completions need one or they are omitted. */
  private static void installLocliClock() {
    LocliBlockFetchTrace.setSlotClockForTests(
        new SlotClock(LOCLI_CLOCK_START, Duration.ofSeconds(1)));
  }

  @Test
  @Timeout(20)
  void passingBodyEmitsCompletedBlockFetchBeforeALaterRejection(@TempDir java.nio.file.Path dir) {
    byte[] ns0 = hdr(4, 400, filled(32, 0x11), 0x40);
    byte[] ns1 = hdr(5, 500, hashOf(ns0), 0x41);
    BlockHeader h0 = BlockHeader.decode(ns0);
    BlockHeader h1 = BlockHeader.decode(ns1);
    byte[] body0 = conwayBlock(h0.rawHeader());
    byte[] body1 = new byte[] {0x00};
    ScriptedPeer session = new ScriptedPeer(Point.ORIGIN, List.of());
    MultiPeerFollower follower =
        follower(ourChain(dir), true, new ScriptedPeer(Point.ORIGIN, List.of()));
    Instant[] arrived = {LOCLI_CLOCK_START.plusSeconds(400), LOCLI_CLOCK_START.plusSeconds(500)};
    boolean[] stored = {false, false};
    try (TraceCapture trace = new TraceCapture()) {
      installLocliClock();
      Optional<MultiPeerFollower.CheckedFetch> silent =
          follower.checkOnFetchTask(session, List.of(h0), List.of(body0));
      assertTrue(silent.orElseThrow() instanceof MultiPeerFollower.CheckedFetch.Verified);
      assertEquals(List.of(), trace.kind("CompletedBlockFetch"), "the 3-arg check emits nothing");

      Optional<MultiPeerFollower.CheckedFetch> checked =
          follower.checkOnFetchTask(
              session, List.of(h0, h1), List.of(body0, body1), arrived, stored, "peerA");
      MultiPeerFollower.CheckedFetch.Rejected rejected =
          assertInstanceOf(
              MultiPeerFollower.CheckedFetch.Rejected.class, checked.orElseThrow());
      assertArrayEquals(h1.headerHash(), rejected.at().headerHash());
      List<String> done = trace.kind("CompletedBlockFetch");
      assertEquals(1, done.size(), trace.out.toString());
      assertTrue(done.get(0).contains(LocliTraceHookup.hex(h0.headerHash())));
      assertFalse(done.get(0).contains(LocliTraceHookup.hex(h1.headerHash())));
    }
  }

  @Test
  @Timeout(20)
  void shortBodyListEmitsNoCompletedBlockFetch(@TempDir java.nio.file.Path dir) {
    byte[] ns0 = hdr(4, 400, filled(32, 0x11), 0x40);
    byte[] ns1 = hdr(5, 500, hashOf(ns0), 0x41);
    BlockHeader h0 = BlockHeader.decode(ns0);
    BlockHeader h1 = BlockHeader.decode(ns1);
    ScriptedPeer session = new ScriptedPeer(Point.ORIGIN, List.of());
    MultiPeerFollower follower =
        follower(ourChain(dir), true, new ScriptedPeer(Point.ORIGIN, List.of()));
    Instant[] arrived = {LOCLI_CLOCK_START.plusSeconds(400), LOCLI_CLOCK_START.plusSeconds(500)};
    boolean[] stored = {false, false};
    try (TraceCapture trace = new TraceCapture()) {
      installLocliClock();
      Optional<MultiPeerFollower.CheckedFetch> emptyBodies =
          follower.checkOnFetchTask(session, List.of(h0, h1), List.of(), arrived, stored, "peerA");
      assertTrue(emptyBodies.orElseThrow() instanceof MultiPeerFollower.CheckedFetch.Short);
      Optional<MultiPeerFollower.CheckedFetch> oneBody =
          follower.checkOnFetchTask(
              session,
              List.of(h0, h1),
              List.of(conwayBlock(h0.rawHeader())),
              arrived,
              stored,
              "peerA");
      assertTrue(oneBody.orElseThrow() instanceof MultiPeerFollower.CheckedFetch.Short);
      assertTrue(
          follower
              .checkOnFetchTask(session, List.of(h0, h1), null, arrived, stored, "peerA")
              .isEmpty());
      assertEquals(List.of(), trace.kind("CompletedBlockFetch"), trace.out.toString());
    }
  }

  /**
   * The flag both fetch sites compute: {@code chainDb.get(hash).isPresent() ||
   * LocliForgedHashes.contains(hash)} ({@code NodeFollower.flushBatch} and {@code
   * MultiPeerFollower.branchBuilderFor}). A forged hash absent from the chain still suppresses the
   * request and the completion. A hash that is neither forged nor stored still requests.
   */
  @Test
  @Timeout(20)
  void forgedHashSuppressesRequestAndCompletionEvenWhenAbsentFromTheChain(
      @TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir);
    byte[] forgedNs8 = hdr(9, 900, filled(32, 0x31), 0x19);
    byte[] otherNs8 = hdr(10, 1000, filled(32, 0x32), 0x1A);
    BlockHeader forged = BlockHeader.decode(forgedNs8);
    BlockHeader other = BlockHeader.decode(otherNs8);
    LocliForgedHashes.clearForTests();
    try (TraceCapture trace = new TraceCapture()) {
      installLocliClock();
      assertFalse(db.get(forged.headerHash()).isPresent());
      assertFalse(db.get(other.headerHash()).isPresent());
      LocliForgedHashes.note(forged.headerHash());
      boolean forgedStored =
          db.get(forged.headerHash()).isPresent()
              || LocliForgedHashes.contains(forged.headerHash());
      boolean otherStored =
          db.get(other.headerHash()).isPresent() || LocliForgedHashes.contains(other.headerHash());
      assertTrue(forgedStored);
      assertFalse(otherStored);

      LocliBlockFetchTrace.Observer observer = new LocliBlockFetchTrace.Observer();
      observer.arm(List.of(forged), forgedStored, "peerA");
      observer.requested(
          Point.at(forged.slot(), forged.headerHash()),
          Point.at(forged.slot(), forged.headerHash()));
      LocliBlockFetchTrace.completed(
          forged, LOCLI_CLOCK_START.plusSeconds(900), "peerA", forgedStored);
      assertEquals(List.of(), trace.kind("SendFetchRequest"), trace.out.toString());
      assertEquals(List.of(), trace.kind("CompletedBlockFetch"), trace.out.toString());

      observer.arm(List.of(other), otherStored, "peerA");
      observer.requested(
          Point.at(other.slot(), other.headerHash()),
          Point.at(other.slot(), other.headerHash()));
      LocliBlockFetchTrace.completed(
          other, LOCLI_CLOCK_START.plusSeconds(1000), "peerA", otherStored);
      List<String> requests = trace.kind("SendFetchRequest");
      assertEquals(1, requests.size(), trace.out.toString());
      assertTrue(requests.get(0).contains(LocliTraceHookup.hex(other.headerHash())));
      assertFalse(requests.get(0).contains(LocliTraceHookup.hex(forged.headerHash())));
      List<String> done = trace.kind("CompletedBlockFetch");
      assertEquals(1, done.size(), trace.out.toString());
      assertTrue(done.get(0).contains(LocliTraceHookup.hex(other.headerHash())));
      assertFalse(done.get(0).contains(LocliTraceHookup.hex(forged.headerHash())));
    } finally {
      LocliForgedHashes.clearForTests();
    }
  }

  /** CN139 (+): the offsets are the reference mkOffsets list, ending in the exact-k point. */
  @Test
  void cn139_offsetsMatchTheReferenceFibonacciListEndingInK() {
    assertEquals(
        List.of(
            0L, 1L, 2L, 3L, 5L, 8L, 13L, 21L, 34L, 55L, 89L, 144L, 233L, 377L, 610L, 987L, 1597L,
            2160L),
        MultiPeerFollower.intersectOffsets(2160, 5001));
    assertEquals(List.of(0L, 1L, 2L, 3L, 5L), MultiPeerFollower.intersectOffsets(5, 5001));
    assertEquals(
        List.of(0L, 1L, 2L, 3L, 5L, 8L, 13L, 21L, 30L),
        MultiPeerFollower.intersectOffsets(2160, 30),
        "a short chain uses its length as k, as the reference");
  }

  /** CN139 (-): the old exponential offsets (4, 16, 32, ... 16384) are no longer offered. */
  @Test
  void cn139_divergingPeerAtTip5000AnchorsAt4997NotAt4996() {
    long tip = 5000;
    List<Long> blocks = new ArrayList<>();
    for (long off : MultiPeerFollower.intersectOffsets(2160, tip + 1)) {
      blocks.add(tip - off);
    }
    assertEquals(List.of(5000L, 4999L, 4998L, 4997L, 4995L), blocks.subList(0, 5));
    assertFalse(blocks.contains(4996L), "the old exponential list reached 4996 via offset 4");
    assertEquals(
        4997L,
        blocks.stream().filter(b -> b <= 4997).findFirst().orElseThrow(),
        "a peer diverging at 4997 anchors there, not at 4996");
    assertEquals(2840L, blocks.get(blocks.size() - 1), "the exact-k point is the oldest offered");
  }

  /** CN139 regression: the MsgFindIntersect list a real follower sends uses those offsets. */
  @Test
  @Timeout(20)
  void cn139_findIntersectOffersTheReferencePoints(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    byte[] tip = null;
    for (int n = 0; n <= 29; n++) {
      byte[] h = hdr(n, 100L * n, prev, 0x40);
      db.addBlock(toBlock(h));
      prev = hashOf(h);
      tip = prev;
    }
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.at(2900, tip),
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(2900, tip), ANY_TIP),
                new ChainSyncMessage.AwaitReply()));
    MultiPeerFollower f = follower(db, true, peer);
    f.runPeer("cn139", () -> !peer.exhausted());

    List<Point> expected = new ArrayList<>();
    for (long off : MultiPeerFollower.intersectOffsets(2160, 30)) {
      long no = 29 - off;
      if (no < 0) {
        break;
      }
      ChainExtension.Parent p = db.atNumber(no).map(b -> new ChainExtension.Parent(b.blockNo(), b.slotNo(), b.hash())).orElseThrow();
      expected.add(Point.at(p.slotNo(), p.hash()));
    }
    List<Point> offered = peer.intersectOffers.get(0);
    assertEquals(expected, offered.subList(0, expected.size()));
    assertEquals(8, expected.size(), "blocks 29,28,27,26,24,21,16,8");
  }

  private static ChainSyncMessage.RollBackward foreignRollback() {
    return new ChainSyncMessage.RollBackward(Point.at(9_999, filled(32, 0x77)), ANY_TIP);
  }

  private static ChainDb sixBlockChain(java.nio.file.Path dir, byte[][] hashes) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    for (int n = 0; n <= 5; n++) {
      byte[] h = hdr(n, 100L * n, prev, 0x40);
      db.addBlock(toBlock(h));
      prev = hashOf(h);
      hashes[n] = prev;
    }
    return db;
  }

  /** CN140 (-/regression): a RollBackward to a foreign point holds the peer off, no ban, once. */
  @Test
  @Timeout(10)
  void cn140_foreignRollbackHoldsTheUntrustedPeerOff(@TempDir java.nio.file.Path dir) {
    byte[][] hashes = new byte[6][];
    ChainDb db = sixBlockChain(dir, hashes);
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.at(500, hashes[5]),
            List.of(new ChainSyncMessage.RollBackward(Point.at(500, hashes[5]), ANY_TIP), foreignRollback()));
    MultiPeerFollower f = follower(db, true, peer);

    f.runPeer("stranger", () -> !peer.exhausted());

    assertTrue(f.registry().isBanned("stranger"), "held off for the cooldown (CN140)");
    assertEquals(5, db.tip().orElseThrow().blockNo(), "settled chain untouched");
  }

  /** CN140 (+): a trusted seed is never held off, and a STORED point below the anchor is honest. */
  @Test
  @Timeout(10)
  void cn140_seedAndStoredPointsAreNeverHeldOff(@TempDir java.nio.file.Path dir) {
    byte[][] hashes = new byte[6][];
    ChainDb db = sixBlockChain(dir, hashes);
    ScriptedPeer seed =
        new ScriptedPeer(
            Point.at(500, hashes[5]),
            List.of(new ChainSyncMessage.RollBackward(Point.at(500, hashes[5]), ANY_TIP), foreignRollback()));
    MultiPeerFollower fs =
        follower(db, true, seed, MultiPeerConfig.builder().seedPeers(Set.of("seed")).build());
    fs.runPeer("seed", () -> !seed.exhausted());
    assertFalse(fs.registry().isBanned("seed"), "a trusted seed is authoritative");

    ScriptedPeer honest =
        new ScriptedPeer(
            Point.at(500, hashes[5]),
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(500, hashes[5]), ANY_TIP),
                new ChainSyncMessage.RollBackward(Point.at(400, hashes[4]), ANY_TIP)));
    MultiPeerFollower fh = follower(db, true, honest);
    fh.runPeer("honest", () -> !honest.exhausted());
    assertFalse(fh.registry().isBanned("honest"), "a point on our own chain is not foreign");
  }
}
