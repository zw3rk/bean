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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * <b>BEAN-ADR-20260817-08</b> — the finding is that #23's detection of the incident it exists for
 * regressed from 75 s to 240 s. Verified as arithmetic, and the recommended remedy <b>rejected</b>.
 * This class pins the numbers that decide it, so the trade is re-derivable rather than re-argued.
 *
 * <p><b>What the incident was.</b> {@code lode/research/performance/follow-stall-under-diffusion-load.md}:
 * a ~57 tx/s flood, the follow/adoption frozen <b>~305 s</b>, only 2 ChainSync peers connected, both
 * parked in {@code MuxChannel.receive} with RequestNext already sent — <b>zero RollForwards</b>, so
 * every candidate fragment froze with our tip. "Nothing bean-side is stuck — the peers are simply not
 * sending." #23 fired, shed outbound TxSubmission2 serving, and the node <b>recovered without a
 * restart</b>. The in-source description ("~90 s (a restart was needed)") was wrong on both counts and
 * is corrected in this commit.
 *
 * <p><b>The finding's arithmetic is right.</b> Zero RollForwards ⇒ {@code peerAheadByHeight} is false
 * for the whole event ⇒ only the statistical arm applies ⇒ {@code 12 / 0.05 = 240 s}. So detection of
 * THAT shape did move 75 s → 240 s.
 *
 * <p><b>Why the remedy is rejected.</b> The report proposes a third corroboration: "mempool non-empty
 * AND growing while the tip is frozen". During ANY inter-block gap nothing removes txs from the
 * mempool (only an adopted block does) while ingest keeps adding them, so "growing" is the signature
 * of an ordinary gap. {@link #theProposedMempoolGrowingCorroborationDoesNotDiscriminate} measures it
 * on the producer's own gap distribution: it restores essentially the entire 110/day plateau. Against
 * the field measurement of ~1 watchdog-driven false action per day on the live producer, that is a
 * ~100× regression, and on a σ ≈ 0.0000855 producer with ~1 elected slot per 5-day epoch each
 * spurious shed/reconnect is a real risk to the one block the epoch has.
 *
 * <p><b>Where the fast path actually lives.</b> The RCA's own remedy — shipped as #28 — covers the
 * incident's exact state vector at <b>45 s</b>: busy, tip frozen, no peer ahead, fresh spares
 * reachable. Its action is an ADDITIVE re-diversifying top-up, never a shed and never a blunt
 * reconnect, so it is safe to run 5× more often than #23. Detection latency for the incident is
 * therefore 45 s, better than the 75 s the finding asks to restore, with a cheaper action. #23 remains
 * the late backstop the RCA explicitly asked it to be ("the fix should make the follow live
 * proactively … so #23 stays a backstop, not the primary recovery path").
 */
final class Regression_ADR08_liveness_incident_shape_coverage {

  /** leios and mainnet both run f = 0.05 on 1 s slots. */
  private static final double F = 0.05;

  /** The RCA's measured freeze. */
  private static final long INCIDENT_FREEZE_MILLIS = 305_000L;

  /** The live health-tick cadence. */
  private static final long TICK = 4_000L;

  /** Measured on the live producer over 28 552 adopted-block runs. */
  private static final double MEAN_GAP_SECONDS = 20.209;

  // ── the finding's arithmetic, pinned ───────────────────────────────────────

  /** The incident had no peer-ahead evidence at any point, so only the statistical arm can fire. */
  @Test
  void theIncidentHadNoPeerAheadEvidenceSoOnlyTheStatisticalArmApplies() {
    // Zero RollForwards ⇒ every candidate froze at our own tip height.
    assertFalse(
        MultiPeerFollower.peerAheadByHeight(1_000L, 1_000L),
        "candidate fragments frozen WITH our tip ⇒ no peer is ahead, for the whole event");
    assertFalse(
        MultiPeerFollower.livenessCorroborated(false, 200_000L, F),
        "200 s of the freeze is still below the blind-recovery bar");
    assertTrue(
        MultiPeerFollower.livenessCorroborated(false, 240_000L, F),
        "the statistical arm clears at 240 s: 12 expected blocks, zero adopted");
    assertTrue(
        240_000L < INCIDENT_FREEZE_MILLIS,
        "…which is inside the recorded 305 s freeze, ~65 s before it ended on its own");
  }

  /** #28 covers the incident's state vector at 45 s, five times sooner, with an additive action. */
  @Test
  void deliveryDroughtCoversTheIncidentShapeAtFortyFiveSeconds() {
    // The dump's state: 2 peers connected, mempool ~4 348 tx, no peer ahead, spares reachable
    // (the follow had collapsed from 6-8 peers to 2, so spares existed to reach for).
    assertTrue(
        MultiPeerFollower.deliveryDroughtWhileBusy(true, true, false, 4),
        "busy + connected + no-peer-ahead + spares ⇒ the #28 gate holds on the incident's shape");
    assertTrue(
        MultiPeerFollower.STALL_DELIVERY_DROUGHT_MILLIS
            < MultiPeerFollower.LIVENESS_STALL_WINDOW_MILLIS,
        "and it looks BEFORE #23's shed window, so the cheap action runs first");

    FollowStallWatchdog wd =
        new FollowStallWatchdog(MultiPeerFollower.STALL_DELIVERY_DROUGHT_MILLIS, 7L, 0L);
    boolean firedByFortyFiveIsh = false;
    for (long now = TICK; now <= 48_000; now += TICK) {
      if (wd.stalled(7L, true, now)) {
        firedByFortyFiveIsh = true;
        break;
      }
    }
    assertTrue(
        firedByFortyFiveIsh,
        "the incident's shape re-diversifies the follow within ~45 s — better than the 75 s the"
            + " finding asks to restore, and with an additive top-up rather than a shed");
  }

  /** A quiet net cannot reach the #28 gate either: no spares to reach for ⇒ no action. */
  @Test
  void aQuietNetWithNoSparesTakesNoActionAtAll() {
    assertFalse(
        MultiPeerFollower.deliveryDroughtWhileBusy(true, true, false, 0),
        "nothing to re-diversify to ⇒ the gate stays shut (the genuinely-thin-supply case)");
    assertFalse(
        MultiPeerFollower.deliveryDroughtWhileBusy(true, false, false, 4),
        "an empty mempool is a quiet net, not a drought");
  }

  // ── the rejected remedy, measured ──────────────────────────────────────────

  /**
   * THE REASON THE REPORT'S REMEDY IS NOT IMPLEMENTED. "Mempool non-empty AND growing while the tip is
   * frozen" is presented as a signature that "cannot occur on an ordinary gap". It occurs on every
   * ordinary gap: only an adopted block removes txs from the mempool, and ingest never stops. Replayed
   * against the producer's own measured gap distribution with a modest 2 tx/s ingest, the predicate is
   * true at essentially every window crossing, so it restores the 110/day plateau the 2026-08-12 gate
   * was built to remove.
   */
  @Test
  @Timeout(60)
  void theProposedMempoolGrowingCorroborationDoesNotDiscriminate() {
    long dayMillis = 86_400_000L;
    Random rng = new Random(20_260_818L);
    double txPerSecond = 2.0; // conservative: mainnet runs higher
    int txPerBlock = 40;

    LivenessWatchdog proposed = new LivenessWatchdog(75_000L, 0L, 0L);
    LivenessWatchdog shipped = new LivenessWatchdog(75_000L, 0L, 0L);
    long adopted = 0;
    long nextBlockAt = (long) (-Math.log(1 - rng.nextDouble()) * MEAN_GAP_SECONDS * 1000.0);
    int mempool = 500;
    int prevMempool = 500;
    int proposedFires = 0;
    int shippedFires = 0;
    int growingWhileFrozen = 0;
    int frozenTicks = 0;

    for (long now = 0; now <= dayMillis; now += TICK) {
      boolean adoptedThisTick = now >= nextBlockAt;
      if (adoptedThisTick) {
        adopted++;
        mempool = Math.max(0, mempool - txPerBlock);
        nextBlockAt = now + (long) (-Math.log(1 - rng.nextDouble()) * MEAN_GAP_SECONDS * 1000.0);
      }
      mempool += (int) (txPerSecond * (TICK / 1000.0)); // ingest never stops
      boolean busy = mempool > 0;
      boolean growing = mempool > prevMempool;
      prevMempool = mempool;
      // The corroboration is only ever consulted while the tip is FROZEN — a tick that adopts resets
      // the window before any gate is read. So that is the population the predicate must discriminate.
      if (!adoptedThisTick) {
        frozenTicks++;
        if (busy && growing) {
          growingWhileFrozen++;
        }
      }
      // The proposed third corroboration: busy AND growing while the tip is frozen.
      if (proposed.stalled(adopted, busy, busy && growing, now)) {
        proposedFires++;
      }
      // The shipped gate: no peer ahead for the whole run (a quiet net produces no lead), so only
      // the statistical arm can fire.
      if (shipped.stalled(
          adopted, busy, MultiPeerFollower.livenessCorroborated(false, shipped.stalledForMillis(now), F), now)) {
        shippedFires++;
      }
    }

    assertEquals(
        frozenTicks,
        growingWhileFrozen,
        "\"busy AND growing\" is true on EVERY tick where the tip is frozen ("
            + growingWhileFrozen
            + "/"
            + frozenTicks
            + ") — it is the signature of an ordinary gap, so it discriminates nothing");
    assertTrue(
        proposedFires > 90,
        "the proposed corroboration restores the measured 93-102/day plateau, got "
            + proposedFires
            + "/day");
    assertTrue(
        shippedFires <= 1,
        "the shipped gate stays at ~0.03/day (one per ~34 days), got " + shippedFires);
    assertTrue(
        proposedFires > 50 * Math.max(1, shippedFires),
        "…i.e. adopting the recommendation is a ~100× false-positive regression ("
            + proposedFires
            + " vs "
            + shippedFires
            + ")");
  }

  /** No elapsed-time threshold is both fast enough for the incident and quiet enough to ship. */
  @Test
  void noBareThresholdSatisfiesBothConstraints() {
    // Expected fires/day for a bare timer T with a permanently non-empty mempool: Σ⌊gap/T⌋ over the
    // day, which for an exponential gap distribution is gaps/day × e^(−T/mean) / (1 − e^(−T/mean)).
    double gapsPerDay = 86_400.0 / MEAN_GAP_SECONDS;
    for (long t : new long[] {75_000L, 150_000L, 170_000L}) {
      double p = Math.exp(-(t / 1000.0) / MEAN_GAP_SECONDS);
      double firesPerDay = gapsPerDay * p / (1 - p);
      if (t == 75_000L) {
        assertTrue(firesPerDay > 90.0, "a 75 s bare timer fires ~110/day, got " + firesPerDay);
      }
      if (t == 170_000L) {
        assertTrue(
            firesPerDay < 3.0,
            "…and only ~170 s buys ~1/day — a threshold, not a detector: " + firesPerDay);
      }
    }
  }
}
