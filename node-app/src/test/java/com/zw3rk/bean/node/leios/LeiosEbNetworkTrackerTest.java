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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.forge.ForgeEbAdaptive;
import com.zw3rk.bean.node.forge.ForgeEbNetworkStats;
import com.zw3rk.bean.node.leios.LeiosEbAdaptiveTracker.Child;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** The all-EBs network estimator fed by the tracker: other pools' EBs, outcomes, freshness. */
class LeiosEbNetworkTrackerTest {

  private static final long CAP = 2000;
  private static final long ANNOUNCE = 1000;
  private static final long DEADLINE = ANNOUNCE + 7;
  private static final long GAP = 10;
  private static final long EVAL = DEADLINE + GAP;
  private static final long ONSET_MS = ANNOUNCE * 1000;
  private static final long CHILD = ANNOUNCE + 12;

  private final AtomicLong wall = new AtomicLong(ONSET_MS + 20_000);
  private final AtomicReference<LeiosEbAdaptiveTracker.Tally> tally =
      new AtomicReference<>(new LeiosEbAdaptiveTracker.Tally(40, 0.60, 0.75));
  private final AtomicBoolean epochOk = new AtomicBoolean(true);
  private final Map<String, Child> children = new HashMap<>();
  private final Map<String, LeiosEbAdaptiveTracker.Size> sizes = new HashMap<>();
  private final ForgeEbAdaptive controller;
  private final ForgeEbNetworkStats stats;
  private final LeiosEbAdaptiveTracker tracker;

  LeiosEbNetworkTrackerTest() {
    Map<String, String> props = new HashMap<>();
    props.put(ForgeEbAdaptive.MODE_PROPERTY, "shadow");
    props.put("cardano.bean.forge.ebNetwork.calibMin", "5");
    props.put("cardano.bean.forge.ebNetwork.steer", "shadow");
    controller =
        new ForgeEbAdaptive(
            ForgeEbAdaptive.Config.fromProperties(props::get, CAP, 0), null, () -> CAP);
    stats =
        new ForgeEbNetworkStats(
            ForgeEbNetworkStats.Config.fromProperties(props::get), null, wall::get);
    tracker =
        new LeiosEbAdaptiveTracker(
            controller,
            rb -> Optional.of(tally.get()),
            new LeiosEbAdaptiveTracker.Window() {
              @Override
              public long deadlineSlot(long announceSlot) {
                return announceSlot + 7;
              }

              @Override
              public long certificationGap(long announceSlot) {
                return GAP;
              }

              @Override
              public boolean mayCertify(long announceSlot, long childSlot) {
                return childSlot - announceSlot >= GAP && epochOk.get();
              }
            },
            slot -> slot * 1000,
            rb -> true,
            rb -> Optional.ofNullable(children.get(hex(rb))),
            () -> CAP,
            stats,
            rb -> {
              if (hex(rb).equals(throwingSizeProbeFor)) {
                throw new IllegalStateException("probe boom");
              }
              return Optional.ofNullable(sizes.get(hex(rb)));
            },
            wall::get);
  }

  private volatile String throwingSizeProbeFor;

  private static String hex(byte[] h) {
    return HexFormat.of().formatHex(h);
  }

  private static byte[] h(int b) {
    byte[] x = new byte[32];
    x[0] = (byte) b;
    return x;
  }

  /** Another pool's EB announced by rb h(i): 1200 txs, votes arriving {@code arrivalMs} in. */
  private void otherEb(int i, long arrivalMs, int votes, boolean certifiedInChild) {
    sizes.put(hex(h(i)), new LeiosEbAdaptiveTracker.Size(1200, 1_000_000));
    tracker.noteAnnounced(h(i), ANNOUNCE, h(100 + i));
    for (int v = 0; v < votes; v++) {
      tracker.noteVote(h(i), ONSET_MS + arrivalMs);
    }
    children.put(hex(h(i)), new Child(CHILD, h(200 + i)));
    if (certifiedInChild) {
      tracker.noteCertified(h(i), CHILD, h(200 + i));
    }
  }

