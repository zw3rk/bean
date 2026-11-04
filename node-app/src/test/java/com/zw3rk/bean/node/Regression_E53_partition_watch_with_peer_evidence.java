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

import static com.zw3rk.bean.node.Regression_partition_self_forge_watchdog_blindness.ANY_TIP;
import static com.zw3rk.bean.node.Regression_partition_self_forge_watchdog_blindness.hdr;
import static com.zw3rk.bean.node.Regression_partition_self_forge_watchdog_blindness.toBlock;
import static com.zw3rk.bean.node.Regression_partition_self_forge_watchdog_blindness.validatorFactory;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * E53 review follow-ups F2/F3/F7, end to end through the real follow loop with populated peer
 * fragments: the PARTITION watch and the partition-veto anchor judge the drought on what the peers
 * show ({@link ForgeSyncGate#classifyDrought}), read from {@link MultiPeerFollower#peerChains}.
 *
 * <p>Density 0.25 blocks/s with one own forge puts the 7-block bar at a 32 s drought and the
 * 12-block blind tail at 52 s: 20 s (five 4 s health ticks) apart, so the tests can tell the two
 * bars apart in real time. The confirm bar is 1 (the live profile's value).
 */
final class Regression_E53_partition_watch_with_peer_evidence {

  private static final double F = 0.25;
  private static final long SEVEN_BAR_MILLIS = 32_000; // 0.25 W − 1 ≥ 7
  private static final long BLIND_TAIL_MILLIS = 52_000; // 0.25 W − 1 ≥ 12

  @AfterEach
  void clearConfirmFires() {
    System.clearProperty(MultiPeerFollower.PARTITION_CONFIRM_FIRES_PROP);
  }

  /** A body for a streamed header, as BlockFetch serves it (the harness's shape). */
  private static byte[] bodyOf(byte[] ns8) {
    BlockHeader h = BlockHeader.decode(ns8);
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

  /**
   * A peer that intersects at {@code at}, rolls back to it, streams {@code before}, waits for
   * {@code go} (if any), streams {@code after}, and then parks silent until it is closed.
   */
  private static final class ScriptedPeer extends SplitPeerSessionAdapter {
    private final Point at;
    private final CountDownLatch go;
    private final Deque<ChainSyncMessage> script = new ArrayDeque<>();
    private final List<byte[]> streamed = java.util.Collections.synchronizedList(new ArrayList<>());
    final CountDownLatch parked = new CountDownLatch(1);
    private final AtomicInteger closes;
    private final int gateAt;
    private int served;

    ScriptedPeer(
        Point at,
        List<byte[]> before,
        CountDownLatch go,
        List<byte[]> after,
        AtomicInteger closes) {
      this.at = at;
      this.go = go;
      this.closes = closes;
      script.add(new ChainSyncMessage.RollBackward(at, ANY_TIP));
      for (byte[] h : before) {
        script.add(new ChainSyncMessage.RollForward(h, ANY_TIP));
      }
      gateAt = script.size();
      for (byte[] h : after) {
        script.add(new ChainSyncMessage.RollForward(h, ANY_TIP));
      }
      script.add(new ChainSyncMessage.AwaitReply());
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      return new ChainSyncMessage.IntersectFound(at, ANY_TIP);
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      if (served++ == gateAt && go != null) {
        try {
          go.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      ChainSyncMessage msg = script.pollFirst();
      if (msg == null) {
        try {
          parked.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        throw new ProtocolException("session closed (scripted peer)");
      }
      if (msg instanceof ChainSyncMessage.RollForward rf) {
        streamed.add(rf.header());
      }
      return msg;
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      List<byte[]> out = new ArrayList<>();
      for (byte[] ns8 : List.copyOf(streamed)) {
        long slot = BlockHeader.decode(ns8).slot();
        if (slot >= from.slotNo() && slot <= to.slotNo()) {
          out.add(bodyOf(ns8));
        }
      }
      return out;
    }

    @Override
    public void close() {
      closes.incrementAndGet();
      parked.countDown();
      if (go != null) {
        go.countDown();
      }
    }
  }

  /** Our chain 0..3 (slots 0..300), then the network's h4/h5 that a peer delivers. */
  private record Fixture(ChainDb db, byte[] tip3, byte[] h4, byte[] h5, byte[] h6) {}

  private static Fixture fixture(Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    for (int n = 0; n <= 3; n++) {
      byte[] h = hdr(n, 100L * n, prev, 0x40);
      assertTrue(db.addBlock(toBlock(h)));
      prev = BlockHeader.decode(h).headerHash();
    }
    byte[] h4 = hdr(4, 400, prev, 0x40);
    byte[] h5 = hdr(5, 500, BlockHeader.decode(h4).headerHash(), 0x40);
    byte[] h6 = hdr(6, 600, BlockHeader.decode(h5).headerHash(), 0x40); // our own forge
    return new Fixture(db, prev, h4, h5, h6);
  }

  private static byte[] hashOf(byte[] ns8) {
    return BlockHeader.decode(ns8).headerHash();
  }

  private static MultiPeerFollower follower(
      ChainDb db, Function<String, MultiPeerFollower.PeerSession> sessions) {
    return follower(db, sessions, java.util.Set.of());
  }

  private static MultiPeerFollower follower(
      ChainDb db,
      Function<String, MultiPeerFollower.PeerSession> sessions,
      java.util.Set<String> ownRelays) {
    System.setProperty(MultiPeerFollower.PARTITION_CONFIRM_FIRES_PROP, "1");
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, new Regression_partition_self_forge_watchdog_blindness.NoopSink()),
        new MultiPeerSelection(ChainOrder.conway()),
        validatorFactory(),
        8,
        sessions::apply,
        Point.ORIGIN,
        0L,
        MultiPeerConfig.builder().activeSlotsPerSecond(F).ownRelays(() -> ownRelays).build());
  }

  /** Wait (bounded) until the delivery baseline is seen and the anchor sits on block 5. */
  private static long awaitAnchorOnBlock5(MultiPeerFollower f) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 30_000;
    while (System.currentTimeMillis() < deadline) {
      MultiPeerFollower.NetworkDeliveryStamp a = f.vetoDeliveryAnchorForTest();
      if (f.networkDeliveryBaselineSeen() && a != null && a.tipBlockNo() == 5) {
        return f.lastNetworkDeliveryStamp().atMillis();
      }
      Thread.sleep(50);
    }
    throw new AssertionError("the baseline delivery of h4/h5 did not land");
  }

  private static void stop(
      Thread follow, AtomicBoolean running, Map<String, List<ScriptedPeer>> peers, ChainDb db)
      throws InterruptedException {
    running.set(false);
    long joinDeadline = System.currentTimeMillis() + 20_000;
    while (follow.isAlive() && System.currentTimeMillis() < joinDeadline) {
      peers.values().forEach(l -> l.forEach(ScriptedPeer::close));
      follow.join(250);
    }
    assertFalse(follow.isAlive(), "the follow loop must shut down cleanly");
    db.close();
  }

  /**
   * F7 + F3: a peer shows a competing chain that advanced during the drought (f4', f5' forking
   * below our tip at slots 510/520, two blocks after the floor). The PARTITION watch fires at the
   * 7-block bar on COMPETING_CHAIN evidence read from the populated fragments — a {@code
   * peerChains} that returned nothing would classify PEERS_FROZEN and fail here. The reconnect then
   * drops every fragment and the reconnected peers only show our own block h6
   * (PEERS_HOLD_OUR_BLOCKS, the weak class); the partition-veto anchor must hold the evidence and
   * stay CONFIRMED until the blind tail, instead of publishing HEALTHY in between.
   */
  @Test
  @Timeout(150)
  void competingChain_firesAtTheSevenBar_andTheVetoHoldsThroughTheReconnect(@TempDir Path dir)
      throws Exception {
    Fixture fx = fixture(dir);
    Point at3 = Point.at(300, fx.tip3());
    byte[] f4 = hdr(4, 510, fx.tip3(), 0x41);
    byte[] f5 = hdr(5, 520, hashOf(f4), 0x41);
    CountDownLatch forkGo = new CountDownLatch(1);
    AtomicInteger closes = new AtomicInteger();
    Map<String, List<ScriptedPeer>> peers = new ConcurrentHashMap<>();
    MultiPeerFollower follower =
        follower(
            fx.db(),
            address -> {
              List<ScriptedPeer> mine =
                  peers.computeIfAbsent(
                      address, a -> java.util.Collections.synchronizedList(new ArrayList<>()));
              ScriptedPeer p;
              if (!mine.isEmpty()) {
                // Reconnected: mirrors our chain — intersect at h5, show our own h6.
                p =
                    new ScriptedPeer(
                        Point.at(500, hashOf(fx.h5())), List.of(fx.h6()), null, List.of(), closes);
              } else if (address.equals("delivering")) {
                p = new ScriptedPeer(at3, List.of(fx.h4(), fx.h5()), null, List.of(), closes);
              } else {
                p = new ScriptedPeer(at3, List.of(), forkGo, List.of(f4, f5), closes);
              }
              mine.add(p);
              return p;
            });
    AtomicBoolean running = new AtomicBoolean(true);
    Thread follow =
        Thread.ofVirtual()
            .name("e53-competing-follow")
            .start(() -> follower.follow(List.of("delivering", "forking"), running::get));
    try {
      long delivered = awaitAnchorOnBlock5(follower);
      // We forge h6 on the delivered h5 (one own forge), then the competing chain shows up.
      assertTrue(fx.db().addBlock(toBlock(fx.h6())));
      forkGo.countDown();

      long deadline = delivered + SEVEN_BAR_MILLIS + 15_000;
      while (System.currentTimeMillis() < deadline && closes.get() == 0) {
        Thread.sleep(100);
      }
      long firedAt = System.currentTimeMillis();
      assertTrue(closes.get() >= 1, "the PARTITION watch must fire at the 7-block bar");
      assertTrue(
          firedAt - delivered < BLIND_TAIL_MILLIS,
          "it fired on the 7-block bar, not the blind tail: " + (firedAt - delivered) + " ms");
      ForgeSyncGate.ForkEvidence ev = follower.lastPartitionEvidence();
      assertNotNull(ev);
      assertEquals(
          ForgeSyncGate.DroughtEvidence.COMPETING_CHAIN,
          ev.kind(),
          "the evidence comes from the populated peer fragments: " + ev.describe());
      assertArrayEquals(hashOf(f5), ev.competing().tipHash(), "the competing tip is f5'");

      // F3: the reconnect dropped the fork peer's fragment; the reconnected peers show our h6. The
      // veto must arm and then hold until the blind tail would have armed it anyway.
      long armDeadline = firedAt + 9_000;
      while (System.currentTimeMillis() < armDeadline && !follower.isNetworkPartitionConfirmed()) {
        Thread.sleep(50);
      }
      assertTrue(follower.isNetworkPartitionConfirmed(), "the partition veto arms on the fire");
      long holdUntil = delivered + BLIND_TAIL_MILLIS - 2_000;
      int samples = 0;
      while (System.currentTimeMillis() < holdUntil) {
        assertTrue(
            follower.isNetworkPartitionConfirmed(),
            "the veto lifted "
                + (System.currentTimeMillis() - delivered)
                + " ms into the drought, before the blind tail: the anchor dropped the evidence"
                + " with the reconnect");
        samples++;
        Thread.sleep(200);
      }
      assertTrue(samples > 10, "the hold was actually observed (" + samples + " samples)");
      assertTrue(
          peers.values().stream().mapToInt(List::size).sum() > 2,
          "fixture: the peers reconnected (as mirrors of our chain)");
    } finally {
      stop(follow, running, peers, fx.db());
    }
  }

  /**
   * F2 (a): the peers hold our own forged block above the stamp and no competing chain exists — the
   * natural E53 gap. The watch must NOT fire at the 7-block bar; it fires only at the blind tail,
   * on PEERS_HOLD_OUR_BLOCKS evidence, and the veto never arms before then.
   */
  @Test
  @Timeout(150)
  void peersHoldOurBlock_noFireAtTheSevenBar_onlyAtTheBlindTail(@TempDir Path dir)
      throws Exception {
    Fixture fx = fixture(dir);
    Point at3 = Point.at(300, fx.tip3());
    CountDownLatch ourBlockGo = new CountDownLatch(1);
    AtomicInteger closes = new AtomicInteger();
    Map<String, List<ScriptedPeer>> peers = new ConcurrentHashMap<>();
    MultiPeerFollower follower =
        follower(
            fx.db(),
            address -> {
              List<ScriptedPeer> mine =
                  peers.computeIfAbsent(
                      address, a -> java.util.Collections.synchronizedList(new ArrayList<>()));
              ScriptedPeer p =
                  mine.isEmpty() && address.equals("delivering")
                      ? new ScriptedPeer(at3, List.of(fx.h4(), fx.h5()), null, List.of(), closes)
                      : mine.isEmpty()
                          // a second peer that later takes our own block h6 (it adopted it)
                          ? new ScriptedPeer(
                              at3, List.of(fx.h4(), fx.h5()), ourBlockGo, List.of(fx.h6()), closes)
                          : new ScriptedPeer(
                              Point.at(500, hashOf(fx.h5())),
                              List.of(fx.h6()),
                              null,
                              List.of(),
                              closes);
              mine.add(p);
              return p;
            });
    AtomicBoolean running = new AtomicBoolean(true);
    Thread follow =
        Thread.ofVirtual()
            .name("e53-natural-gap-follow")
            .start(() -> follower.follow(List.of("delivering", "following"), running::get));
    try {
      long delivered = awaitAnchorOnBlock5(follower);
      assertTrue(fx.db().addBlock(toBlock(fx.h6())));
      ourBlockGo.countDown(); // the peer takes our block: its tip is above the stamp, on our chain

      long quietUntil = delivered + BLIND_TAIL_MILLIS - 3_000;
      while (System.currentTimeMillis() < quietUntil) {
        assertEquals(
            0,
            closes.get(),
            "no PARTITION reconnect before the blind tail while a peer holds our block ("
                + (System.currentTimeMillis() - delivered)
                + " ms)");
        assertFalse(follower.isNetworkPartitionConfirmed(), "and no partition veto");
        Thread.sleep(200);
      }
      assertNull(follower.lastPartitionEvidence());
      long deadline = delivered + BLIND_TAIL_MILLIS + 15_000;
      while (System.currentTimeMillis() < deadline && closes.get() == 0) {
        Thread.sleep(100);
      }
      assertTrue(closes.get() >= 1, "the blind tail still forces the reconnect");
      assertEquals(
          ForgeSyncGate.DroughtEvidence.PEERS_HOLD_OUR_BLOCKS,
          follower.lastPartitionEvidence().kind());
    } finally {
      stop(follow, running, peers, fx.db());
    }
  }

  /**
   * Re-review (1): one of our own relays echoes our private chain (its tip is our h6, above the
   * stamp). It must not count as "the network holds our blocks": with the upstream frozen at the
   * stamp the drought stays PEERS_FROZEN (the 7-block bar); only an upstream that took h6 makes it
   * PEERS_HOLD_OUR_BLOCKS. Probed through the real follower's populated fragments.
   */
  @Test
  @Timeout(90)
  void ownRelayEchoingOurChain_isNotEvidenceThatTheNetworkHoldsOurBlocks(@TempDir Path dir)
      throws Exception {
    for (boolean upstreamTakesOurBlock : new boolean[] {false, true}) {
      Path run = dir.resolve(upstreamTakesOurBlock ? "held" : "frozen");
      Fixture fx = fixture(run);
      Point at3 = Point.at(300, fx.tip3());
      CountDownLatch h6Go = new CountDownLatch(1);
      AtomicInteger closes = new AtomicInteger();
      Map<String, List<ScriptedPeer>> peers = new ConcurrentHashMap<>();
      String relay = "x.relay.example:3003";
      MultiPeerFollower follower =
          follower(
              fx.db(),
              address -> {
                List<ScriptedPeer> mine =
                    peers.computeIfAbsent(
                        address, a -> java.util.Collections.synchronizedList(new ArrayList<>()));
                List<byte[]> after =
                    address.equals(relay) || upstreamTakesOurBlock ? List.of(fx.h6()) : List.of();
                ScriptedPeer p =
                    new ScriptedPeer(at3, List.of(fx.h4(), fx.h5()), h6Go, after, closes);
                mine.add(p);
                return p;
              },
              java.util.Set.of(relay));
      AtomicBoolean running = new AtomicBoolean(true);
      Thread follow =
          Thread.ofVirtual()
              .name("e53-own-relay-follow")
              .start(() -> follower.follow(List.of("upstream:3001", relay), running::get));
      try {
        awaitAnchorOnBlock5(follower);
        MultiPeerFollower.NetworkDeliveryStamp stamp = follower.lastNetworkDeliveryStamp();
        assertEquals(5L, stamp.tipBlockNo());
        assertTrue(fx.db().addBlock(toBlock(fx.h6()))); // our own forge
        h6Go.countDown();
        int expectAt6 = upstreamTakesOurBlock ? 2 : 1;
        long deadline = System.currentTimeMillis() + 20_000;
        List<ForgeSyncGate.PeerChain> chains = List.of();
        while (System.currentTimeMillis() < deadline) {
          chains = follower.peerChains(Long.MIN_VALUE);
          if (chains.stream().filter(c -> c.tip().view().blockNo() == 6).count() == expectAt6) {
            break;
          }
          Thread.sleep(50);
        }
        assertEquals(
            expectAt6,
            chains.stream().filter(c -> c.tip().view().blockNo() == 6).count(),
            "fixture: the fragments show h6 where expected: " + chains);
        assertEquals(
            1,
            chains.stream().filter(ForgeSyncGate.PeerChain::ownRelay).count(),
            "the follower marks exactly the configured relay as ours");
        ForgeSyncGate.ForkEvidence ev = follower.forkEvidenceSince(stamp);
        assertEquals(
            upstreamTakesOurBlock
                ? ForgeSyncGate.DroughtEvidence.PEERS_HOLD_OUR_BLOCKS
                : ForgeSyncGate.DroughtEvidence.PEERS_FROZEN,
            ev.kind(),
            upstreamTakesOurBlock
                ? "a non-relay peer holding our block is the natural gap"
                : "our relay echoing our chain must not mask a frozen upstream");
      } finally {
        stop(follow, running, peers, fx.db());
      }
    }
  }
}
