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

import static org.junit.jupiter.api.Assertions.assertFalse;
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
 * A-MED-06 (2026-08-17 pre-publication catalogue) — {@link FollowStallWatchdog} treated its second
 * argument as a <b>fire-mask</b>, not as a window condition: only a {@code tipVersion} change ever
 * reset {@code lastProgressMillis}. Every reuse of the machine documents the opposite contract ("it
 * fires once the gate has held <em>continuously</em> past the window"), so the #28 delivery-drought
 * and #177 peer-ahead reuses fired on the FIRST tick their gate turned true after any ordinary long
 * inter-block gap — the window had been silently accumulating the whole quiet stretch while the gate
 * was false. #177's variant then takes the blunt {@code forceReconnectAll}, tearing down every
 * diffusion duplex after a couple of seconds of lag.
 *
 * <p>{@link LivenessWatchdog#stalled} already implements the correct semantics for its own gate (a
 * false {@code busy} RESETS {@code busySinceMillis}); the shared machine now matches it: a false gate
 * restarts the window instead of merely suppressing the fire.
 *
 * <p>The pre-existing tests never flipped a gate false-then-true ({@code
 * Regression_28_…notBusy_neverFires_quietNetOwnsIt} holds {@code busy=false} for every tick), which
 * is why this survived. Each case below is a gate that goes false → true; the fire must then be
 * measured from the transition, never from the start of the quiet stretch.
 */
final class Regression_stall_watchdog_gate_must_reset_the_window {

  private static final long WINDOW = 1_000;

  /** A long quiet stretch before the gate ever turns true (many windows' worth). */
  private static final long QUIET = 100 * WINDOW;

  // ------------------------------------------------------------------- the shared state machine

  @Test
  void aGateThatTurnsTrueAfterAQuietStretchDoesNotFireImmediately() {
    FollowStallWatchdog wd = new FollowStallWatchdog(WINDOW, 5L, 0L);

    // A long quiet stretch with the gate FALSE and the tip legitimately frozen (an ordinary
    // low-density inter-block gap: nothing to fetch, nobody ahead, nothing to diffuse).
    for (long t = WINDOW; t <= QUIET; t += WINDOW) {
      assertFalse(wd.stalled(5L, false, t), "gate false ⇒ never a fire at t=" + t);
    }

    // The gate now turns true. The condition has held for ZERO millis, so this must NOT fire — the
    // window has to be measured from the transition. Before the fix the whole quiet stretch counted
    // and the very first busy/peer-ahead tick fired (a blunt reconnect on ordinary variance).
    assertFalse(
        wd.stalled(5L, true, QUIET + 1),
        "the first tick the gate turns true must NOT fire — the window restarts at the transition");
    assertFalse(
        wd.stalled(5L, true, QUIET + WINDOW),
        "exactly one window after the transition — still not yet");
    assertTrue(
        wd.stalled(5L, true, QUIET + WINDOW + 1),
        "one ms past a FULL window of the gate holding continuously ⇒ fire (the machine still"
            + " detects a real stall)");
  }

  @Test
  void aGateThatDropsMidWindowRestartsIt() {
    FollowStallWatchdog wd = new FollowStallWatchdog(WINDOW, 5L, 0L);
    assertFalse(wd.stalled(5L, true, WINDOW - 100), "accumulating with the gate held");
    assertFalse(wd.stalled(5L, false, WINDOW - 50), "the gate dropped ⇒ the run is broken");
    assertFalse(
        wd.stalled(5L, true, WINDOW + 50),
        "a gate that did not hold continuously must not fire on the strength of the earlier run");
    assertTrue(
        wd.stalled(5L, true, WINDOW + 50 + WINDOW + 1), "a full continuous run does fire");
  }

  // ------------------------------------------------- #177: the peer-ahead reuse (blunt reconnect)

  @Test
  void peerGoingAheadAfterAQuietGapDoesNotForceAnImmediateReconnect() {
    // The live shape: bean is level with every peer through a long quiet gap (#177's gate false),
    // then a block appears and one peer is briefly ahead by height while we fetch it. Firing here
    // force-closes EVERY follow + diffusion duplex (forceReconnectAll) — on ordinary variance.
    long tipVersion = 5L;
    long ourBlock = 3_251_978L;
    FollowStallWatchdog wd =
        new FollowStallWatchdog(MultiPeerFollower.STALL_PEER_AHEAD_RECOVERY_MILLIS, tipVersion, 0L);
    long win = MultiPeerFollower.STALL_PEER_AHEAD_RECOVERY_MILLIS;

    for (long t = win; t <= 10 * win; t += win) {
      assertFalse(
          wd.stalled(tipVersion, MultiPeerFollower.peerAheadByHeight(ourBlock, ourBlock), t),
          "network-0 (no peer ahead) ⇒ no fire at t=" + t);
    }
    assertFalse(
        wd.stalled(tipVersion, MultiPeerFollower.peerAheadByHeight(ourBlock, ourBlock + 1), 10 * win + 1),
        "a peer going ahead after a quiet gap must not immediately tear down every duplex");
    assertTrue(
        wd.stalled(
            tipVersion,
            MultiPeerFollower.peerAheadByHeight(ourBlock, ourBlock + 1),
            10 * win + 1 + win + 1),
        "a peer that stays ahead for a full window with our tip frozen IS the #177 stall ⇒ fire");
  }

  // ------------------------------------------------------ #28: the delivery-drought reuse (top-up)

  @Test
  @Timeout(30)
  void busyTurningTrueAfterAnIdleStretchDoesNotFireTheDroughtTopUp(
      @TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    MultiPeerFollower follower = follower(db);
    long frozenTv = db.tipVersion();
    FollowStallWatchdog wd = new FollowStallWatchdog(WINDOW, frozenTv, 0L);

    // A long idle stretch (empty mempool ⇒ gate false), the tip frozen the whole time.
    for (long t = WINDOW; t <= QUIET; t += WINDOW) {
      assertFalse(
          follower.deliveryDroughtTick(wd, frozenTv, false, false, true, 2, 4, t),
          "idle ⇒ no drought at t=" + t);
    }
    // One transaction arrives: busy flips true. The documented contract is "the gate has held
    // continuously past the window" — it has held for 1 ms.
    assertFalse(
        follower.deliveryDroughtTick(wd, frozenTv, true, false, true, 2, 4, QUIET + 1),
        "the first busy tick after an idle stretch must not fire the re-diversifying top-up");
    assertTrue(
        follower.deliveryDroughtTick(wd, frozenTv, true, false, true, 2, 4, QUIET + WINDOW + 2),
        "a full window of busy + no-peer-ahead + spares still fires (#28 preserved)");
    db.close();
  }

  // ---------------------------------------------------------------------------------- harness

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
