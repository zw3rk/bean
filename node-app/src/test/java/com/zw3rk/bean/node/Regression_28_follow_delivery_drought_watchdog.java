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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for the <b>delivery-drought-while-busy</b> follow-diversity class (#28, RCA Track B —
 * lode/research/performance/follow-stall-under-diffusion-load.md §5.4/§5.5, Test D). Under a
 * sustained ~57 tx/s N2C flood a live leios producer's follow collapsed from 6–8 peers to 2, both
 * ChainSync clients parked on the wire waiting for deliveries that stopped, while the network
 * advanced ~8 blocks it never received. NO existing watchdog re-diversifies that state: #177 keys
 * on a peer being AHEAD by height (there is none — the silent bearers' candidate tips freeze too),
 * and #23 sheds OUR outbound tx-diffusion load without refreshing the PEERS.
 *
 * <p>The fix: a sixth, delivery-keyed watchdog ({@link MultiPeerFollower#deliveryDroughtTick})
 * fires when the adopted tip is frozen WHILE the node is busy (non-empty mempool), NO peer is
 * ahead, and fresh spare peers are reachable — and forces an ADDITIVE re-diversifying top-up (reach
 * for the spares) rather than parking idle, plus a distinct, queryable gauge ({@link
 * MultiPeerFollower#deliveryDroughtState()}). It is the ingress-side complement of #23 and is
 * additive-only (never a blunt reconnect), so it is thrash-safe on a low-density net — it fires
 * ONLY while spares exist to reach for. These tests drive the loop's {@link
 * MultiPeerFollower#deliveryDroughtTick} with a synthetic clock (the exact pattern the liveness /
 * adopt-stuck regressions use).
 */
final class Regression_28_follow_delivery_drought_watchdog {

  // A short window for the tests: the timing decision is identical to the live 45 s window, just
  // crossed within one synthetic tick (mirrors the liveness / adopt-stuck regressions' approach).
  private static final long TEST_WINDOW = 1_000;

  // ── the pure gate ──────────────────────────────────────────────────────────────────────────────

  @Test
  void deliveryDroughtWhileBusy_gateIsBusyAndNoPeerAheadAndSparesReachable() {
    // The exact dump state: connected + busy + no peer ahead + a fresh spare reachable ⇒
    // actionable.
    assertTrue(
        MultiPeerFollower.deliveryDroughtWhileBusy(true, true, false, 4),
        "connected, busy, no peer ahead, spares reachable ⇒ re-diversify");
    assertFalse(
        MultiPeerFollower.deliveryDroughtWhileBusy(false, true, false, 4),
        "no peers connected ⇒ nothing to follow, not a drought");
    assertFalse(
        MultiPeerFollower.deliveryDroughtWhileBusy(true, false, false, 4),
        "idle (empty mempool) ⇒ a quiet net, owned by the delivery-drought watchdogs, not this"
            + " one");
    assertFalse(
        MultiPeerFollower.deliveryDroughtWhileBusy(true, true, true, 4),
        "a peer IS ahead ⇒ #177's fast peer-ahead reconnect owns it");
    assertFalse(
        MultiPeerFollower.deliveryDroughtWhileBusy(true, true, false, 0),
        "no spares reachable ⇒ nothing to re-diversify to (genuinely thin supply) — no action");
  }

  // ── the composed tick ──────────────────────────────────────────────────────────────────────────

  /**
   * THE GAP (red before the fix): the adopted tip stays frozen while the node is busy, no peer is
   * ahead, and fresh spares are reachable — the follow has collapsed toward silent bearers while
   * diversity still exists. Before the fix nothing surfaced it and nothing re-diversified. Now the
   * watchdog fires past the window, signals a re-diversifying top-up, and publishes the gauge.
   */
  @Test
  @Timeout(30)
  void tipFrozenWhileBusyNoPeerAheadWithSpares_firesReDiversifyGaugePublished(
      @TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    MultiPeerFollower follower = follower(db);

    long frozenTv = db.tipVersion(); // the tip is not advancing across the ticks below
    FollowStallWatchdog wd = new FollowStallWatchdog(TEST_WINDOW, frozenTv, 0L);

    // Within the window: building, no fire, nothing published.
    assertFalse(
        follower.deliveryDroughtTick(wd, frozenTv, true, false, true, 2, 4, TEST_WINDOW),
        "still within the drought window ⇒ no fire");
    assertNull(follower.deliveryDroughtState(), "nothing published while the drought is building");

    // Past the window, tip still frozen, busy, no peer ahead, spares still reachable ⇒ FIRE.
    assertTrue(
        follower.deliveryDroughtTick(wd, frozenTv, true, false, true, 2, 4, TEST_WINDOW + 1),
        "tip frozen past the window while busy with no peer ahead and spares reachable ⇒"
            + " re-diversify");
    MultiPeerFollower.DeliveryDroughtState s = follower.deliveryDroughtState();
    assertNotNull(s, "the delivery-drought gauge is published for external monitoring");
    assertTrue(s.droughty(), "gauge reads DROUGHTY");
    assertEquals(2, s.connectedPeers(), "names the collapsed connected count");
    assertEquals(4, s.sparePeers(), "names the reachable spare count");
    assertEquals(frozenTv, s.tipVersion(), "names the frozen tip version");
    db.close();
  }

  /**
   * "The connected count is not allowed to collapse toward 2 while spares exist" (Test D): with 2
   * connected and 4 fresh spares reachable, a sustained drought re-diversifies (the tick returns
   * the re-diversify signal the loop acts on) rather than parking on the 2 silent bearers.
   */
  @Test
  @Timeout(30)
  void collapsedToTwoWithSparesReachable_reDiversifiesRatherThanParks(
      @TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    MultiPeerFollower follower = follower(db);
    long frozenTv = db.tipVersion();
    FollowStallWatchdog wd = new FollowStallWatchdog(TEST_WINDOW, frozenTv, 0L);

    // Collapsed to 2 connected, 4 spares reachable, busy, no peer ahead: past the window it MUST
    // signal a re-diversify (reach for the spares), never sit idle on the 2 silent bearers.
    assertFalse(follower.deliveryDroughtTick(wd, frozenTv, true, false, true, 2, 4, TEST_WINDOW));
    assertTrue(
        follower.deliveryDroughtTick(wd, frozenTv, true, false, true, 2, 4, TEST_WINDOW + 1),
        "collapsed to 2 with 4 spares reachable ⇒ re-diversify (do not park at 2)");
    db.close();
  }

  /**
   * GUARDRAIL (genuinely thin supply): with NO fresh spare reachable, the drought never fires —
   * bean cannot diversify to peers that do not exist, so it takes no (thrash-prone) action, no
   * matter how long the tip is frozen. This is the honest thin-testnet limit the RCA calls out.
   */
  @Test
  @Timeout(30)
  void noSparesReachable_neverFires_thinSupplyTakesNoAction(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    MultiPeerFollower follower = follower(db);
    long frozenTv = db.tipVersion();
    FollowStallWatchdog wd = new FollowStallWatchdog(TEST_WINDOW, frozenTv, 0L);

    assertFalse(
        follower.deliveryDroughtTick(wd, frozenTv, true, false, true, 2, 0, 100 * TEST_WINDOW),
        "no spares to reach for ⇒ never fires (thin supply)");
    assertNull(follower.deliveryDroughtState(), "no gauge on the no-spares shape");
    db.close();
  }

  /**
   * GUARDRAIL (the classes never mask each other): when a peer IS ahead by height, the fast
   * peer-ahead reconnect (#177) owns recovery, so this watchdog never fires — even with spares
   * reachable and the tip frozen while busy.
   */
  @Test
  @Timeout(30)
  void peerAhead_neverFires_177OwnsIt(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    MultiPeerFollower follower = follower(db);
    long frozenTv = db.tipVersion();
    FollowStallWatchdog wd = new FollowStallWatchdog(TEST_WINDOW, frozenTv, 0L);

    assertFalse(
        follower.deliveryDroughtTick(
            wd, frozenTv, true, /* peerAhead */ true, true, 2, 4, 100 * TEST_WINDOW),
        "a peer is ahead ⇒ #177's fast reconnect owns it, not this watchdog");
    db.close();
  }

  /**
   * GUARDRAIL (idle / quiet net): a frozen tip on a QUIET net — empty mempool, no diffusion load —
   * is not a delivery-drought-while-busy; the plain delivery-drought watchdogs own the quiet-frozen
   * case, so this stays silent no matter how long the tip is frozen or how many spares are
   * reachable.
   */
  @Test
  @Timeout(30)
  void notBusy_neverFires_quietNetOwnsIt(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    MultiPeerFollower follower = follower(db);
    long frozenTv = db.tipVersion();
    FollowStallWatchdog wd = new FollowStallWatchdog(TEST_WINDOW, frozenTv, 0L);

    assertFalse(
        follower.deliveryDroughtTick(
            wd, frozenTv, /* busy */ false, false, true, 2, 4, 100 * TEST_WINDOW),
        "idle (empty mempool) ⇒ a quiet net, never a delivery-drought-while-busy");
    assertNull(follower.deliveryDroughtState(), "no gauge on the idle shape");
    db.close();
  }

  /**
   * GUARDRAIL (healthy under load): while the adopted tip keeps advancing, the busy + no-peer-ahead
   * + spares shape never trips the watchdog — a producer whose follow is progressing is not in a
   * drought, even if it is briefly connected to fewer than the reachable spares.
   */
  @Test
  @Timeout(30)
  void tipAdvancingUnderDrought_neverFires(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    MultiPeerFollower follower = follower(db);
    long tv = db.tipVersion();
    FollowStallWatchdog wd = new FollowStallWatchdog(TEST_WINDOW, tv, 0L);
    // Each tick the tip advances (a new version) even though the ticks are far apart (10× the
    // window) and spares are reachable the whole time — never a fire.
    for (int i = 1; i <= 5; i++) {
      assertFalse(
          follower.deliveryDroughtTick(wd, tv + i, true, false, true, 2, 4, i * 10L * TEST_WINDOW),
          "tip advancing ⇒ no fire on tick " + i);
    }
    assertNull(follower.deliveryDroughtState(), "no drought gauge ever published under progress");
    db.close();
  }

  /**
   * GUARDRAIL (reversibility): once the follow re-diversifies and connects the spares (spareCount →
   * 0) — or otherwise recovers — the published gauge flips to not-droughty on the next tick, so it
   * never wrongly reports an ongoing drought after diversity was restored.
   */
  @Test
  @Timeout(30)
  void afterReDiversifyConnectsTheSpares_gaugeClears(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    MultiPeerFollower follower = follower(db);
    long frozenTv = db.tipVersion();
    FollowStallWatchdog wd = new FollowStallWatchdog(TEST_WINDOW, frozenTv, 0L);

    assertTrue(
        follower.deliveryDroughtTick(wd, frozenTv, true, false, true, 2, 4, TEST_WINDOW + 1),
        "fires while collapsed with spares reachable");
    assertTrue(follower.deliveryDroughtState().droughty(), "gauge droughty");

    // The forced top-up connected the 4 spares (now 6 connected, 0 spares) — the gate no longer
    // holds, so the gauge clears to not-droughty.
    assertFalse(
        follower.deliveryDroughtTick(wd, frozenTv, true, false, true, 6, 0, TEST_WINDOW + 2),
        "spares connected ⇒ gate no longer holds ⇒ no fire");
    MultiPeerFollower.DeliveryDroughtState s = follower.deliveryDroughtState();
    assertNotNull(s);
    assertFalse(s.droughty(), "gauge flipped to not-droughty once diversity was restored");
    db.close();
  }

  // ── harness (a minimal follower; deliveryDroughtTick is driven directly, so follow()/runPeer are
  // unused) ─────────

  private MultiPeerFollower follower(ChainDb db) {
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, new NoopSink()),
        new MultiPeerSelection(ChainOrder.conway()),
        validatorFactory(),
        8,
        address -> {
          throw new UnsupportedOperationException("follow() is not exercised by these tests");
        },
        Point.ORIGIN,
        0L,
        MultiPeerConfig.defaults());
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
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
