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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (#138 — leios relay egress 40%&rarr;90% win-rate residual): the producer-dial-in relay
 * egress ({@code :400x}, {@link FollowPolicy#egress}) must RE-ANCHOR to bean's <b>leading tip</b>
 * on <b>every</b> reconnect — <b>stably</b>, not just the first. It must never grind forward from a
 * deep resume point, <em>even when the window has drained/refilled between reconnects</em>.
 *
 * <p><b>The oscillation (RCA 2026-07-05, {@code :4003}).</b> The first egress-reanchor fix (commit
 * {@code 0236d0ee6}) reached bean's tip initially, but then OSCILLATED: the egress jumped to the
 * tip (slot ~3.19M) then, on a reconnect, re-pulled LOW again (~119k slots / a whole window-depth
 * behind), then re-anchored, repeatedly — so on some reconnects the egress re-synced from a deep
 * point and its forged blocks orphaned intermittently ({@code relay_n_pulls=0}), capping the win
 * rate at ~40%.
 *
 * <p><b>Why the guard was inert (the code gap).</b> On resume the engine follows forward from the
 * RESOLVED intersection {@code found.point()}. When a reorg / re-serve drops the egress's near-tip
 * checkpoints, that intersection falls back to a DEEP checkpoint far below the producer's
 * advertised tip, while the egress's own (still-high, not-yet-rolled-back) tip sits at the top. The
 * old guard measured {@code found.tip() - sink.tip()} against a whole window-depth, so a deep
 * resume under a high stale tip read as gap ~0 — AND a within-window resume can never be a full
 * window-depth below the tip — so the guard stayed inert for exactly the churny partial-window
 * re-pulls it was meant to catch. The fix measures the gap from the resume point's own chain depth
 * and re-anchors whenever it sits more than {@link N2nFollowEngine#EGRESS_REANCHOR_DEPTH} below the
 * producer tip.
 *
 * <p>These cases drive the real production {@link N2nFollowEngine#run} pipeline under the egress
 * policy against a {@link RelayServer} standing in for a from-genesis producer — no mocks.
 */
final class Regression_relay_egress_reanchor_stable {

  private static final long MAGIC = 2L; // Preview

  /**
   * A deep egress window — large enough to hold a deep STALE tail (the oscillation precondition).
   */
  private static final int DEEP_EGRESS_WINDOW = 256;

  /**
   * Blocks {@code 0..DIVERGE} are shared by every fork; {@code DIVERGE+1..} diverge per reconnect.
   */
  private static final int DIVERGE = 60;

  /**
   * The egress holds a deep stale window {@code [STALE_ANCHOR..TIP]} of its fork on each reconnect.
   */
  private static final int STALE_ANCHOR = 40;

  private static final int TIP = 120; // the shared tip block number of every fork's initial chain

  private static FollowBlock stored(Blk b) {
    return new FollowBlock(
        b.blockNo(), b.slot(), b.headerHash(), b.prevHash(), b.ns8Header(), b.body());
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
   * A from-genesis producer holding {@code chain[0..to]} in a large window (block 0 present ⇒ it
   * would answer an ORIGIN intersect and serve from genesis, exactly the {@code :4003} producer).
   */
  private static WindowedChainReader producerHolding(List<Blk> chain, int to) {
    WindowedChainReader w = new WindowedChainReader(10_000, 10_000);
    for (int n = 0; n <= to; n++) {
      assertTrue(w.addBlock(stored(chain.get(n))), "seed producer block " + n);
    }
    return w;
  }

  /**
   * Drain the egress window (rollback to origin — the "window drains between reconnects" step) then
   * refill it to a DEEP stale tail {@code [STALE_ANCHOR..TIP]} of {@code fork} — the state a
   * caught-up egress reaches by following forward, and the precondition for the deep-resume
   * oscillation.
   */
  private static void drainThenRefillDeep(WindowedChainReader egress, List<Blk> fork) {
    egress.rollbackTo(Point.ORIGIN);
    assertEquals(0, egress.headerCount(), "window drained between reconnects");
    for (int n = STALE_ANCHOR; n <= TIP; n++) {
      assertTrue(egress.addBlock(stored(fork.get(n))), "refill deep stale window block " + n);
    }
    assertEquals(TIP, egress.tip().blockNo());
  }

  /**
   * A fork that shares {@code base[0..DIVERGE]} then diverges from {@code DIVERGE+1} up to (and
   * past) {@code TIP} on distinct slots ({@code divergentFirstSlot}), so its post-{@code DIVERGE}
   * blocks mismatch {@code base}'s by hash. Extended two blocks past {@code TIP} so the producer
   * can forge beyond the point the egress re-anchors at (the re-anchored egress rolls forward onto
   * them).
   */
  private static List<Blk> forkDivergingAt(List<Blk> base, long divergentFirstSlot) {
    List<Blk> fork = new ArrayList<>(base.subList(0, DIVERGE + 1)); // [0..DIVERGE] shared
    List<Blk> divergent =
        RelayChainFixtures.chainFrom(
            DIVERGE + 1, (TIP + 2) - DIVERGE, base.get(DIVERGE).headerHash(), divergentFirstSlot);
    fork.addAll(divergent); // [DIVERGE+1 .. TIP+2] divergent
    return fork;
  }

  /**
   * An egress follow pass ({@link FollowPolicy#egress}) reconnecting until {@code running} clears.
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

  /**
   * One reconnect: the egress holds a deep stale window of {@code myFork}; the producer serves
   * {@code producerFork} (diverged within the window, {@code > EGRESS_REANCHOR_DEPTH} below the
   * tip). The egress must RE-ANCHOR to the producer's leading tip and hold ONLY the post-reanchor
   * blocks — it must NOT grind the deep divergent span forward (the oscillation).
   */
  private static void assertReanchorsToLeadingTip(
      WindowedChainReader egress, List<Blk> myFork, List<Blk> producerFork) throws Exception {
    drainThenRefillDeep(egress, myFork);
    WindowedChainReader producer =
        producerHolding(producerFork, TIP); // tip = block TIP on the fork
    assertTrue(producer.holdsGenesis(), "the producer serves from genesis (ORIGIN accepted)");

    AtomicBoolean running = new AtomicBoolean(true);
    Thread follow = null;
    try (RelayServer up = new RelayServer(0, MAGIC, producer)) {
      up.start();
      follow = followEgressInBackground(up.port(), egress, running::get);

      // Let the egress dial, resolve its (deep) intersection, and make the re-anchor decision.
      await(() -> up.activeConnections() >= 1, 10_000);
      Thread.sleep(500);

      // The producer forges two blocks past the tip the egress re-anchored at, so the re-anchored
      // egress rolls forward onto them (a re-anchor positions the cursor; it holds blocks only once
      // the producer extends past it — as in the single-reconnect regression).
      assertTrue(producer.addBlock(stored(producerFork.get(TIP + 1))), "forge " + (TIP + 1));
      assertTrue(producer.addBlock(stored(producerFork.get(TIP + 2))), "forge " + (TIP + 2));

      await(() -> egress.tip().blockNo() >= TIP + 2, 30_000);

      // GATE: the egress tracks the LEADING tip and holds ONLY the installed re-anchor tip plus the
      // two post-reanchor blocks — it did NOT grind the deep divergent span forward from the
      // resolved intersection. RELAY-1: the re-anchor now installs the producer tip BLOCK up front
      // (so the window is never empty), so headerCount is 3 (installed tip + the two forged) rather
      // than the pre-fix 2; the deep divergent span is still never ground-pulled.
      assertEquals(TIP + 2, egress.tip().blockNo(), "the egress tracks the producer's forge tip");
      assertEquals(
          3,
          egress.headerCount(),
          "re-anchored: holds the installed tip + the post-reanchor blocks");
      assertTrue(
          egress.findIntersect(List.of(producerFork.get(TIP - 40).point())).isEmpty(),
          "a deep divergent block was NEVER ground-pulled forward");
      assertTrue(
          egress.findIntersect(List.of(myFork.get(TIP).point())).isEmpty(),
          "the stale fork tail was dropped, not retained");
    } finally {
      running.set(false);
      if (follow != null) {
        follow.interrupt();
        follow.join(5_000);
      }
    }
  }

  // ---- the egress re-anchors STABLY across repeated deep reconnects (never re-pulling low)
  // --------

  @Test
  @Timeout(120)
  void theEgressReanchorsToTheLeadingTipOnEveryDeepReconnect() throws Exception {
    // Every reconnect: the egress refills a deep stale window of its fork, then meets a producer
    // whose chain diverged within that window a full ~window-fraction below the tip. It must
    // re-anchor to the leading tip each time — the 2nd and 3rd prove it is not just the first.
    List<Blk> myFork =
        RelayChainFixtures.chain(TIP + 1); // 0..TIP, the egress's (shared-prefix) fork
    WindowedChainReader egress = new WindowedChainReader(DEEP_EGRESS_WINDOW, DEEP_EGRESS_WINDOW);

    assertReanchorsToLeadingTip(egress, myFork, forkDivergingAt(myFork, 500_000L));
    assertReanchorsToLeadingTip(egress, myFork, forkDivergingAt(myFork, 600_000L));
    assertReanchorsToLeadingTip(egress, myFork, forkDivergingAt(myFork, 700_000L));
  }
}