  private long round;

  /** One more tick, past the window and the certification gap (it snapshots and decides). */
  private void decide() {
    tracker.tick(EVAL + (++round));
  }

  private ForgeEbNetworkStats.BucketStat bucket() {
    return stats.txStats().get(2); // 1000-1500
  }

  @Test
  void anotherPoolsCertifiedEbIsRecordedWithSizeAndArrivalButNeverFedToTheController() {
    otherEb(1, 4000, 30, true);
    assertTrue(tracker.follows(h(1)), "votes on it are noted");
    decide();
    assertEquals(1, bucket().certified(), 1e-9);
    assertEquals(4000, bucket().p90Ms());
    assertEquals(0, controller.evaluated(), "only our own EBs teach the controller");
    assertEquals(0, tracker.pendingCount());
    assertTrue(stats.summaryLine().contains("all=[cert=1 "), stats.summaryLine());
  }

  /** Five certified EBs at bean's tally 0.60 of tau 0.75: calibration 0.80 (bean undercounts). */
  private void calibrate() {
    tally.set(new LeiosEbAdaptiveTracker.Tally(40, 0.60, 0.75));
    for (int i = 1; i <= 5; i++) {
      otherEb(i, 3000, 30, true);
    }
    decide();
    assertEquals(0.8, stats.calibration(), 1e-9);
  }

  @Test
  void aMissFarBelowTheCalibratedShareIsATallyMiss() {
    calibrate();
    tally.set(new LeiosEbAdaptiveTracker.Tally(40, 0.30, 0.75)); // 0.4 of tau < 0.8
    otherEb(11, 3000, 30, false);
    decide();
    ForgeEbNetworkStats.BucketStat b = bucket();
    assertEquals(1, b.tallyBelowTau(), 1e-9);
    assertEquals(5.0 / 6.0, b.certRate(), 1e-9);
    assertEquals(5.0 / 6.0, b.steerRate(), 1e-9);
  }

  @Test
  void notEmbeddedIsKeptApartFromTheTallyMissRate() {
    calibrate();
    // 0.70 is 0.93 of tau, above a typical certified EB's 0.80: the votes sufficed, nobody
    // embedded.
    tally.set(new LeiosEbAdaptiveTracker.Tally(40, 0.70, 0.75));
    otherEb(10, 3000, 30, false);
    decide();
    ForgeEbNetworkStats.BucketStat b = bucket();
    assertEquals(1, b.notEmbeddedCalibrated(), 1e-9, "suggested by the calibration only");
    assertEquals(0, b.tallyBelowTau(), 1e-9);
    assertEquals(1.0, b.certRate(), 1e-9, "the diagnostic rate leaves it out");
    assertEquals(5.0 / 6.0, b.steerRate(), 1e-9, "steering counts an unproven one as a miss");
  }

  @Test
  void aMissBeforeAnyCalibrationIsCountedNotSampled() {
    tally.set(new LeiosEbAdaptiveTracker.Tally(40, 0.20, 0.75));
    otherEb(1, 3000, 30, false);
    decide();
    assertEquals(0, bucket().count(), 1e-9);
    assertTrue(stats.summaryLine().contains("all=[cert=0 below-tau=0 not-embedded=0 not-embedded-cal=0 uncal=1]"), stats.summaryLine());
  }

