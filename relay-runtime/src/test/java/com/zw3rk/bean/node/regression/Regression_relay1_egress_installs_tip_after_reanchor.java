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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.follow.FollowBlock;
import com.zw3rk.bean.node.follow.FollowPolicy;
import com.zw3rk.bean.node.follow.N2nFollowEngine;
import com.zw3rk.bean.node.relay.RelayChainFixtures;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import com.zw3rk.bean.node.relay.WindowedChainReader;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (review RELAY-1 — egress re-anchor serves an EMPTY window and strands parked
 * downstream peers). When the resolved resume sits more than {@code EGRESS_REANCHOR_DEPTH} below
 * the producer tip, the egress ({@link FollowPolicy#egress}) re-anchors to the producer's leading
 * tip. The old path did {@code rollbackTo(ORIGIN)} + {@code findIntersect(tip)} and installed
 * NOTHING — the window sat empty ({@code tip()=ORIGIN}, {@code holdsGenesis()=false}, {@code
 * findIntersect}=empty) until the producer's NEXT roll-forward: {@code carriesOurChain=false} for
 * the whole gap (minutes on sparse leios), every parked downstream peer stranded, and siblings
 * collapsing their windows too (the fleet-wide {@code relayTipSlot=-1}).
 *
 * <p>The fix BlockFetches the producer tip and installs it as the new anchor BEFORE serving, so the
 * window carries the chain immediately. These cases drive the real {@link N2nFollowEngine#run}
 * against a real {@link RelayServer} producer (no mocks).
 */
final class Regression_relay1_egress_installs_tip_after_reanchor {

  private static final long MAGIC = 2L; // Preview
  private static final int EGRESS_WINDOW = 32;

  private static FollowBlock stored(Blk b) {
    return new FollowBlock(
        b.blockNo(), b.slot(), b.headerHash(), b.prevHash(), b.ns8Header(), b.body());
  }

  private static WindowedChainReader windowOf(List<Blk> chain, int maxHeaders) {
    WindowedChainReader w = new WindowedChainReader(maxHeaders, maxHeaders);
    for (Blk b : chain) {
      assertTrue(w.addBlock(stored(b)), "seed fixture block " + b.blockNo());
    }
    return w;
  }

  private static void await(BooleanSupplier cond, long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + " ms");
      }
      Thread.sleep(20);
    }
  }

  private static Thread followEgressInBackground(
      int producerPort, WindowedChainReader window, BooleanSupplier running) {
    return Thread.ofVirtual()
        .name("test-egress-follow")
        .start(
            () -> {
              while (running.getAsBoolean()) {
                try (Mux mux = Mux.connectTcp("localhost", producerPort, 5_000)) {
                  if (!(HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC)
                      instanceof HandshakeResult.Accepted)) {
                    return;
                  }
                  N2nFollowEngine.run(
                      new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC)),
                      new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH)),
                      window,
                      FollowPolicy.egress(),
                      running);
                } catch (RuntimeException reconnect) {
                  // producer closed / running went false — the loop re-checks `running`
                }
              }
            });
  }

  // ---- (a) a deep re-anchor installs the producer tip block BEFORE serving --------------------

  @Test
  @Timeout(60)
  void aDeepReanchorInstallsTheProducerTipBlockBeforeAnyFurtherForge() throws Exception {
    // A from-genesis producer at tip 100 — far above the egress window (gap 100 > maxHeaders 32).
    List<Blk> producerChain = RelayChainFixtures.chain(101); // 0..100
    WindowedChainReader producer = windowOf(producerChain, 10_000);
    assertTrue(producer.holdsGenesis(), "the producer serves from genesis (ORIGIN accepted)");
    assertEquals(100, producer.tip().blockNo());
    Blk producerTip = producerChain.get(100);

    WindowedChainReader egress = new WindowedChainReader(EGRESS_WINDOW, EGRESS_WINDOW);
    AtomicBoolean running = new AtomicBoolean(true);
    Thread follow = null;
    try (RelayServer up = new RelayServer(0, MAGIC, producer)) {
      up.start();
      follow = followEgressInBackground(up.port(), egress, running::get);

      // GATE: with NO further forge, the egress must carry the producer's tip block — the re-anchor
      // installs it. Before the fix the window stayed empty (tip()=ORIGIN) until the producer's
      // next
      // roll-forward, so this await timed out.
      await(() -> egress.tip().blockNo() == 100, 30_000);

      assertEquals(100, egress.tip().blockNo(), "the egress carries the producer's leading tip");
      assertEquals(
          1, egress.headerCount(), "exactly the installed tip block (not a genesis re-sync)");
      assertFalse(egress.tip().point().isOrigin(), "tip() != ORIGIN before serving (carries=true)");
      assertTrue(
          egress.findIntersect(List.of(producerTip.point())).isPresent(),
          "a downstream peer can intersect the served tip immediately");
      assertArrayEquals(
          producerTip.body(),
          egress.block(producerTip.point()).orElseThrow(),
          "the installed tip carries its byte-exact body (BlockFetched, not header-only)");
      assertTrue(
          egress.findIntersect(List.of(producerChain.get(0).point())).isEmpty(),
          "block 0 was never pulled — no genesis re-sync");

      // And the installed tip is a valid anchor: the producer forging past it rolls forward onto
      // it.
      List<Blk> more = RelayChainFixtures.chainFrom(101, 2, producerTip.headerHash(), 2_000);
      assertTrue(producer.addBlock(stored(more.get(0))), "forge 101");
      assertTrue(producer.addBlock(stored(more.get(1))), "forge 102");
      await(() -> egress.tip().blockNo() >= 102, 30_000);
      assertEquals(102, egress.tip().blockNo(), "forward roll links onto the installed tip");
      assertEquals(3, egress.headerCount(), "installed tip {100} + rolled {101,102}");
    } finally {
      running.set(false);
      if (follow != null) {
        follow.interrupt();
        follow.join(3_000);
      }
    }
  }

  // ---- (b) a near-tip resume keeps the tail — the guard is inert, NOT a full wipe --------------

  @Test
  @Timeout(60)
  void aNearTipResumeKeepsTheServedTailWithoutAWipe() throws Exception {
    List<Blk> producerChain = RelayChainFixtures.chain(102); // 0..101 (101 forged later)
    WindowedChainReader producer = windowOf(producerChain.subList(0, 101), 10_000); // tip 100

    // The egress already holds [80..100] (21 headers, within EGRESS_REANCHOR_DEPTH of the tip 100):
    // a bounded rollback suffices, so the guard must be inert and the tail must NOT be wiped nor
    // the
    // tip re-materialised.
    WindowedChainReader egress = windowOf(producerChain.subList(80, 101), EGRESS_WINDOW);
    assertEquals(100, egress.tip().blockNo());
    assertEquals(21, egress.headerCount());
    Blk retainedTail = producerChain.get(85);

    AtomicBoolean running = new AtomicBoolean(true);
    Thread follow = null;
    try (RelayServer up = new RelayServer(0, MAGIC, producer)) {
      up.start();
      follow = followEgressInBackground(up.port(), egress, running::get);

      await(() -> up.activeConnections() >= 1, 10_000);
      Thread.sleep(500);

      // GATE: no full wipe — the retained tail below the tip survives (does NOT full-wipe when a
      // bounded rollback suffices).
      assertEquals(21, egress.headerCount(), "a near-tip window is not wiped / re-anchored");
      assertTrue(
          egress.findIntersect(List.of(retainedTail.point())).isPresent(),
          "the served tail below the tip is preserved (guard inert)");

      // A forward extend still links normally onto the retained tail.
      assertTrue(producer.addBlock(stored(producerChain.get(101))), "forge 101");
      await(() -> egress.tip().blockNo() >= 101, 30_000);
      assertEquals(22, egress.headerCount(), "the retained tail is kept, just extended");
      assertTrue(
          egress.findIntersect(List.of(retainedTail.point())).isPresent(),
          "the tail is still served after the forward extend");
    } finally {
      running.set(false);
      if (follow != null) {
        follow.interrupt();
        follow.join(3_000);
      }
    }
  }

  // ---- (c) a TRANSIENT tip fetch is retried, not conceded to an ORIGIN wipe -------------------

  @Test
  @Timeout(60)
  void aTransientTipFetchFailureRetriesThenInstallsWithoutAWipe() throws Exception {
    // The same deep-reanchor setup as (a), but the PRODUCER transiently withholds the tip body for
    // the first BLOCK_FETCH_ATTEMPTS-1 fetches, then serves it — a real short/empty BlockFetch blip
    // (BlockFetchServer preflights each range body via ChainReader.peekBlock; an empty peek for the
    // tip makes the whole range come back MsgNoBlocks, exactly what fetchTipBlock treats as a
    // failed
    // attempt). RELAY-1's retry must ride the blip out and STILL install the tip. Before the fix a
    // single-attempt fetch gave up on the FIRST blip and rolled the window to ORIGIN — a spurious
    // full-window wipe, the very class RELAY-1 exists to prevent — so this await timed out (RED).
    List<Blk> producerChain = RelayChainFixtures.chain(101); // 0..100
    WindowedChainReader producer = windowOf(producerChain, 10_000);
    Blk producerTip = producerChain.get(100);

    // Fail the tip peek for the first N-1 of the N retry attempts; the last attempt serves it.
    TransientTipPeekReader flaky =
        new TransientTipPeekReader(
            producer, producerTip.point(), N2nFollowEngine.BLOCK_FETCH_ATTEMPTS - 1);

    WindowedChainReader egress = new WindowedChainReader(EGRESS_WINDOW, EGRESS_WINDOW);
    AtomicBoolean running = new AtomicBoolean(true);
    Thread follow = null;
    try (RelayServer up = new RelayServer(0, MAGIC, producer, null, (base, peer) -> flaky)) {
      up.start();
      follow = followEgressInBackground(up.port(), egress, running::get);

      // The retry rides out the transient blips and installs the tip — WITHOUT the ORIGIN wipe a
      // single-attempt fetch would take on the first blip (which would strand this await forever).
      await(() -> egress.tip().blockNo() == 100, 30_000);

      assertTrue(
          flaky.tipPeekAttempts() >= N2nFollowEngine.BLOCK_FETCH_ATTEMPTS,
          "the tip fetch was retried across all attempts, not abandoned on the first blip");
      assertEquals(100, egress.tip().blockNo(), "the egress carries the producer's leading tip");
      assertEquals(1, egress.headerCount(), "exactly the installed tip block (no genesis re-sync)");
      assertFalse(egress.tip().point().isOrigin(), "tip() != ORIGIN — the window is never wiped");
      assertArrayEquals(
          producerTip.body(),
          egress.block(producerTip.point()).orElseThrow(),
          "the installed tip carries its byte-exact body (BlockFetched on the retry)");
      assertTrue(
          egress.findIntersect(List.of(producerChain.get(0).point())).isEmpty(),
          "block 0 was never pulled — the transient blip caused no genesis re-sync");
    } finally {
      running.set(false);
      if (follow != null) {
        follow.interrupt();
        follow.join(3_000);
      }
    }
  }

  // ---- (d) an unfetchable tip still falls back to ORIGIN, then recovers on the next forge -------

  @Test
  @Timeout(60)
  void anUnfetchableTipExhaustsRetriesFallsBackToOriginThenRecovers() throws Exception {
    // The producer NEVER serves the tip body: every retry attempt fails, so the reanchor must
    // exhaust BLOCK_FETCH_ATTEMPTS and fall back to the ORIGIN wipe — the deliberately-preserved
    // last resort (a genuinely-unfetchable tip must never be served as a stale/partial tail) — and
    // then RECOVER when the producer forges forward (an empty window adopts the next block).
    List<Blk> producerChain = RelayChainFixtures.chain(101); // 0..100
    WindowedChainReader producer = windowOf(producerChain, 10_000);
    Blk producerTip = producerChain.get(100);

    TransientTipPeekReader neverServesTip =
        new TransientTipPeekReader(producer, producerTip.point(), Integer.MAX_VALUE);

    WindowedChainReader egress = new WindowedChainReader(EGRESS_WINDOW, EGRESS_WINDOW);
    AtomicBoolean running = new AtomicBoolean(true);
    Thread follow = null;
    try (RelayServer up =
        new RelayServer(0, MAGIC, producer, null, (base, peer) -> neverServesTip)) {
      up.start();
      follow = followEgressInBackground(up.port(), egress, running::get);

      // The retry runs every attempt (proving the loop ran, not a single give-up)...
      await(() -> neverServesTip.tipPeekAttempts() >= N2nFollowEngine.BLOCK_FETCH_ATTEMPTS, 15_000);
      // ...then concedes the ORIGIN fallback: the tip is never installed (no stale/partial serve).
      assertEquals(0, egress.headerCount(), "an unfetchable tip exhausts retries then falls back");
      assertTrue(egress.tip().point().isOrigin(), "the window is empty after the ORIGIN fallback");

      // Recovery: the producer forges past the tip; the empty egress adopts it and carries again —
      // the fallback is a recoverable last resort, not a wedge.
      List<Blk> more = RelayChainFixtures.chainFrom(101, 1, producerTip.headerHash(), 2_000);
      assertTrue(producer.addBlock(stored(more.get(0))), "forge 101");
      await(() -> egress.tip().blockNo() == 101, 30_000);
      assertEquals(101, egress.tip().blockNo(), "the fallback recovers on the next roll-forward");
    } finally {
      running.set(false);
      if (follow != null) {
        follow.interrupt();
        follow.join(3_000);
      }
    }
  }

  /**
   * A forwarding {@link ChainReader} that WITHHOLDS the tip block from a BlockFetch preflight for
   * its first {@code failCount} attempts, then serves it — a faithful TRANSIENT tip-fetch blip on
   * the PRODUCER side. {@link com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer}
   * preflights every range body via {@link ChainReader#peekBlock} before serving it; returning
   * empty for the tip makes the whole {@code fetchRange(tip, tip)} come back {@code MsgNoBlocks},
   * exactly the short/empty reply {@code N2nFollowEngine.fetchTipBlock} treats as a failed attempt.
   * Every other method forwards to the real producer window, so the served chain stays
   * byte-faithful apart from the injected blip — the narrowest seam that drives the real {@code
   * run} → {@code installReanchorTip} retry.
   */
  private static final class TransientTipPeekReader implements ChainReader {
    private final ChainReader base;
    private final Point tip;
    private final int failCount;
    private final AtomicInteger tipPeeks = new AtomicInteger();

    TransientTipPeekReader(ChainReader base, Point tip, int failCount) {
      this.base = base;
      this.tip = tip;
      this.failCount = failCount;
    }

    /** How many times the tip body was preflight-peeked — one per fetch attempt. */
    int tipPeekAttempts() {
      return tipPeeks.get();
    }

    @Override
    public Optional<byte[]> peekBlock(Point point) {
      if (point.equals(tip) && tipPeeks.incrementAndGet() <= failCount) {
        return Optional.empty(); // transient: the producer momentarily cannot serve the tip body
      }
      return base.peekBlock(point);
    }

    // Everything else forwards verbatim to the real producer window, so the served chain
    // (intersect,
    // headers, await-at-tip, non-tip bodies) behaves exactly as production apart from the tip blip.
    @Override
    public Tip tip() {
      return base.tip();
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return base.findIntersect(points);
    }

    @Override
    public Optional<ChainReader.ServedHeader> nextHeader(Point cursor) {
      return base.nextHeader(cursor);
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return base.block(point);
    }

    @Override
    public Optional<Point> rollbackPoint(Point cursor) {
      return base.rollbackPoint(cursor);
    }

    @Override
    public boolean servesCursor(Point cursor) {
      return base.servesCursor(cursor);
    }

    @Override
    public void onUnserveableCursor(Point cursor) {
      base.onUnserveableCursor(cursor);
    }

    @Override
    public void onServedForward(Point point) {
      base.onServedForward(point);
    }

    @Override
    public void onRequestNext() {
      base.onRequestNext();
    }

    @Override
    public void onAwaitTip() {
      base.onAwaitTip();
    }

    @Override
    public void onTipAvailable() {
      base.onTipAvailable();
    }

    @Override
    public Optional<ChainReader.ServedHeader> awaitNextHeader(Point cursor, Duration timeout) {
      return base.awaitNextHeader(cursor, timeout);
    }

    @Override
    public List<byte[]> blockRange(Point from, Point to) {
      return base.blockRange(from, to);
    }
  }
}
