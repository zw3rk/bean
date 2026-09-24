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
 * Regression for the <b>#23 liveness watchdog base-rate defect</b> (2026-08-12 mainnet review): the
 * watchdog was a bare 75 s elapsed-time timer, so on a producer with a permanently non-empty mempool
 * it fired on ordinary inter-block variance, not on failures.
 *
 * <p><b>The measurement.</b> 442 fires over the retained journal of the live mainnet producer — a
 * stable plateau of 93-102/day. The adopted-block gap distribution over 28 552 runs is a near-exact
 * exponential with mean 20.209 s (observed {@code P(gap ≥ 75 s) = 0.02494} vs modelled {@code
 * e^(−75/20.209) = 0.02445}). With a continuously busy mempool the expected fire count is {@code
 * Σ ⌊gap/75⌋ = 738} over 6.678 days = <b>110.5/day</b> — matching the observed plateau exactly. The
 * in-source claim that it "never fires on a healthy producer that keeps adopting" was empirically
 * false.
 *
 * <p><b>Why no threshold can fix it.</b> A defensible ~1 false-positive/day needs {@code T ≈ 170 s}.
 * A bare elapsed-time gate is the wrong shape. (The recorded incident was ~305 s, not the ~90 s this
 * comment used to cite — see {@code Regression_ADR08_liveness_incident_shape_coverage}.)
 *
 * <p><b>The fix.</b> The window still says <em>when</em> to look; a block-evidence gate now says
 * whether a frozen tip means anything. The alarm fires only when the freeze is corroborated by
 * EITHER
 *
 * <ul>
 *   <li><b>positive evidence</b> — a peer is provably ahead by height, so blocks EXIST that we have
 *       not adopted (the #23 shape: starved by our own tx-serving while the network moves on). This
 *       keeps the original 75 s latency and cannot fire on an ordinary gap, where no block exists
 *       for any peer to be ahead with; or
 *   <li><b>statistical evidence</b> — the blockless freeze is long enough that zero adopted blocks
 *       is implausible at the network's density ({@link
 *       MultiPeerFollower#BLIND_RECOVERY_EXPECTED_BLOCKS} = 12 expected ⇒ 240 s at f=0.05). This is
 *       the never-wedge backstop for a stall so total that the peers' candidates froze too.
 * </ul>
 */
final class Regression_23_liveness_requires_block_evidence {

  /** The live window, unchanged — it decides WHEN to look, not whether to fire. */
  private static final long WINDOW = MultiPeerFollower.LIVENESS_STALL_WINDOW_MILLIS;

  /** Live mainnet density: f = 0.05 on 1 s slots ⇒ a ~20 s mean block gap. */
  private static final double MAINNET_F = 0.05;

  /** Measured on the live producer over 28 552 adopted-block runs. */
  private static final double MEAN_GAP_SECONDS = 20.209;

  // ── the pure corroboration gate ────────────────────────────────────────────

  /**
   * THE DEFECT (red before the fix): a 75 s, or even a 3-minute, blockless freeze on mainnet with
   * no peer ahead is ordinary variance and must NOT be treated as a stall.
   */
  @Test
  void ordinaryMainnetGapIsNotCorroborated() {
    assertFalse(
        MultiPeerFollower.livenessCorroborated(100L, 100L, WINDOW + 1, MAINNET_F),
        "75 s frozen with no peer ahead — P ≈ 2.4% per gap, ~104 times a day — is not evidence");
    assertFalse(
        MultiPeerFollower.livenessCorroborated(100L, 100L, 180_000L, MAINNET_F),
        "even 180 s (9 expected blocks) still happens ~0.6×/day by chance — not conclusive");
  }

  /** Positive evidence: a peer holds a block we have not adopted while our tip is frozen. */
  @Test
  void peerAheadCorroboratesImmediately() {
    assertTrue(
        MultiPeerFollower.livenessCorroborated(100L, 101L, WINDOW + 1, MAINNET_F),
        "a peer ahead by height means a block EXISTS that we failed to adopt — the #23 shape");
    assertTrue(
        MultiPeerFollower.livenessCorroborated(100L, 101L, WINDOW + 1, 0.0),
        "positive evidence does not need to know the network density");
  }

  /** Never-wedge backstop: a long enough blockless freeze is conclusive on its own. */
  @Test
  void sustainedBlocklessFreezeCorroboratesWithoutAPeerAhead() {
    assertTrue(
        MultiPeerFollower.livenessCorroborated(100L, 100L, 240_000L, MAINNET_F),
        "240 s ⇒ 12 expected blocks, zero adopted ⇒ P = e⁻¹² ≈ 6.1e-6 ⇒ a real stall");
  }

  /** No tip / no candidate yet ⇒ no positive evidence can be read out of it. */
  @Test
  void unknownHeightsAreNotEvidence() {
    assertFalse(
        MultiPeerFollower.livenessCorroborated(Long.MIN_VALUE, 101L, WINDOW + 1, MAINNET_F),
        "no adopted tip yet ⇒ nothing to be ahead of");
    assertFalse(
        MultiPeerFollower.livenessCorroborated(100L, Long.MIN_VALUE, WINDOW + 1, MAINNET_F),
        "no validated peer candidate yet ⇒ no peer is provably ahead");
  }

  // ── the state machine honours the gate without losing the freeze clock ─────

  /**
   * An uncorroborated window must be suppressed WITHOUT consuming the re-arm and WITHOUT resetting
   * the freeze clock — otherwise the backstop could never land.
   */
  @Test
  void suppressedWindowKeepsTheFreezeClockAndTheRearm() {
    LivenessWatchdog wd = new LivenessWatchdog(WINDOW, 5L, 0L);
    assertFalse(wd.stalled(5L, true, false, WINDOW + 1), "uncorroborated ⇒ no fire");
    assertFalse(wd.stalled(5L, true, false, 2 * WINDOW), "still uncorroborated ⇒ still no fire");
    assertTrue(
        wd.stalled(5L, true, true, 2 * WINDOW + 1),
        "the evidence arriving must fire at once — the re-arm was never spent on a suppressed"
            + " window");
    assertTrue(
        wd.stalledForMillis(2 * WINDOW + 1) >= 2 * WINDOW,
        "and the alarm still reports the TOTAL freeze, not the time since corroboration");
  }

  /** The 3-argument form is the raw window predicate; the live loop must add corroboration. */
  @Test
  void rawWindowPredicateIsUnchanged() {
    LivenessWatchdog wd = new LivenessWatchdog(WINDOW, 5L, 0L);
    assertTrue(wd.stalled(5L, true, WINDOW + 1), "the pure state machine spec is untouched");
  }

  // ── the empirical plateau this replaces ────────────────────────────────────

  /**
   * The measured mainnet gap distribution, replayed against both rules. The bare 75 s timer
   * reproduces the observed ~110/day plateau; the corroborated gate fires ~0.2 times over the whole
   * 6.678-day journal (P(gap ≥ 240 s) = 6.96e-6 × 28 552 gaps).
   */
  @Test
  @Timeout(60)
  void replayingTheMeasuredGapDistributionCollapsesTheFireRate() {
    long journalMillis = (long) (6.678 * 86_400_000L);
    long tickMillis = 4_000L; // the live health-tick cadence
    Random rng = new Random(20_260_812L);

    LivenessWatchdog wd = new LivenessWatchdog(WINDOW, 0L, 0L);
    long tipVersion = 0L;
    long nextBlockAt = (long) (-Math.log(1 - rng.nextDouble()) * MEAN_GAP_SECONDS * 1000.0);
    long gapStart = 0L;
    int gaps = 0;
    long bareTimerFires = 0; // Σ ⌊gap/75 s⌋ — the rule that is live today
    int corroboratedFires = 0;

    for (long now = 0; now <= journalMillis; now += tickMillis) {
      if (now >= nextBlockAt) {
        // A block landed and was adopted: close the gap, score the bare-timer rule over it.
        bareTimerFires += (nextBlockAt - gapStart) / WINDOW;
        gaps++;
        tipVersion++;
        gapStart = nextBlockAt;
        nextBlockAt += (long) (-Math.log(1 - rng.nextDouble()) * MEAN_GAP_SECONDS * 1000.0);
      }
      // The mempool is continuously non-empty (the live producer's steady state) and NO peer is
      // ever ahead — during an ordinary gap the block simply does not exist yet.
      long frozenMillis = wd.stalledForMillis(now);
      boolean corroborated =
          MultiPeerFollower.livenessCorroborated(tipVersion, tipVersion, frozenMillis, MAINNET_F);
      if (wd.stalled(tipVersion, true, corroborated, now)) {
        corroboratedFires++;
      }
    }

    assertTrue(gaps > 27_000 && gaps < 30_000, "the replay must cover ~28 552 gaps, got " + gaps);
    assertTrue(
        bareTimerFires > 600 && bareTimerFires < 900,
        "the bare 75 s timer must reproduce the measured Σ⌊gap/75⌋ ≈ 738 plateau, got "
            + bareTimerFires);
    assertTrue(
        bareTimerFires / 6.678 > 90.0,
        "…i.e. the observed 93-102/day plateau, got " + (bareTimerFires / 6.678) + "/day");
    assertTrue(
        corroboratedFires <= 2,
        "the corroborated gate must fire ~0.2 times over the same journal, got "
            + corroboratedFires
            + " (bare timer: "
            + bareTimerFires
            + ")");
  }

  // ── the wiring: livenessTick consumes the evidence ─────────────────────────

  /**
   * THE DEFECT, end to end (red before the fix): an ordinary mainnet gap with a busy mempool used to
   * raise the alarm and SHED tx-diffusion at 75 s. It must now stay silent — and still fire at the
   * blockless backstop so a genuine total wedge is never left undetected.
   */
  @Test
  @Timeout(30)
  void ordinaryGapDoesNotShedButASustainedFreezeStillDoes(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    LivenessShedController shed = new LivenessShedController();
    MultiPeerFollower follower = follower(db, shed, MAINNET_F);

    long frozenTv = db.tipVersion();
    LivenessWatchdog wd = new LivenessWatchdog(WINDOW, frozenTv, 0L);
    // 235 s of frozen tip with a busy mempool and every peer level with us — an ordinary gap.
    for (long now = 4_000; now <= 235_000; now += 4_000) {
      assertFalse(
          follower.livenessTick(wd, frozenTv, 42, 100L, 100L, now),
          "ordinary mainnet inter-block variance must not raise a liveness alarm at " + now + "ms");
    }
    assertNull(follower.livenessState(), "nothing published on an ordinary gap");
    assertFalse(shed.shedding(), "and tx-diffusion is never shed on an ordinary gap");

    // Past 240 s the blockless freeze is conclusive at f=0.05 — the backstop must fire.
    assertTrue(
        follower.livenessTick(wd, frozenTv, 42, 100L, 100L, 244_000L),
        "a 244 s blockless freeze ⇒ 12+ expected blocks, zero adopted ⇒ the wedge IS detected");
    assertTrue(shed.shedding(), "and the shed engages — a real wedge is still recovered");
    db.close();
  }

  /**
   * The #23 incident shape keeps its original 75 s latency: the network IS producing (a peer is
   * ahead by height) and we are too busy diffusing to adopt.
   */
  @Test
  @Timeout(30)
  void peerAheadKeepsTheOriginalSeventyFiveSecondLatency(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    LivenessShedController shed = new LivenessShedController();
    MultiPeerFollower follower = follower(db, shed, MAINNET_F);

    long frozenTv = db.tipVersion();
    LivenessWatchdog wd = new LivenessWatchdog(WINDOW, frozenTv, 0L);
    assertFalse(
        follower.livenessTick(wd, frozenTv, 42, 100L, 103L, WINDOW),
        "within the window, even with a peer ahead ⇒ still building");
    assertTrue(
        follower.livenessTick(wd, frozenTv, 42, 100L, 103L, WINDOW + 1),
        "one ms past the window with blocks provably unadopted ⇒ the #23 alarm, at 75 s");
    MultiPeerFollower.LivenessState s = follower.livenessState();
    assertEquals(42, s.mempoolDepth(), "the gauge still names the busy mempool");
    assertTrue(shed.shedding(), "and the shed still engages at 75 s on the real failure shape");
    db.close();
  }

  // ── harness ────────────────────────────────────────────────────────────────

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