  @Test
  void aChildWeForgedIsNotEmbeddedOnlyWhenOurTallyReachedTau() {
    // Bean's tally 0.20: bean heard too few votes to say anything. Uncalibrated: counted only.
    tally.set(new LeiosEbAdaptiveTracker.Tally(40, 0.20, 0.75));
    otherEb(30, 3000, 30, false);
    tracker.noteForged(h(230), CHILD);
    decide();
    assertEquals(0, bucket().notEmbedded(), 1e-9);
    assertEquals(0, bucket().count(), 1e-9);

    // Calibrated, a forged child with a tally far below tau is a tally miss, not a decline.
    calibrate();
    tally.set(new LeiosEbAdaptiveTracker.Tally(40, 0.30, 0.75));
    otherEb(21, 3000, 30, false);
    tracker.noteForged(h(221), CHILD);
    decide();
    assertEquals(1, bucket().tallyBelowTau(), 1e-9);
    assertEquals(0, bucket().notEmbedded(), 1e-9);

    // Our tally reached tau and we still embedded nothing: proven not-embedded.
    tally.set(new LeiosEbAdaptiveTracker.Tally(70, 0.80, 0.75));
    otherEb(22, 3000, 30, false);
    tracker.noteForged(h(222), CHILD);
    decide();
    assertEquals(1, bucket().notEmbedded(), 1e-9);
  }

  @Test
  void aTallyThatReachedTauIsNotEmbeddedWithoutCalibration() {
    tally.set(new LeiosEbAdaptiveTracker.Tally(70, 0.80, 0.75));
    otherEb(1, 3000, 30, false);
    decide();
    assertEquals(1, bucket().notEmbedded(), 1e-9);
  }

  @Test
  void aChildThatCouldNotCertifyTeachesNothing() {
    otherEb(1, 3000, 30, false);
    children.put(hex(h(1)), new Child(ANNOUNCE + 4, h(201))); // gap 4 < 10
    decide();
    assertEquals(0, bucket().count(), 1e-9);
    assertEquals(1, tracker.netSkippedCount());
  }

  @Test
  void anEbWhoseClosureWeNeverHeldCountsForCalibrationButHasNoBucket() {
    otherEb(1, 3000, 30, true);
    sizes.clear();
    decide();
    for (int i = 0; i < 17; i++) {
      assertEquals(0, stats.txStats().get(i).count(), 1e-9);
    }
    assertTrue(stats.summaryLine().contains("unsized=[cert=1 "), stats.summaryLine());
  }

  @Test
  void aClosureThatArrivesJustBeforeTheDecisionStillSizesTheEb() {
    otherEb(1, 3000, 30, true);
    sizes.clear();
    tracker.tick(DEADLINE + 1); // snapshot; no closure yet
    sizes.put(hex(h(1)), new LeiosEbAdaptiveTracker.Size(1200, 1_000_000));
    tracker.tick(EVAL + 1); // the decision tick asks once more
    assertEquals(1, bucket().certified(), 1e-9);
  }

  @Test
  void aStaleAnnouncementAndARedeliveredOneAreNotFollowed() {
    wall.set(ONSET_MS + 11 * 60_000); // 11 min after the onset > freshMs 10 min
    otherEb(1, 3000, 30, true);
    assertTrue(!tracker.follows(h(1)), "a catch-up replay is not followed");
    wall.set(ONSET_MS + 20_000);
    otherEb(2, 3000, 30, true);
    decide();
    assertEquals(1, bucket().certified(), 1e-9);
    tracker.noteAnnounced(h(2), ANNOUNCE, h(102)); // delivered again after the decision
    assertTrue(!tracker.follows(h(2)));
  }

  @Test
  void aVoteOnAFollowedRbIsTimedFromTheOnset() {
    otherEb(1, 5500, 10, true);
    decide();
    assertEquals(5500, bucket().p90Ms());
  }

