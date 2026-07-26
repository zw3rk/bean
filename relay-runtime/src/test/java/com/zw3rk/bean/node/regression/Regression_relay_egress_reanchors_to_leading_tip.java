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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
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
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (leios relay egress win-rate lever): the producer-dial-in relay egress ({@code :400x},
 * {@link FollowPolicy#egress}) must RE-ANCHOR to bean's <b>leading tip</b> on every (re)connect —
 * never restart from near-genesis.
 *
 * <p><b>The wedge (RCA 2026-07-05, {@code :4003}).</b> bean forges valid current-tip canonical
 * blocks that never diffuse: its sole egress is the fly producer-dial-in relay, which pulled bean's
 * chain only to slot ~1.3M while bean forged at ~3.19M. The relay follows a <b>from-genesis</b>
 * leios producer whose relay-backfill reader accepts an ORIGIN intersect and serves from block 0.
 * On a reconnect with an empty / far-behind window the plain resume followed forward <em>from
 * genesis</em> — millions of blocks a non-archival {@code maxHeaders}-deep window can never hold —
 * so under the frequent {@code :4003} reconnect churn the egress never reached the tip and every
 * forged block orphaned ({@code relay_n_pulls=0}).
 *
 * <p><b>The fix ({@link FollowPolicy#egress}).</b> When the resolved intersection sits more than a
 * window-depth ({@code sink.maxHeaders()}) below the producer's advertised tip, the engine clears
 * and re-anchors at the leading tip, then follows forward — so the egress tracks bean's forge tip
 * within a window-depth. In steady state (window within a window-depth of the tip) the guard is
 * inert, so a normal small-reorg forward catch-up is unchanged.
 *
 * <p>These cases drive the real production {@link N2nFollowEngine#run} pipeline under the egress
 * policy against a {@link RelayServer} standing in for the from-genesis producer — no mocks.
 */
final class Regression_relay_egress_reanchors_to_leading_tip {

  private static final long MAGIC = 2L; // Preview

  /**
   * A tight egress window so a far-ahead producer trips the bounded-tip guard (gap > maxHeaders).
   */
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

  /**
   * An EGRESS follow pass ({@link FollowPolicy#egress}) against {@code producerPort} into {@code
   * window}, on a background virtual thread, reconnecting until {@code running} goes false or the
   * producer closes. Swallows the disconnect so teardown is quiet.
   */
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

  // ---- (a) an EMPTY window re-anchors at the leading tip, NOT genesis --------------------------

  @Test
  @Timeout(60)
  void anEmptyEgressWindowReanchorsAtTheLeadingTipNotGenesis() throws Exception {
    // A from-genesis producer holding its whole chain [0..100] (block 0 present ⇒ it answers an
    // ORIGIN intersect and would serve from genesis), tip block 100 — far above the egress window.
    // Blocks 101,102 are pre-built (same linked chain) but forged only once the egress has parked.
    List<Blk> producerChain = RelayChainFixtures.chain(103); // 0..102
    WindowedChainReader producer = windowOf(producerChain.subList(0, 101), 10_000); // 0..100
    assertTrue(producer.holdsGenesis(), "the producer serves from genesis (ORIGIN accepted)");
    assertEquals(100, producer.tip().blockNo());

    WindowedChainReader egress = new WindowedChainReader(EGRESS_WINDOW, EGRESS_WINDOW);
    AtomicBoolean running = new AtomicBoolean(true);
    Thread follow = null;
    try (RelayServer up = new RelayServer(0, MAGIC, producer)) {
      up.start();
      follow = followEgressInBackground(up.port(), egress, running::get);

      // Let the egress dial, find no useful (near-tip) intersection, and re-anchor at the tip
      // (100).
      await(() -> up.activeConnections() >= 1, 10_000);
      Thread.sleep(500);

      // The producer forges past the point we re-anchored at.
      assertTrue(producer.addBlock(stored(producerChain.get(101))), "forge 101");
      assertTrue(producer.addBlock(stored(producerChain.get(102))), "forge 102");

      await(() -> egress.tip().blockNo() >= 102, 30_000);

      // GATE: the egress tracks the LEADING tip and holds ONLY the installed re-anchor tip {100}
      // plus the post-reanchor blocks {101,102} — it did NOT re-sync the deep history from genesis
      // (which would fill the whole 32-block window {71..102}). RELAY-1: the re-anchor now installs
      // the producer tip BLOCK immediately (so the window is never empty), so headerCount is 3
      // (tip + the two forged) rather than the pre-fix 2 (empty until the first forward).
      assertEquals(102, egress.tip().blockNo(), "the egress tracks bean's forge tip");
      assertEquals(
          3,
          egress.headerCount(),
          "installed tip + the recent forged blocks, not a genesis re-sync");
      assertFalse(egress.holdsGenesis(), "never re-synced from genesis");
      assertTrue(
          egress.findIntersect(List.of(producerChain.get(0).point())).isEmpty(),
          "block 0 was never pulled");
    } finally {
      running.set(false);
      if (follow != null) {
        follow.interrupt();
        follow.join(3_000);
      }
    }
  }

  // ---- (b) a STALE far-behind window jumps FORWARD to the tip, dropping the stale tail ----------

  @Test
  @Timeout(60)
  void aStaleFarBehindWindowJumpsForwardToTheLeadingTip() throws Exception {
    List<Blk> producerChain = RelayChainFixtures.chain(103); // 0..102
    WindowedChainReader producer = windowOf(producerChain.subList(0, 101), 10_000); // 0..100
    assertEquals(100, producer.tip().blockNo());

    // The egress is stuck on a stale, far-behind suffix [10..20] (shares resume points with the
    // producer, but its tip 20 is > maxHeaders below the producer's tip 100).
    WindowedChainReader egress = windowOf(producerChain.subList(10, 21), EGRESS_WINDOW);
    assertEquals(20, egress.tip().blockNo());
    Blk staleTailMid = producerChain.get(15);

    AtomicBoolean running = new AtomicBoolean(true);
    Thread follow = null;
    try (RelayServer up = new RelayServer(0, MAGIC, producer)) {
      up.start();
      follow = followEgressInBackground(up.port(), egress, running::get);

      await(() -> up.activeConnections() >= 1, 10_000);
      Thread.sleep(500);

      assertTrue(producer.addBlock(stored(producerChain.get(101))), "forge 101");
      assertTrue(producer.addBlock(stored(producerChain.get(102))), "forge 102");

      await(() -> egress.tip().blockNo() >= 102, 30_000);

      assertEquals(102, egress.tip().blockNo(), "the egress jumped forward to bean's tip");
      // RELAY-1: the re-anchor installs the producer tip block {100} up front, so headerCount is 3
      // (installed tip + the two forged) — the stale tail [10..20] is still dropped (not ground).
      assertEquals(
          3, egress.headerCount(), "dropped the stale tail; holds the installed tip + tip blocks");
      assertTrue(
          egress.findIntersect(List.of(staleTailMid.point())).isEmpty(),
          "the stale far-behind tail is dropped, not ground through forward");
    } finally {
      running.set(false);
      if (follow != null) {
        follow.interrupt();
        follow.join(3_000);
      }
    }
  }

  // ---- (c) a near-tip window forward-catches-up — the guard is INERT (no needless wipe) ---------

  @Test
  @Timeout(60)
  void aNearTipWindowForwardCatchesUpWithoutReanchorOrWipe() throws Exception {
    List<Blk> producerChain = RelayChainFixtures.chain(102); // 0..101
    WindowedChainReader producer = windowOf(producerChain.subList(0, 101), 10_000); // 0..100

    // The egress is already near the tip: it holds [80..100] (21 headers, within a window-depth of
    // the tip), so the bounded-tip guard must NOT fire — a normal forward catch-up, keeping the
    // tail.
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
      // The window must not have been wiped just for being under maxHeaders.
      assertEquals(21, egress.headerCount(), "a near-tip window is not re-anchored / wiped");

      assertTrue(producer.addBlock(stored(producerChain.get(101))), "forge 101");
      await(() -> egress.tip().blockNo() >= 101, 30_000);

      assertEquals(101, egress.tip().blockNo(), "forward catch-up extended the tip");
      assertEquals(22, egress.headerCount(), "the retained tail is kept (no wipe), just extended");
      assertTrue(
          egress.findIntersect(List.of(retainedTail.point())).isPresent(),
          "the near-tip tail below the new block is preserved (guard inert)");
    } finally {
      running.set(false);
      if (follow != null) {
        follow.interrupt();
        follow.join(3_000);
      }
    }
  }
}
