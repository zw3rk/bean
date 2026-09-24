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
import java.util.Random;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for <b>BEAN-ADR-20260817-07</b>: the #23 liveness gate consumed the UNFILTERED
 * peer-ahead signal that the same follow-loop iteration filters for #177.
 *
 * <p><b>The defect.</b> {@code MultiPeerFollower.livenessTick} handed the raw block heights to {@code
 * livenessCorroborated}, whose first arm is {@code peerAheadByHeight}. Twelve lines earlier the same
 * loop computes {@code peerAheadPersisted(peerAhead, prevFastPeerAhead)} precisely because the raw
 * sample goes true at the CLOSE of every ordinary block gap: the header has arrived and adoption has
 * not caught up yet (~0.1-1 s, FOLLOW-4). The corroboration javadoc asserted the opposite — "It
 * cannot fire on an ordinary gap: during one there is no block for any peer to be ahead with" — and
 * that claim is contradicted by the code above the call.
 *
 * <p><b>The rate.</b> Mainnet adopted-block gaps are exponential with a 20.209 s mean (28 552
 * measured runs), so {@code P(gap ≥ 75 s) = 0.02494} ⇒ ~104 gaps/day reach the window with the
 * mempool non-empty. With a {@code HEALTH_TICK_MILLIS = 4 000} tick and a 0.1-1 s adoption lag, the
 * chance a tick lands inside the lag at a gap close is 0.025-0.25 ⇒ <b>3-27 spurious sheds/day</b>.
 * The statistical arm alone fires {@code P(gap ≥ 240 s) × 4 275 gaps/day = 0.03/day} (one per ~34
 * days), so essentially every #23 fire on a healthy mainnet producer was this transient.
 *
 * <p><b>The fix.</b> {@code livenessTick} filters the sample through the very same {@link
 * MultiPeerFollower#peerAheadPersisted} #177 uses, so a lead must survive one full health tick — the
 * adoption lag never does. The filter is <b>purely subtractive</b>: {@code peerAheadPersisted(now,
 * prev)} implies {@code now}, so the change can only remove fires. Detection of a genuine sustained
 * lead is preserved and costs at most one extra tick.
 */
final class Regression_ADR07_liveness_gate_filters_transient_peer_ahead {

  /** The live window — 75 s unless overridden. */
  private static final long WINDOW = MultiPeerFollower.LIVENESS_STALL_WINDOW_MILLIS;

  /** The live health-tick cadence the loop runs at. */
  private static final long TICK = 4_000L;

  /** Live mainnet density: f = 0.05 on 1 s slots. */
  private static final double MAINNET_F = 0.05;

  /** Measured on the live producer over 28 552 adopted-block runs. */
  private static final double MEAN_GAP_SECONDS = 20.209;

  /** Within the RCA's measured 0.1-1 s adoption-lag band. */
  private static final long ADOPTION_LAG_MILLIS = 500L;

  // ── the negative: a one-tick transient must not shed ───────────────────────

  /**
   * THE DEFECT (red before the fix). An ordinary mainnet gap runs past the 75 s window uncorroborated
   * — correct, that is what the 2026-08-12 gate is for. Then the gap CLOSES: a header arrives, so a
   * peer is briefly ahead by height while adoption catches up. Before the fix that single tick
   * corroborated the window and sheds tx-diffusion at the exact moment a block is being adopted.
   */
  @Test
  @Timeout(30)
  void oneTickTransientPeerAheadAtGapCloseDoesNotShed(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    LivenessShedController shed = new LivenessShedController();
    MultiPeerFollower follower = follower(db, shed, MAINNET_F);

    long frozenTv = db.tipVersion();
    LivenessWatchdog wd = new LivenessWatchdog(WINDOW, frozenTv, 0L);

    // 80 s of frozen tip with a busy mempool and every peer level with us — an ordinary gap that has
    // crossed the window. No block exists yet, so nothing is corroborated.
    for (long now = TICK; now <= 80_000; now += TICK) {
      assertFalse(
          follower.livenessTick(wd, frozenTv, 42, 100L, 100L, now),
          "an uncorroborated window must stay silent at " + now + "ms");
    }

    // The gap closes: one tick lands inside the ~0.5 s adoption lag, so a peer is ahead by height
    // while our tip has not moved yet. THIS is the tick that used to shed.
    assertFalse(
        follower.livenessTick(wd, frozenTv, 42, 100L, 101L, 84_000L),
        "a one-tick peer-ahead transient at a gap close is the adoption lag, not a stall");
    assertNull(follower.livenessState(), "no liveness gauge published for a transient");
    assertFalse(shed.shedding(), "and tx-diffusion is NOT shed while a block is being adopted");

    // Adoption completes on the next tick: the tip advances and the window restarts, as it always did.
    assertFalse(
        follower.livenessTick(wd, frozenTv + 1, 42, 101L, 101L, 88_000L),
        "the block is adopted — consensus is progressing");
    assertFalse(shed.shedding(), "still no shed");
    db.close();
  }

  // ── the positive: a quiet network must never trip it ───────────────────────

  /**
   * THE CASE THAT MATTERS. A day of the measured mainnet gap distribution with the adoption-lag
   * transient injected at every single gap close, mempool permanently non-empty. The filtered gate
   * must fire ZERO times; the raw gate (the rule that shipped) fires in the report's predicted 3-27/day
   * band, which is the quantity this fix removes.
   */
  @Test
  @Timeout(60)
  void aFullDayOfOrdinaryMainnetGapsNeverSheds(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    LivenessShedController shed = new LivenessShedController();
    MultiPeerFollower follower = follower(db, shed, MAINNET_F);

    long dayMillis = 86_400_000L;
    Random rng = new Random(20_260_817L);

    long frozenTvBase = db.tipVersion();
    LivenessWatchdog filtered = new LivenessWatchdog(WINDOW, frozenTvBase, 0L);
    // A faithful model of the PRE-FIX gate: the same state machine driven with the RAW sample, which
    // is exactly what livenessTick used to compute. It quantifies what the filter removes.
    LivenessWatchdog raw = new LivenessWatchdog(WINDOW, frozenTvBase, 0L);

    long adopted = 0; // blocks adopted so far; tipVersion advances with it
    long headerAt = (long) (-Math.log(1 - rng.nextDouble()) * MEAN_GAP_SECONDS * 1000.0);
    int gapsClosed = 0;
    int filteredFires = 0;
    int rawFires = 0;

    for (long now = 0; now <= dayMillis; now += TICK) {
      // A header that arrived at headerAt is adopted ADOPTION_LAG_MILLIS later. Between those two
      // instants a peer is ahead by height while our adopted tip is still frozen.
      boolean headerArrived = now >= headerAt;
      boolean adoptedIt = now >= headerAt + ADOPTION_LAG_MILLIS;
      if (adoptedIt) {
        adopted++;
        gapsClosed++;
        headerAt = now + (long) (-Math.log(1 - rng.nextDouble()) * MEAN_GAP_SECONDS * 1000.0);
        headerArrived = false;
      }
      long ourTip = 1_000_000L + adopted;
      long bestPeer = headerArrived ? ourTip + 1 : ourTip;
      long tipVersion = frozenTvBase + adopted;

      if (follower.livenessTick(filtered, tipVersion, 42, ourTip, bestPeer, now)) {
        filteredFires++;
      }
      if (raw.stalled(
          tipVersion,
          true,
          MultiPeerFollower.livenessCorroborated(
              ourTip, bestPeer, raw.stalledForMillis(now), MAINNET_F),
          now)) {
        rawFires++;
      }
    }

    assertTrue(gapsClosed > 3_500 && gapsClosed < 5_000, "a day of ~20 s gaps, got " + gapsClosed);
    assertTrue(
        rawFires >= 3 && rawFires <= 27,
        "the pre-fix raw gate must reproduce the predicted 3-27 spurious sheds/day, got " + rawFires);
    assertEquals(
        0,
        filteredFires,
        "a quiet, healthy mainnet day must produce NO liveness alarm and NO shed (raw gate would"
            + " have fired "
            + rawFires
            + "×)");
    assertNull(follower.livenessState(), "no gauge published across the whole day");
    assertFalse(shed.shedding(), "and tx-diffusion is never shed on ordinary variance");
    db.close();
  }

  // ── the positive: genuine detection is preserved ───────────────────────────

  /**
   * A GENUINELY sustained lead — a peer holding a higher validated chain across consecutive ticks
   * while our tip is frozen and the mempool is busy — must still shed, one tick after the window.
   */
  @Test
  @Timeout(30)
  void sustainedPeerAheadStillShedsJustOneTickLater(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    LivenessShedController shed = new LivenessShedController();
    MultiPeerFollower follower = follower(db, shed, MAINNET_F);

    long frozenTv = db.tipVersion();
    LivenessWatchdog wd = new LivenessWatchdog(WINDOW, frozenTv, 0L);

    // The peer has been ahead from the start of the freeze; the window has not elapsed yet.
    for (long now = TICK; now <= WINDOW; now += TICK) {
      assertFalse(
          follower.livenessTick(wd, frozenTv, 42, 100L, 103L, now),
          "still inside the window at " + now + "ms");
    }
    assertTrue(
        follower.livenessTick(wd, frozenTv, 42, 100L, 103L, WINDOW + 1),
        "a lead that has held for many ticks IS evidence — the #23 shape still sheds at 75 s");
    assertTrue(shed.shedding(), "and the shed engages on the real failure shape");
    db.close();
  }

  /**
   * The backstop is untouched: a total wedge in which every peer's candidate froze WITH us (so no
   * peer can ever look ahead) still fires on the statistical arm at 240 s.
   */
  @Test
  @Timeout(30)
  void blocklessBackstopIsUnchanged(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    LivenessShedController shed = new LivenessShedController();
    MultiPeerFollower follower = follower(db, shed, MAINNET_F);

    long frozenTv = db.tipVersion();
    LivenessWatchdog wd = new LivenessWatchdog(WINDOW, frozenTv, 0L);
    for (long now = TICK; now <= 236_000; now += TICK) {
      assertFalse(
          follower.livenessTick(wd, frozenTv, 42, 100L, 100L, now),
          "below the 240 s bar this is still ordinary variance at " + now + "ms");
    }
    assertTrue(
        follower.livenessTick(wd, frozenTv, 42, 100L, 100L, 244_000L),
        "244 s blockless ⇒ 12+ expected blocks, zero adopted ⇒ the wedge is still detected");
    assertTrue(shed.shedding(), "the never-wedge backstop still engages the shed");
    db.close();
  }

  // ── the filter is subtractive, so the fix cannot add a fire ────────────────

  /** {@code peerAheadPersisted(now, prev)} implies {@code now}: the gate can only get quieter. */
  @Test
  void theFilterCanOnlyRemoveEvidenceNeverAddIt() {
    for (boolean now : new boolean[] {false, true}) {
      for (boolean prev : new boolean[] {false, true}) {
        boolean filteredSample = MultiPeerFollower.peerAheadPersisted(now, prev);
        assertTrue(
            !filteredSample || now,
            "a filtered peer-ahead sample must imply the raw one (now=" + now + " prev=" + prev + ")");
        // …and therefore the corroboration verdict is monotone in the same direction.
        assertTrue(
            !MultiPeerFollower.livenessCorroborated(filteredSample, 0L, 0.0)
                || MultiPeerFollower.livenessCorroborated(now, 0L, 0.0),
            "filtered corroboration must imply raw corroboration");
      }
    }
  }

  /** The two overloads agree when the raw sample is what the caller means. */
  @Test
  void rawOverloadIsTheUnfilteredArmAndStaysAvailableForUnitTests() {
    assertTrue(
        MultiPeerFollower.livenessCorroborated(100L, 101L, WINDOW + 1, MAINNET_F),
        "the 4-arg form reads the RAW sample — retained for the pure per-arm tests");
    assertTrue(
        MultiPeerFollower.livenessCorroborated(true, WINDOW + 1, MAINNET_F),
        "the boolean form is the one the live loop drives, with the FILTERED sample");
    assertFalse(
        MultiPeerFollower.livenessCorroborated(false, WINDOW + 1, MAINNET_F),
        "…and with no persisted lead, 75 s of ordinary variance is not evidence");
  }

  // ── harness (identical to Regression_23_liveness_requires_block_evidence) ──

  private MultiPeerFollower follower(ChainDb db, LivenessShedController shed, double f) {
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
        MultiPeerConfig.builder().livenessShed(shed).activeSlotsPerSecond(f).build());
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