  @Test
  void ownEbsFeedBothTheControllerAndTheEstimator() {
    tally.set(new LeiosEbAdaptiveTracker.Tally(40, 0.20, 0.75));
    tracker.noteOwnEb(h(101), (int) CAP, CAP * 800);
    tracker.noteAnnounced(h(1), ANNOUNCE, h(101));
    for (int v = 0; v < 20; v++) {
      tracker.noteVote(h(1), ONSET_MS + 3000);
    }
    children.put(hex(h(1)), new Child(CHILD, h(201)));
    decide();
    assertEquals(1, controller.evaluated());
    assertEquals(1000, controller.wouldTxs(), "an own miss still cuts at once");
    assertEquals(0, stats.txStats().get(4).count(), 1e-9, "uncalibrated: counted, not sampled");
    assertTrue(
        stats.summaryLine().contains("own=[cert=0 below-tau=0 not-embedded=0 not-embedded-cal=0 uncal=1]"),
        stats.summaryLine());
  }

  @Test
  void anAnnouncementObservedBeforeTheAppendCallbackIsStillOurs() {
    tracker.noteAnnounced(h(1), ANNOUNCE, h(101)); // followed as another pool's, for now
    tracker.noteVote(h(1), ONSET_MS + 2000);
    tracker.noteOwnEb(h(101), (int) CAP, CAP * 800); // then the append callback runs
    assertTrue(tracker.follows(h(1)));
    children.put(hex(h(1)), new Child(CHILD, h(201)));
    tracker.noteCertified(h(1), CHILD, h(201));
    decide();
    assertEquals(1, controller.evaluated(), "the merged entry is ours");
  }

  @Test
  void theFollowedSetIsBounded() {
    for (int i = 0; i < LeiosEbAdaptiveTracker.MAX_PENDING + 50; i++) {
      byte[] rb = new byte[32];
      rb[0] = (byte) (i & 0xff);
      rb[1] = (byte) (i >> 8);
      byte[] eb = new byte[32];
      eb[0] = (byte) (i & 0xff);
      eb[1] = (byte) (i >> 8);
      eb[2] = 1;
      tracker.noteAnnounced(rb, ANNOUNCE, eb);
    }
    assertEquals(LeiosEbAdaptiveTracker.MAX_PENDING, tracker.pendingCount());
  }

  @Test
  void aRaiseGoalAloneNeverLowersTheWouldCapOnTheTick() {
    // 1000-1500 passes: the raise goal is 1500, but nothing has failed, so no ceiling. The
    // would-cap (2000) is NOT pulled down to the goal: sizes above it are untested, not unsafe.
    for (int i = 1; i <= 25; i++) {
      stats.record(ForgeEbNetworkStats.Kind.CERTIFIED, 1200, 1_000_000, 0.8, 2000, 3000);
    }
    otherEb(1, 3000, 30, true);
    decide();
    assertEquals(1500, controller.netTarget().raiseTxs());
    assertEquals(Long.MAX_VALUE, controller.netTarget().ceilTxs());
    assertEquals(1_048_576, controller.netTarget().raiseBytes());
    assertEquals(CAP, controller.wouldTxs());
    assertEquals(CAP, controller.appliedTxs(), "shadow: the forge still uses the fixed cap");
  }

  @Test
  void aFailingBucketBecomesACeilingTheWouldCapComesDownTo() {
    for (int i = 1; i <= 25; i++) {
      stats.record(ForgeEbNetworkStats.Kind.CERTIFIED, 1200, 1_000_000, 0.8, 2000, 3000);
    }
    for (int i = 1; i <= 10; i++) {
      stats.record(ForgeEbNetworkStats.Kind.CERTIFIED, 1700, 1_400_000, 0.8, 2000, 3000);
    }
    for (int i = 1; i <= 15; i++) {
      stats.record(ForgeEbNetworkStats.Kind.TALLY_BELOW_TAU, 1700, 1_400_000, 0.1, 2000, 3000);
    }
    otherEb(1, 3000, 30, true);
    decide();
    assertEquals(1500, controller.netTarget().raiseTxs());
    assertEquals(1500, controller.netTarget().ceilTxs());
    assertEquals(1500, controller.wouldTxs(), "never above the failing bucket's lower edge");
    assertEquals(CAP, controller.appliedTxs(), "shadow: the forge still uses the fixed cap");
  }

