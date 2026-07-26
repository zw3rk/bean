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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The live-production regression for the SWARM-enabled relay following a NON-ARCHIVAL
 * (snapshot/pruned) producer over the #33 backfill — the gap left by the existing tests.
 *
 * <p>{@link MultiNetworkRelayIsolationTest} (MN4) runs the full relay end-to-end but only against
 * <b>genesis-rooted</b> producers (so the relay hits the genesis-intersect path, never the #33
 * non-archival backfill); {@code Regression_33} exercises the non-archival backfill but only
 * through a bare {@link RelayFollower#follow} into a window — <b>not</b> through a swarm-enabled
 * {@link RelayService} with #32's hot-window swarm follow active. This test closes that gap: it
 * mirrors the live relay config (preview magic 2, topology-(i) producer dial-in, SWARM ENABLED via
 * an injected {@link SwarmPeers}) and proves the served window backfills from a non-archival
 * producer.
 *
 * <p><b>Two cases:</b>
 *
 * <ul>
 *   <li>{@link #swarmEnabledRelayBackfillsItsWindowFromANonArchivalProducerDialIn()} — the live
 *       ingress scenario in isolation (the swarm is on but its discovery resolves to no peers, as
 *       on a freshly-started ingress machine): the window MUST backfill to the producer's recent
 *       chain and a downstream peer MUST be able to sync it. If this passes, #32/MN3 do <b>not</b>
 *       break the ingress backfill — the live {@code relayTipSlot=-1} was anycast noise, not a
 *       broken backfill.
 *   <li>{@link #swarmFollowingAnEmptySiblingMustNotWipeTheBackfilledSharedWindow()} — the genuine
 *       multi-machine interaction: when the swarm follows a sibling whose window is not yet filled
 *       (a freshly-deployed machine), it must NOT wipe the chain the ingress already backfilled
 *       into the shared window. The swarm follow's {@code IntersectNotFound → rollbackTo(ORIGIN)}
 *       re-anchor (correct for a SOLE-upstream ingress follow) is destructive for a swarm follower
 *       into a SHARED window.
 * </ul>
 */
final class NonArchivalBackfillSwarmIT {

  private static final long MAGIC = 2L; // Preview
  private static final long EXPIRES = 4_102_444_800L;

  // ---- producer-auth key material (mirrors RelayUpstreamListenerTest) ---------------------------

  private static byte[] seed(int b) {
    byte[] s = new byte[Ed25519.SECRET_KEY_SIZE];
    Arrays.fill(s, (byte) b);
    return s;
  }

  private final byte[] coldSecret = seed(0x11);
  private final byte[] coldVKey = Ed25519.derivePublicKey(coldSecret);
  private final byte[] authSecret = seed(0x22);
  private final RelayAuthCert cert =
      RelayAuthCert.issue(coldSecret, Ed25519.derivePublicKey(authSecret), 0, MAGIC, EXPIRES);

  private static void await(BooleanSupplier cond, long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + " ms");
      }
      Thread.sleep(20);
    }
  }

  /** A 32-byte non-empty prev_hash so the producer's first block is NOT a genesis successor. */
  private static byte[] nonGenesisPrev() {
    byte[] p = new byte[32];
    Arrays.fill(p, (byte) 0xAB);
    return p;
  }

  /**
   * A NON-genesis producer rooted at block 100 with {@code count} blocks and a small {@code k}, so
   * the older blocks settle into the immutable store (an immutable tip) and the most recent {@code
   * k} stay in the volatile fragment. {@code holdsGenesis()} is false — the #33 backfill applies.
   */
  private static ChainDb nonGenesisProducer(Path dir, int k, int count, List<Blk> outChain) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("up")), k);
    List<Blk> chain = RelayChainFixtures.chainFrom(100, count, nonGenesisPrev(), 5_000);
    RelayChainFixtures.seed(db, chain);
    db.awaitSettled(); // everything past k durable in the immutable store
    outChain.addAll(chain);
    return db;
  }

  /** One free TCP port (held open until allocated, then released — mirrors MN4's helper). */
  private static int freePort() throws Exception {
    try (ServerSocket s = new ServerSocket(0)) {
      return s.getLocalPort();
    }
  }

  /**
   * Dial the relay's upstream-listen port AS THE NON-ARCHIVAL PRODUCER: handshake, run the {@link
   * RelayAuth} responder, and serve {@code db} through the <b>backfill</b> reader ({@code
   * relayBackfill=true}) — exactly what {@code FullNodeMain.startRelayClients} serves over the
   * authenticated relay link. (The existing dial-and-serve helpers serve the STRICT reader, which
   * is why they only work for genesis-rooted producers.)
   */
  private static Mux dialAndServeBackfill(
      int port, byte[] authSecret, RelayAuthCert cert, ChainDb db) {
    Mux mux = Mux.connectTcp("localhost", port, 5_000, 0, RelayUpstreamListener.UPSTREAM_PROTOCOLS);
    assertInstanceOf(
        HandshakeResult.Accepted.class,
        HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC));
    Thread.ofVirtual()
        .start(
            () -> {
              try {
                RelayAuth.respond(
                    mux.responderChannel(MiniProtocolId.RELAY_UPSTREAM_AUTH),
                    authSecret,
                    cert,
                    MAGIC);
              } catch (RuntimeException ended) {
                // the relay closed on a failed auth — not expected on this positive path
              }
            });
    N2nResponders.start(mux, new ChainDbChainReader(db, /* relayBackfill= */ true), null);
    return mux;
  }

  // ---- case 1: the live ingress scenario (swarm on, no siblings) --------------------------------

  @Test
  @Timeout(60)
  void swarmEnabledRelayBackfillsItsWindowFromANonArchivalProducerDialIn(@TempDir Path dir)
      throws Exception {
    // A snapshot-style producer: blocks 100..105, k=2 ⇒ 100..103 settle (immutable tip 103),
    // 104/105 stay volatile; no genesis.
    List<Blk> chain = new ArrayList<>();
    ChainDb producerDb = nonGenesisProducer(dir, 2, 6, chain);
    assertFalse(producerDb.holdsGenesis(), "the producer is snapshot-based — no genesis");
    Blk tip = chain.get(chain.size() - 1); // block 105
    Blk immutableTip =
        chain.get(chain.size() - 1 - 2); // block 103 (the deepest the relay backfills)

    int upPort = freePort();
    // The LIVE relay config: topology-(i) producer dial-in + SWARM ENABLED. The injected discovery
    // resolves to no peers (the realistic cold start of the one ingress machine), so the swarm
    // machinery is fully active but has nothing to follow — isolating "does swarm-enabled break the
    // ingress backfill?".
    RelayService.Config cfg =
        new RelayService.Config(
            MAGIC,
            "", // no dial-out upstream (listen mode)
            0,
            0, // ephemeral public fan-out port
            1000,
            1000,
            0,
            100L,
            "mem",
            null,
            upPort, // topology (i): the producer dials in here
            HexFormat.of().formatHex(coldVKey),
            true, // SWARM ON — the live config
            null,
            null);
    SwarmPeers swarm = new SwarmPeers("relay-app.internal", Set.of(), name -> List.of());

    try (RelayService relay = new RelayService(cfg, swarm)) {
      relay.start();
      assertTrue(relay.swarmPeers().isPresent(), "the relay is swarm-enabled (the live config)");

      Mux producer = dialAndServeBackfill(relay.upstreamListenPort(), authSecret, cert, producerDb);

      // The backfill must fill the served window with the recent chain WITHOUT a new block being
      // produced — exactly the #33 property, now through the full swarm-enabled RelayService.
      await(() -> tip.point().equals(relay.window().tip().point()), 30_000);
      WindowedChainReader window = relay.window();
      assertTrue(window.headerCount() > 0, "the swarm-enabled relay backfilled its window");
      assertEquals(tip.blockNo(), window.tip().blockNo(), "window tip == producer tip");
      assertFalse(window.holdsGenesis(), "a non-archival mirror holds no genesis");

      // A downstream peer can sync the backfilled chain from the relay's PUBLIC fan-out port — and
      // re-fetch a recent BODY (proving the ingress MAX_VALUE hot-window path carried full bodies).
      assertDownstreamServesBackfilledChain(relay.listenPort(), tip, immutableTip);

      producer.close();
    }
    producerDb.close();
  }

  /**
   * A downstream peer chain-syncs from the relay's public fan-out port: the served window is
   * non-archival (refuses origin per ADR-0020), intersects at a concrete recent point, and serves
   * the tip block's BODY verbatim (held from the ingress full-body backfill).
   */
  private static void assertDownstreamServesBackfilledChain(int port, Blk tip, Blk immutableTip) {
    Mux peer = Mux.connectTcp("localhost", port, 5_000);
    try {
      assertInstanceOf(
          HandshakeResult.Accepted.class,
          HandshakeClient.negotiate(peer.channel(MiniProtocolId.HANDSHAKE), MAGIC));
      ChainSyncClient chainSync = new ChainSyncClient(peer.channel(MiniProtocolId.CHAIN_SYNC));
      // ADR-0020 preserved on the served window: an origin-only sync is refused (no genesis).
      assertInstanceOf(
          ChainSyncMessage.IntersectNotFound.class,
          chainSync.findIntersect(List.of(Point.ORIGIN)),
          "a non-archival relay refuses an origin-only sync (ADR-0020)");
      // The recent chain IS backfilled: the deepest settled point and the volatile tip both
      // intersect.
      assertInstanceOf(
          ChainSyncMessage.IntersectFound.class,
          chainSync.findIntersect(List.of(immutableTip.point())),
          "the settled immutable tip was backfilled and is served");
      assertInstanceOf(
          ChainSyncMessage.IntersectFound.class,
          chainSync.findIntersect(List.of(tip.point())),
          "the volatile tip is served");
      // And the tip BODY is held + re-served byte-for-byte (the relay never pulls it on demand —
      // the ingress backfill fetched every recent body in full).
      BlockFetchClient blockFetch = new BlockFetchClient(peer.channel(MiniProtocolId.BLOCK_FETCH));
      List<byte[]> blocks = blockFetch.fetchRange(tip.point(), tip.point());
      assertEquals(1, blocks.size(), "the relay served exactly the tip block");
      assertArrayEquals(
          tip.body(),
          RelayFollower.unwrap(blocks.get(0)),
          "the relay re-serves the tip body verbatim");
    } finally {
      peer.close();
    }
  }

  // ---- case 2: the multi-machine swarm interaction (deterministic contract) ---------------------

  /** A non-archival recent chain (blocks 100..105, no genesis) freshly seeded into a window. */
  private static WindowedChainReader backfilledWindow() {
    WindowedChainReader w = new WindowedChainReader(1000, 1000);
    for (Blk b : RelayChainFixtures.chainFrom(100, 6, nonGenesisPrev(), 5_000)) {
      assertTrue(w.addBlock(b.followBlock()), "seed the backfilled window");
    }
    assertEquals(6, w.headerCount());
    assertEquals(105, w.tip().blockNo());
    return w;
  }

  /**
   * One swarm-style follow pass against {@code siblingPort} into {@code window}: dial, handshake,
   * and run {@link RelayFollower#syncInto} with the given {@code sharedWindow} policy. Against an
   * EMPTY sibling (which answers our resume {@code findIntersect} with {@code IntersectNotFound})
   * this returns promptly, so the pass is deterministic — no timers.
   */
  private static void followOnce(
      int siblingPort, WindowedChainReader window, boolean sharedWindow) {
    try (Mux mux = Mux.connectTcp("localhost", siblingPort, 5_000)) {
      assertInstanceOf(
          HandshakeResult.Accepted.class,
          HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC));
      RelayFollower.syncInto(
          new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC)),
          new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH)),
          window,
          () -> true,
          RelaySwarm.HOT_WINDOW_BLOCKS,
          sharedWindow);
    }
  }

  @Test
  @Timeout(60)
  void swarmFollowOfAnEmptySiblingMustNotWipeTheBackfilledSharedWindow() throws Exception {
    // A freshly-deployed SIBLING machine whose own window is still EMPTY (it has not backfilled
    // from the producer yet). It serves an empty, ADR-0020-strict window — so it answers a resume
    // findIntersect (against a backfilled window's recent points) with IntersectNotFound.
    WindowedChainReader emptySibling = new WindowedChainReader(1000, 1000);
    try (RelayServer sibling = new RelayServer(0, MAGIC, emptySibling)) {
      sibling.start();

      // The SOLE-UPSTREAM ingress policy (sharedWindow=false) re-anchors on IntersectNotFound —
      // which CLEARS a window the sibling shares no point with. Shown on a throwaway window so the
      // hazard is explicit (this is correct for the ingress, where the window has one writer).
      WindowedChainReader soleUpstream = backfilledWindow();
      followOnce(sibling.port(), soleUpstream, /* sharedWindow= */ false);
      assertEquals(
          0,
          soleUpstream.headerCount(),
          "the sole-upstream re-anchor clears the window on IntersectNotFound (by design)");

      // The SWARM policy (sharedWindow=true) MUST PRESERVE the backfilled shared window: an
      // empty/behind sibling is not a reason to wipe what the ingress (another writer) already
      // filled. Before the fix this path took the same destructive re-anchor (headerCount → 0).
      WindowedChainReader shared = backfilledWindow();
      followOnce(sibling.port(), shared, /* sharedWindow= */ true);
      assertEquals(
          6,
          shared.headerCount(),
          "swarm follow of an empty sibling must not wipe the backfilled shared window");
      assertEquals(105, shared.tip().blockNo(), "the backfilled tip is intact");
    }
  }

  // ---- case 3: the real RelaySwarm wiring preserves the shared window
  // ----------------------------

  /**
   * Counts {@code findIntersect} calls so a test can deterministically gate on swarm engagement.
   */
  private static final class CountingReader
      implements com.zw3rk.bean.network.protocols.ChainReader {
    private final WindowedChainReader delegate;
    private final java.util.concurrent.atomic.AtomicInteger intersects =
        new java.util.concurrent.atomic.AtomicInteger();

    CountingReader(WindowedChainReader delegate) {
      this.delegate = delegate;
    }

    int intersectCalls() {
      return intersects.get();
    }

    @Override
    public com.zw3rk.bean.network.protocols.Tip tip() {
      return delegate.tip();
    }

    @Override
    public java.util.Optional<Point> findIntersect(List<Point> points) {
      intersects.incrementAndGet();
      return delegate.findIntersect(points);
    }

    @Override
    public java.util.Optional<ServedHeader> nextHeader(Point cursor) {
      return delegate.nextHeader(cursor);
    }

    @Override
    public java.util.Optional<byte[]> block(Point point) {
      return delegate.block(point);
    }

    @Override
    public java.util.Optional<Point> rollbackPoint(Point cursor) {
      return delegate.rollbackPoint(cursor);
    }

    @Override
    public java.util.Optional<ServedHeader> awaitNextHeader(Point cursor, java.time.Duration t) {
      return delegate.awaitNextHeader(cursor, t);
    }
  }

  @Test
  @Timeout(60)
  void theRealRelaySwarmPreservesABackfilledSharedWindowWhenFollowingAnEmptySibling()
      throws Exception {
    WindowedChainReader shared = backfilledWindow(); // the ingress already backfilled this

    // An empty sibling, wrapped so we can deterministically observe the swarm engaging it (the
    // counter only increases, unlike the transient activeConnections()).
    CountingReader emptySibling = new CountingReader(new WindowedChainReader(1000, 1000));
    AtomicBoolean running = new AtomicBoolean(true);
    try (RelayServer sibling = new RelayServer(0, MAGIC, emptySibling)) {
      sibling.start();

      // The REAL swarm follow (#58 W8 / #32): discover the empty sibling and follow it INTO the
      // shared window — exactly RelaySwarm's wiring, pointed at the sibling's fan-out port.
      SwarmPeers peers =
          new SwarmPeers("relay-app.internal", Set.of(), name -> List.of("localhost"));
      RelaySwarm swarm = new RelaySwarm(peers, sibling.port(), MAGIC, shared, running::get);
      swarm.start();

      // Gate on the swarm actually having queried the sibling (≥1 findIntersect), not on a
      // transient connection. Then assert the shared window the ingress backfilled is intact.
      await(() -> emptySibling.intersectCalls() >= 1, 30_000);
      assertEquals(
          6, shared.headerCount(), "the live RelaySwarm wiring wiped the backfilled shared window");
      assertEquals(105, shared.tip().blockNo(), "the backfilled tip is intact");

      running.set(false);
      swarm.close();
    }
  }

  // ---- case 4: fix S — an ahead, NON-OVERLAPPING sibling is re-anchored to, never wiped ---------

  @Test
  @Timeout(60)
  void swarmFollowOfAnAheadNonOverlappingSiblingReanchorsWithoutWiping() throws Exception {
    // Fix S (swarm re-anchor-to-leading-tip) supersedes the pure extend-only SKIP for the specific
    // case of a STRICTLY-HIGHER sibling: a follower whose window is BELOW an ahead sibling shares
    // no
    // resume point with it and would freeze at a stale tip forever. Instead of skipping, the swarm
    // follow now re-anchors FORWARD at the sibling's tip and rolls forward, KEEPING its tail — it
    // never rollbackTo(ORIGIN)-wipes the producer-filled chain, so the window is never emptied and
    // the #33 relayTipSlot=-1 cascade cannot re-open (the reason the earlier UNBOUNDED catch-up was
    // reverted). This asserts THAT anti-cascade invariant still holds: against a STATIC ahead
    // sibling (which never rolls a block forward past its tip) the re-anchor parks and the shared
    // window is left byte-for-byte intact — headerCount stays 6, tip stays 105, never wiped to 0.
    WindowedChainReader follower = backfilledWindow(); // [100..105], tip 105 (producer-filled)
    WindowedChainReader aheadSibling = new WindowedChainReader(1000, 1000);
    for (Blk b : RelayChainFixtures.chainFrom(200, 6, nonGenesisPrev(), 9_000)) {
      assertTrue(aheadSibling.addBlock(b.followBlock()), "seed the ahead, non-overlapping sibling");
    }
    assertEquals(
        205,
        aheadSibling.tip().blockNo(),
        "the sibling is AHEAD (tip 205 > our 105), no shared point");

    AtomicBoolean running = new AtomicBoolean(true);
    Thread followThread = null;
    try (RelayServer sibling = new RelayServer(0, MAGIC, aheadSibling)) {
      sibling.start();
      // Fix S re-anchors at the leading tip and then PARKS following it live (unlike the pure SKIP,
      // which returned promptly), so drive it on a background thread and tear it down by closing
      // the
      // sibling. A static sibling never rolls a forward block, so nothing is ever anchored.
      followThread =
          Thread.ofVirtual()
              .name("test-swarm-reanchor-follow")
              .start(
                  () -> {
                    try {
                      followOnce(sibling.port(), follower, /* sharedWindow= */ true);
                    } catch (RuntimeException tornDown) {
                      // the sibling closed at end of test — expected teardown
                    }
                  });

      await(() -> sibling.activeConnections() >= 1, 10_000);
      Thread.sleep(500); // let it find no intersection, re-anchor at the leading tip, and park
      assertEquals(
          6,
          follower.headerCount(),
          "re-anchoring at the ahead sibling did NOT wipe the producer-filled shared window");
      assertEquals(
          105, follower.tip().blockNo(), "the producer tip is intact (nothing rolled fwd)");
    } finally {
      running.set(false);
      if (followThread != null) {
        followThread.interrupt();
        followThread.join(3_000);
      }
    }
  }
}
