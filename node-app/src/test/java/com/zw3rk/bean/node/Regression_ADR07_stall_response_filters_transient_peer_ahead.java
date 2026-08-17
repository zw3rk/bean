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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression for <b>BEAN-ADR-20260817-07, extended to the #69/#136 gate</b>: the same unfiltered
 * peer-ahead signal was also consumed by {@code stallResponse}, whose action is not #23's reversible
 * shed but the blunt {@code forceReconnectAll} — it tears down every warm bearer, the outbound
 * diffusion duplexes a forge needs included.
 *
 * <p><b>Why this arm is the expensive one, and how rare it is.</b> Mainnet crosses the 150 s {@code
 * STALL_RECOVERY_MILLIS} window {@code 4 275 × P(gap ≥ 150 s) = 2.56×/day} on ordinary variance. A
 * fire lands inside the adoption lag only when the window elapses DURING it, {@code P(150 s < gap ≤
 * 154 s) = 1.07e-4}, times the {@code lag/tick ≈ 0.125} chance the tick samples the lag: <b>~0.06
 * spurious reconnects/day, one per ~17 days</b>. Far rarer than the 3-27/day the same raw signal cost
 * #23, and stated here rather than inflated because the replay below measures it. It is still worth
 * removing: the action tears down every warm bearer, and on a σ ≈ 0.0000855 producer with ~1 elected
 * slot per 5-day epoch one torn-down diffusion set near an elected slot is a lost block.
 *
 * <p><b>The fix.</b> The loop reads the height picture ONCE per tick, filters it once through {@link
 * MultiPeerFollower#peerAheadPersisted} (FOLLOW-4, which #177 has had since 2026-07-13), and hands
 * the filtered sample to both gates. A sustained lead is unaffected — it still reads {@code
 * RECONNECT_PEER_AHEAD}, and #177 already reconnected on it 105 s earlier at its own 45 s window.
 */
final class Regression_ADR07_stall_response_filters_transient_peer_ahead {

  /** Live mainnet density: f = 0.05 on 1 s slots. */
  private static final double MAINNET_F = 0.05;

  /** Measured on the live producer over 28 552 adopted-block runs. */
  private static final double MEAN_GAP_SECONDS = 20.209;

  /** The live health-tick cadence. */
  private static final long TICK = 4_000L;

  /** Within the RCA's measured 0.1-1 s adoption-lag band. */
  private static final long ADOPTION_LAG_MILLIS = 500L;

  // ── the negative ───────────────────────────────────────────────────────────

  /**
   * THE DEFECT (red before the fix). One tick's worth of peer-ahead at the close of an ordinary
   * 150 s+ gap must not take the blunt reconnect. The first quiet window preserves diffusion, which is
   * exactly what #136 was written to do.
   */
  @Test
  void aTransientLeadAtAGapCloseMustNotTakeTheBluntReconnect() {
    double firstWindow = MultiPeerFollower.expectedBlocksInFrozenWindow(1, MAINNET_F);
    // The raw sample — a peer one block ahead — is what the loop used to pass.
    assertSame(
        MultiPeerFollower.StallResponse.RECONNECT_PEER_AHEAD,
        MultiPeerFollower.stallResponse(1_000L, List.of(1_001L), 1, firstWindow),
        "the collection form still reads the RAW sample: that is the behaviour being filtered");
    // Filtered (peer-ahead did NOT survive a tick) ⇒ the #136 preserve-first path, no reconnect.
    assertSame(
        MultiPeerFollower.StallResponse.PRESERVE_DIFFUSION,
        MultiPeerFollower.stallResponse(
            MultiPeerFollower.peerAheadPersisted(true, false), 1, firstWindow),
        "a one-tick transient is the adoption lag — preserve diffusion, do not tear down the bearers");
  }

  /**
   * THE CASE THAT MATTERS: a long run of ordinary mainnet gaps, with the adoption-lag transient at
   * every gap close, must produce ZERO blunt reconnects from this gate. Scored over 200 days because
   * the derived rate is ~1 per 17 days — a single day would show nothing and prove nothing. The
   * pre-fix rule is scored on the identical trace, so the delta is the quantity removed.
   */
  @Test
  @Timeout(120)
  void ordinaryMainnetGapsTakeNoBluntReconnectOverTwoHundredDays() {
    int days = 200;
    long dayMillis = days * 86_400_000L;
    Random rng = new Random(20_260_817L);

    FollowStallWatchdog rawWd = new FollowStallWatchdog(MultiPeerFollower.STALL_RECOVERY_MILLIS, 0L, 0L);
    FollowStallWatchdog filteredWd =
        new FollowStallWatchdog(MultiPeerFollower.STALL_RECOVERY_MILLIS, 0L, 0L);
    long rawQuietTip = Long.MIN_VALUE;
    long filteredQuietTip = Long.MIN_VALUE;
    int rawStreak = 0;
    int filteredStreak = 0;
    int rawReconnects = 0;
    int filteredReconnects = 0;

    long adopted = 0;
    long headerAt = (long) (-Math.log(1 - rng.nextDouble()) * MEAN_GAP_SECONDS * 1000.0);
    boolean prevPeerAhead = false;
    int windowCrossings = 0;

    for (long now = 0; now <= dayMillis; now += TICK) {
      boolean headerArrived = now >= headerAt;
      if (now >= headerAt + ADOPTION_LAG_MILLIS) {
        adopted++;
        headerAt = now + (long) (-Math.log(1 - rng.nextDouble()) * MEAN_GAP_SECONDS * 1000.0);
        headerArrived = false;
      }
      long ourTip = 1_000_000L + adopted;
      long bestPeer = headerArrived ? ourTip + 1 : ourTip;
      long tipVersion = adopted;
      boolean peerAhead = MultiPeerFollower.peerAheadByHeight(ourTip, bestPeer);
      boolean persisted = MultiPeerFollower.peerAheadPersisted(peerAhead, prevPeerAhead);
      prevPeerAhead = peerAhead;

      if (rawWd.stalled(tipVersion, true, now)) {
        windowCrossings++;
        if (tipVersion != rawQuietTip) {
          rawQuietTip = tipVersion;
          rawStreak = 0;
        }
        rawStreak++;
        if (MultiPeerFollower.stallResponse(
                ourTip,
                List.of(bestPeer),
                rawStreak,
                MultiPeerFollower.expectedBlocksInFrozenWindow(rawStreak, MAINNET_F))
            != MultiPeerFollower.StallResponse.PRESERVE_DIFFUSION) {
          rawReconnects++;
        }
      }
      if (filteredWd.stalled(tipVersion, true, now)) {
        if (tipVersion != filteredQuietTip) {
          filteredQuietTip = tipVersion;
          filteredStreak = 0;
        }
        filteredStreak++;
        if (MultiPeerFollower.stallResponse(
                persisted,
                filteredStreak,
                MultiPeerFollower.expectedBlocksInFrozenWindow(filteredStreak, MAINNET_F))
            != MultiPeerFollower.StallResponse.PRESERVE_DIFFUSION) {
          filteredReconnects++;
        }
      }
    }

    assertTrue(
        windowCrossings > 300 && windowCrossings < 800,
        "the 150 s window must be crossed ~2.6×/day on the measured distribution, got "
            + windowCrossings
            + " over "
            + days
            + " days");
    assertTrue(
        rawReconnects >= 1 && rawReconnects <= 40,
        "the pre-fix arm must show the transient-driven reconnects it cost (derived ~0.06/day ⇒ ~12"
            + " over 200 days), got "
            + rawReconnects);
    assertEquals(
        0,
        filteredReconnects,
        "a quiet, healthy mainnet must take NO blunt reconnect from this gate over "
            + days
            + " days (the raw arm took "
            + rawReconnects
            + " over "
            + windowCrossings
            + " window crossings)");
  }

  // ── the positives: detection and the quiet arms are untouched ──────────────

  /** A genuine sustained lead still takes the reconnect on the very first fire. */
  @Test
  void aSustainedLeadStillReconnectsImmediately() {
    assertSame(
        MultiPeerFollower.StallResponse.RECONNECT_PEER_AHEAD,
        MultiPeerFollower.stallResponse(
            MultiPeerFollower.peerAheadPersisted(true, true),
            1,
            MultiPeerFollower.expectedBlocksInFrozenWindow(1, MAINNET_F)),
        "a lead that survived a full health tick is real evidence — reconnect, as before");
  }

  /**
   * The never-wedge fallback is untouched: with no peer-ahead evidence at all, a freeze that persists
   * past the preserve window still escalates.
   */
  @Test
  void theNeverWedgeFallbackIsUnchanged() {
    assertSame(
        MultiPeerFollower.StallResponse.PRESERVE_DIFFUSION,
        MultiPeerFollower.stallResponse(
            false, 1, MultiPeerFollower.expectedBlocksInFrozenWindow(1, MAINNET_F)),
        "first quiet window: preserve");
    assertSame(
        MultiPeerFollower.StallResponse.RECONNECT_ESCALATED,
        MultiPeerFollower.stallResponse(
            false, 2, MultiPeerFollower.expectedBlocksInFrozenWindow(2, MAINNET_F)),
        "a freeze that survives the preserve window still escalates — no wedge");
  }

  /** The two overloads agree whenever the caller means the raw sample. */
  @Test
  void theOverloadsAgreeOnTheRawSample() {
    for (int streak = 1; streak <= 4; streak++) {
      double expected = MultiPeerFollower.expectedBlocksInFrozenWindow(streak, MAINNET_F);
      assertSame(
          MultiPeerFollower.stallResponse(1_000L, List.of(1_001L, 999L), streak, expected),
          MultiPeerFollower.stallResponse(true, streak, expected),
          "a candidate above our tip ⇒ the boolean form's true, streak " + streak);
      assertSame(
          MultiPeerFollower.stallResponse(1_000L, List.of(1_000L, 999L), streak, expected),
          MultiPeerFollower.stallResponse(false, streak, expected),
          "every candidate level or below ⇒ the boolean form's false, streak " + streak);
    }
  }
}