  @Test
  void steeringDefaultsToOffSoTheTargetOnlyReports() {
    Map<String, String> props = new HashMap<>();
    props.put(ForgeEbAdaptive.MODE_PROPERTY, "shadow");
    ForgeEbAdaptive off =
        new ForgeEbAdaptive(
            ForgeEbAdaptive.Config.fromProperties(props::get, CAP, 0), null, () -> CAP);
    new LeiosEbAdaptiveTracker(
        off,
        rb -> Optional.of(tally.get()),
        new LeiosEbAdaptiveTracker.Window() {
          public long deadlineSlot(long a) {
            return a + 7;
          }

          public long certificationGap(long a) {
            return GAP;
          }

          public boolean mayCertify(long a, long c) {
            return true;
          }
        },
        slot -> slot * 1000,
        rb -> true,
        rb -> Optional.empty(),
        () -> CAP,
        new ForgeEbNetworkStats(ForgeEbNetworkStats.Config.fromProperties(props::get), null, wall::get),
        rb -> Optional.empty(),
        wall::get);
    off.onNetworkReview(new ForgeEbAdaptive.NetTarget(0, 1000, 0, Long.MAX_VALUE), wall.get());
    assertEquals(CAP, off.wouldTxs(), "steer defaults to off");
  }

  // AD43: a throwing probe costs one EB one tick; the other EBs are still decided (+), the
  // failure is counted (-), and the throwing EB itself recovers once the probe heals (regression).
  @Test
  void ad43ThrowingProbeDoesNotAbortTheTickForOtherEbs() {
    otherEb(1, 4000, 30, true);
    otherEb(2, 4000, 30, true);
    throwingSizeProbeFor = hex(h(1));
    decide();
    assertTrue(tracker.probeFailureCount() >= 1, "the failure is counted");
    assertEquals(1, bucket().certified(), 1e-9, "EB 2 decided despite EB 1's probe throwing");
    assertEquals(1, tracker.pendingCount(), "EB 1 stays pending");
    throwingSizeProbeFor = null;
    decide();
    assertEquals(2, bucket().certified(), 1e-9, "EB 1 decided once the probe heals");
    assertEquals(0, tracker.pendingCount());
  }

  // AD42 (+): the carry-over keeps the votes seen before our own EB's append callback.
  @Test
  void ad42CarryOverKeepsEarlierVotes() {
    otherEb(1, 4000, 3, false);
    tracker.noteOwnEb(h(101), (int) CAP, CAP * 800);
    assertEquals(3, tracker.voteSamples(h(1)));
    tracker.noteVote(h(1), ONSET_MS + 1000);
    assertEquals(4, tracker.voteSamples(h(1)), "later votes land on the replacement entry");
  }

  // AD42 (-/regression): votes racing the carry-over are never lost.
  @Test
  void ad42ConcurrentVotesAreNotLostAcrossTheCarryOver() throws Exception {
    for (int round = 0; round < 200; round++) {
      byte[] rb2 = new byte[32];
      rb2[0] = 10;
      rb2[1] = (byte) (round + 1);
      byte[] eb2 = new byte[32];
      eb2[0] = 11;
      eb2[1] = (byte) (round + 1);
      sizes.put(hex(rb2), new LeiosEbAdaptiveTracker.Size(1200, 1_000_000));
      tracker.noteAnnounced(rb2, ANNOUNCE, eb2);
      int votes = 200;
      java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
      Thread voter =
          new Thread(
              () -> {
                try {
                  go.await();
                } catch (InterruptedException e) {
                  return;
                }
                for (int v = 0; v < votes; v++) {
                  tracker.noteVote(rb2, ONSET_MS + 100);
                }
              });
      voter.start();
      go.countDown();
      tracker.noteOwnEb(eb2, (int) CAP, CAP * 800);
      voter.join();
      assertEquals(votes, tracker.voteSamples(rb2), "round " + round + ": no vote lost");
    }
  }
}
