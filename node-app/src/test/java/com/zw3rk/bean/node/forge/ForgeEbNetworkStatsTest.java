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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.forge.ForgeEbAdaptive.Mode;
import com.zw3rk.bean.node.forge.ForgeEbAdaptive.NetSteer;
import com.zw3rk.bean.node.forge.ForgeEbAdaptive.NetTarget;
import com.zw3rk.bean.node.forge.ForgeEbAdaptive.Steer;
import com.zw3rk.bean.node.forge.ForgeEbAdaptive.Outcome;
import com.zw3rk.bean.node.forge.ForgeEbNetworkStats.Kind;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The network estimator's statistics, calibration and target, and how the controller follows it. */
class ForgeEbNetworkStatsTest {

  private static final long HOUR = 3_600_000L;

  // Two hours past the wall clock, so an apply controller built now (its cooldown starts at the
  // real time) is already cooled down when the tests read this clock.
  private final AtomicLong clock = new AtomicLong(System.currentTimeMillis() + 2 * HOUR);

  private ForgeEbNetworkStats stats(Path state) {
    Map<String, String> props = new HashMap<>();
    props.put("cardano.bean.forge.ebNetwork.calibMin", "5");
    return new ForgeEbNetworkStats(
        ForgeEbNetworkStats.Config.fromProperties(props::get), state, clock::get);
  }

  /** {@code n} EBs of {@code txs} transactions (1000 B each) of one kind, p90 arrival given. */
  private static void add(ForgeEbNetworkStats s, Kind k, int n, long txs, long p90Ms, double r) {
    for (int i = 0; i < n; i++) {
      s.record(k, txs, txs * 1000, r, p90Ms / 2, p90Ms);
    }
  }

  @Test
  void bucketsCountAndDecayByHalfLife() {
    ForgeEbNetworkStats s = stats(null);
    add(s, Kind.CERTIFIED, 10, 1200, 3000, 1.0); // bucket 1000-1500
    ForgeEbNetworkStats.BucketStat b = s.txStats().get(2);
    assertEquals("1000-1500", b.label());
    assertEquals(10, b.count(), 1e-9);
    assertEquals(3000, b.p90Ms());
    clock.addAndGet(6 * HOUR); // one default half-life
    assertEquals(5, s.txStats().get(2).count(), 1e-6);
    clock.addAndGet(6 * HOUR);
    assertEquals(2.5, s.txStats().get(2).count(), 1e-6);
    // The byte dimension buckets the closure bytes: 1.2 MB is 4.58 x 256 KiB, bucket 4.
    assertEquals("1024K-1280K", s.byteStats().get(4).label());
    assertTrue(s.byteStats().get(4).count() > 0);
    assertEquals("8000+", s.txStats().get(16).label());
    assertEquals("4096K+", s.byteStats().get(16).label());
  }

  @Test
  void notEmbeddedIsNotCountedAsATallyMiss() {
    ForgeEbNetworkStats s = stats(null);
    add(s, Kind.CERTIFIED, 25, 600, 3000, 1.0);
    add(s, Kind.NOT_EMBEDDED, 30, 600, 3000, 1.0);
    ForgeEbNetworkStats.BucketStat b = s.txStats().get(1);
    assertEquals(1.0, b.certRate(), 1e-9, "certified / (certified + below-tau)");
    assertEquals(25.0 / 55.0, b.embedRate(), 1e-9, "certified / (certified + not-embedded)");
    assertEquals(0, b.tallyBelowTau(), 1e-9);
    assertEquals(55, b.count(), 1e-9);
  }

  @Test
  void calibrationIsTheDecayedMedianOfTallyOverTauOfCertifiedEbs() {
    ForgeEbNetworkStats s = stats(null);
    add(s, Kind.CERTIFIED, 4, 600, 3000, 0.9);
    assertTrue(Double.isNaN(s.calibration()), "four samples are under calibMin 5");
    assertEquals(Kind.UNCALIBRATED, s.classifyMiss(0.3));
    add(s, Kind.CERTIFIED, 3, 600, 3000, 0.7);
    assertEquals(0.9, s.calibration(), 1e-9, "weighted median of 4 x 0.9 and 3 x 0.7");
    // A non-certified EB with at least a typical certified share of tau: the votes sufficed.
    assertEquals(Kind.NOT_EMBEDDED_CALIBRATED, s.classifyMiss(0.95));
    assertEquals(Kind.TALLY_BELOW_TAU, s.classifyMiss(0.5));
    // Old samples decay; fresh low ones take the median down.
    clock.addAndGet(12 * HOUR);
    add(s, Kind.CERTIFIED, 7, 600, 3000, 0.6);
    assertEquals(0.6, s.calibration(), 1e-9);
  }

  @Test
  void anUncalibratedMissIsCountedButNeverSampled() {
    ForgeEbNetworkStats s = stats(null);
    s.record(Kind.UNCALIBRATED, 600, 600_000, 0.2, 1000, 2000);
    assertEquals(0, s.txStats().get(1).count(), 1e-9);
    assertTrue(s.summaryLine().contains("uncal=1"), s.summaryLine());
  }

  @Test
  void calibrationNeedsTwentySamplesByDefault() {
    assertEquals(20, ForgeEbNetworkStats.Config.fromProperties(k -> null).calibMin());
    assertEquals(Steer.OFF, ForgeEbNetworkStats.Config.fromProperties(k -> null).steer().mode());
  }

  @Test
  void noTargetWithoutEnoughSamples() {
    ForgeEbNetworkStats s = stats(null);
    add(s, Kind.CERTIFIED, 19, 600, 3000, 1.0); // 19 < minSamples 20
    assertEquals(NetTarget.NONE, s.computeTarget());
    add(s, Kind.CERTIFIED, 1, 600, 3000, 1.0);
    NetTarget t = s.computeTarget();
    assertEquals(1000, t.raiseTxs(), "the upper edge of the largest passing bucket");
    assertEquals(Long.MAX_VALUE, t.ceilTxs(), "nothing failed, so no ceiling");
    // 600 txs of 1000 B are 600,000 B: the third 256 KiB bucket, upper edge 3 x 262,144.
    assertEquals(786_432, t.raiseBytes());
  }

  @Test
  void aFailingBucketIsTheCeilingAndBucketsAboveItAreNotRaised() {
    ForgeEbNetworkStats s = stats(null);
    add(s, Kind.CERTIFIED, 25, 300, 2000, 1.0); // 0-500 passes
    add(s, Kind.CERTIFIED, 25, 700, 3000, 1.0); // 500-1000 passes
    NetTarget t = s.computeTarget();
    assertEquals(1000, t.raiseTxs());
    assertEquals(Long.MAX_VALUE, t.ceilTxs());
    add(s, Kind.CERTIFIED, 20, 1200, 3000, 1.0);
    add(s, Kind.TALLY_BELOW_TAU, 5, 1200, 3000, 0.1); // 1000-1500: 20/25 = 0.80 < 0.85 (sparse)
    add(s, Kind.CERTIFIED, 30, 2200, 3000, 1.0); // 2000-2500 looks good but is behind a fail
    t = s.computeTarget();
    assertEquals(1000, t.raiseTxs(), "raise goal: the largest passing bucket below the failure");
    assertEquals(1000, t.ceilTxs(), "ceiling: the failing bucket's lower edge");
  }

  @Test
  void aFailingFirstBucketIsACeilingAtZeroNotNoTarget() {
    ForgeEbNetworkStats s = stats(null);
    add(s, Kind.CERTIFIED, 10, 300, 2000, 1.0);
    add(s, Kind.TALLY_BELOW_TAU, 15, 300, 2000, 0.1);
    NetTarget t = s.computeTarget();
    assertEquals(0, t.ceilTxs(), "the controller floors a ceiling of zero");
    assertEquals(0, t.raiseTxs());
  }

  @Test
  void aSlowBucketFailsEvenWithEveryEbCertified() {
    ForgeEbNetworkStats s = stats(null);
    add(s, Kind.CERTIFIED, 25, 300, 2000, 1.0);
    add(s, Kind.CERTIFIED, 25, 700, 6500, 1.0); // p90 6.5 s > onset+6 s
    NetTarget t = s.computeTarget();
    assertEquals(500, t.raiseTxs());
    assertEquals(500, t.ceilTxs());
  }

  @Test
  void aSparseBucketBetweenTheThresholdsIsIndeterminate() {
    ForgeEbNetworkStats s = stats(null);
    add(s, Kind.CERTIFIED, 25, 300, 2000, 1.0);
    add(s, Kind.CERTIFIED, 22, 700, 2000, 1.0);
    add(s, Kind.TALLY_BELOW_TAU, 3, 700, 2000, 0.1); // 22/25 = 0.88: under 0.90, over 0.85
    NetTarget t = s.computeTarget();
    assertEquals(500, t.raiseTxs(), "not passing, so not raised to");
    assertEquals(Long.MAX_VALUE, t.ceilTxs(), "not failing either: no ceiling on one unlucky EB");
    // A dense bucket at 0.88 does fail.
    add(s, Kind.CERTIFIED, 66, 700, 2000, 1.0);
    add(s, Kind.TALLY_BELOW_TAU, 9, 700, 2000, 0.1); // 88/100 = 0.88 with 100 samples
    assertEquals(500, s.computeTarget().ceilTxs());
  }

  @Test
  void aCalibrationSplitNotEmbeddedCountsAsAMissForSteering() {
    ForgeEbNetworkStats s = stats(null);
    add(s, Kind.CERTIFIED, 20, 300, 2000, 1.0);
    add(s, Kind.NOT_EMBEDDED_CALIBRATED, 6, 300, 2000, 1.0);
    ForgeEbNetworkStats.BucketStat b = s.txStats().get(0);
    assertEquals(1.0, b.certRate(), 1e-9, "the diagnostic rate leaves it out");
    assertEquals(20.0 / 26.0, b.steerRate(), 1e-9, "the steering rate counts it");
    assertEquals(0, s.computeTarget().raiseTxs(), "0.77 does not pass");
    assertEquals(0, s.computeTarget().ceilTxs(), "and fails the first bucket");
  }

  @Test
  void anUnlikelyHighBucketWithNoDataIsNoCeiling() {
    ForgeEbNetworkStats s = stats(null);
    add(s, Kind.CERTIFIED, 25, 300, 2000, 1.0);
    add(s, Kind.CERTIFIED, 3, 800, 2000, 1.0); // too few: neither pass nor fail
    add(s, Kind.CERTIFIED, 25, 8500, 2000, 1.0);
    NetTarget t = s.computeTarget();
    assertEquals(Long.MAX_VALUE, t.raiseTxs());
    assertEquals(Long.MAX_VALUE, t.ceilTxs());
  }

  @Test
  void unsizedEbsAreReportedByKindWithTheirCertRate() {
    ForgeEbNetworkStats s = stats(null);
    s.record(Kind.CERTIFIED, -1, 0, 0.8, 1000, 2000, false);
    s.record(Kind.CERTIFIED, -1, 0, 0.8, 1000, 2000, false);
    s.record(Kind.TALLY_BELOW_TAU, -1, 0, 0.1, 1000, 2000, true);
    String line = s.summaryLine();
    assertTrue(line.contains("unsized=[cert=2 below-tau=1"), line);
    assertTrue(line.contains("unsized-cert-rate=67%"), line);
    assertTrue(line.contains("own=[cert=0 below-tau=1"), line);
  }

  @Test
  void ringsAreBounded() {
    ForgeEbNetworkStats s = stats(null);
    add(s, Kind.CERTIFIED, 5 * ForgeEbNetworkStats.MAX_SAMPLES, 600, 3000, 1.0);
    assertEquals(ForgeEbNetworkStats.MAX_SAMPLES, s.txStats().get(1).count(), 1e-9);
  }

  @Test
  void stateSurvivesARestart(@TempDir Path dir) {
    Path file = dir.resolve("net.properties");
    ForgeEbNetworkStats a = stats(file);
    add(a, Kind.CERTIFIED, 25, 600, 3000, 0.8);
    add(a, Kind.TALLY_BELOW_TAU, 2, 600, 7000, 0.1);
    a.flush();
    ForgeEbNetworkStats b = stats(file);
    assertEquals(a.txStats().get(1).count(), b.txStats().get(1).count(), 1e-9);
    assertEquals(a.byteStats().get(2).certRate(), b.byteStats().get(2).certRate(), 1e-9);
    assertEquals(0.8, b.calibration(), 1e-9);
  }

  // ---- the controller follows the target ------------------------------------------------

  private static ForgeEbAdaptive controller(Mode mode, Steer steer, long fixed, AtomicLong clock) {
    Map<String, String> props = new HashMap<>();
    props.put(ForgeEbAdaptive.MODE_PROPERTY, mode.name());
    ForgeEbAdaptive c =
        new ForgeEbAdaptive(
            ForgeEbAdaptive.Config.fromProperties(props::get, fixed, 0), null, () -> fixed);
    c.setNetSteer(new NetSteer(steer, 500, 512 * 1024, HOUR));
    c.setClock(clock::get);
    return c;
  }

  private static Outcome good(long cap) {
    return new Outcome("rb", (int) cap, cap * 800, cap, true, 0.85, 0.75, 50, 5000, 0);
  }

  @Test
  void theWouldCapRisesTowardTheRaiseGoalInBoundedStepsAndNeverPastIt() {
    ForgeEbAdaptive c = controller(Mode.APPLY, Steer.APPLY, 2000, clock);
    NetTarget t = NetTarget.goal(3200, 0);
    assertEquals(2500, c.onNetworkReview(t, clock.get()));
    assertEquals(3000, c.onNetworkReview(t, clock.get()));
    assertEquals(3200, c.onNetworkReview(t, clock.get()), "the last step stops at the goal");
    assertEquals(3200, c.onNetworkReview(t, clock.get()));
    // A goal below the cap never lowers it: only a ceiling does.
    assertEquals(3200, c.onNetworkReview(NetTarget.goal(1500, 0), clock.get()));
    // A ceiling takes the cap down at once, to the floor at most.
    assertEquals(
        1500, c.onNetworkReview(new NetTarget(0, 1500, 0, Long.MAX_VALUE), clock.get()));
    assertEquals(
        1000, c.onNetworkReview(new NetTarget(0, 0, 0, Long.MAX_VALUE), clock.get()), "floor");
    // No target: no movement.
    assertEquals(1000, c.onNetworkReview(NetTarget.NONE, clock.get()));
    // The ceiling bounds an unbounded top-bucket goal.
    ForgeEbAdaptive top = controller(Mode.APPLY, Steer.APPLY, 7900, clock);
    assertEquals(8000, top.onNetworkReview(NetTarget.goal(Long.MAX_VALUE, 0), clock.get()));
  }

  @Test
  void shadowRaisesStayWithinTheFixedCapPlusOneOwnStep() {
    ForgeEbAdaptive c = controller(Mode.SHADOW, Steer.SHADOW, 2000, clock);
    for (int i = 0; i < 6; i++) {
      c.onNetworkReview(NetTarget.goal(5000, 0), clock.get());
    }
    assertEquals(2250, c.wouldTxs(), "untested sizes above fixed + raiseTxs are not learned");
    assertEquals(2000, c.appliedTxs());
  }

  @Test
  void anOwnRaiseIsHeldAtTheCeilingButNotAtTheRaiseGoal() {
    ForgeEbAdaptive c = controller(Mode.SHADOW, Steer.SHADOW, 2000, clock);
    c.onNetworkReview(new NetTarget(0, 2100, 0, Long.MAX_VALUE), clock.get());
    ForgeEbAdaptive.Decision last = null;
    for (int i = 0; i < 5; i++) {
      last = c.onOutcome(good(2000));
    }
    assertEquals("raise", last.action());
    assertEquals(2100, c.wouldTxs(), "the own raise to 2250 is held at the ceiling");
    assertTrue(last.reason().endsWith(":net-capped"), last.reason());

    ForgeEbAdaptive d = controller(Mode.SHADOW, Steer.SHADOW, 2000, clock);
    d.onNetworkReview(NetTarget.goal(2000, 0), clock.get()); // the goal is where the net stops
    for (int i = 0; i < 5; i++) {
      last = d.onOutcome(good(2000));
    }
    assertEquals(2250, d.wouldTxs(), "our own evidence may go past the network's raise goal");
  }

  @Test
  void anOwnMissStillCutsBelowTheGoalAndTheNetworkWaitsOutTheCooldown() {
    ForgeEbAdaptive c = controller(Mode.APPLY, Steer.APPLY, 4000, clock);
    NetTarget t = NetTarget.goal(4000, 0);
    c.onNetworkReview(t, clock.get());
    assertEquals(4000, c.wouldTxs());
    Outcome miss = new Outcome("rb", 4000, 3_200_000, 4000, false, 0.5, 0.75, 50, 5000, 0);
    assertEquals("cut", c.onOutcome(miss).action());
    assertEquals(2000, c.wouldTxs(), "the own cut goes below the network goal");
    clock.addAndGet(HOUR / 2);
    assertEquals(2000, c.onNetworkReview(t, clock.get()), "still inside the cooldown");
    clock.addAndGet(HOUR / 2);
    assertEquals(2500, c.onNetworkReview(t, clock.get()), "after it the network steps back up");
  }

  @Test
  void steeringIsOffByDefaultAndStillReportsTheTarget() {
    ForgeEbAdaptive c = controller(Mode.SHADOW, Steer.OFF, 2000, clock);
    assertEquals(2000, c.onNetworkReview(NetTarget.goal(5000, 0), clock.get()));
    assertEquals(NetTarget.goal(5000, 0), c.netTarget(), "the target is still reported");
    assertEquals(
        2000, c.onNetworkReview(new NetTarget(0, 1200, 0, Long.MAX_VALUE), clock.get()));
  }

  @Test
  void shadowSteeringDoesNothingToAnApplyingController() {
    ForgeEbAdaptive c = controller(Mode.APPLY, Steer.SHADOW, 2000, clock);
    assertEquals(2000, c.onNetworkReview(NetTarget.goal(5000, 0), clock.get()));
    assertEquals(
        2000, c.onNetworkReview(new NetTarget(0, 1200, 0, Long.MAX_VALUE), clock.get()));
  }

  @Test
  void applyStartedFromShadowStateBeginsItsCooldown(@TempDir Path dir) {
    Path file = dir.resolve("adaptive.properties");
    Map<String, String> props = new HashMap<>();
    props.put(ForgeEbAdaptive.MODE_PROPERTY, "shadow");
    ForgeEbAdaptive shadow =
        new ForgeEbAdaptive(
            ForgeEbAdaptive.Config.fromProperties(props::get, 2000, 0), file, () -> 2000);
    for (int i = 0; i < 5; i++) {
      shadow.onOutcome(good(2000));
    }
    shadow.flush();
    props.put(ForgeEbAdaptive.MODE_PROPERTY, "apply");
    ForgeEbAdaptive apply =
        new ForgeEbAdaptive(
            ForgeEbAdaptive.Config.fromProperties(props::get, 2000, 0), file, () -> 2000);
    apply.setNetSteer(new NetSteer(Steer.APPLY, 500, 512 * 1024, HOUR));
    assertEquals(2000, apply.wouldTxs(), "apply starts at the fixed cap");
    assertEquals(
        2000,
        apply.onNetworkReview(NetTarget.goal(5000, 0), System.currentTimeMillis()),
        "the cooldown has just started: no network raise yet");
    apply.flush(); // quiescent @TempDir at teardown
  }

  @Test
  void theByteCapFollowsItsOwnGoalAndCeiling() {
    Map<String, String> props = new HashMap<>();
    props.put(ForgeEbAdaptive.MODE_PROPERTY, "shadow");
    ForgeEbAdaptive c =
        new ForgeEbAdaptive(
            ForgeEbAdaptive.Config.fromProperties(props::get, 2000, 1_000_000),
            null,
            () -> 2000);
    c.setNetSteer(new NetSteer(Steer.SHADOW, 500, 256 * 1024, HOUR));
    c.setClock(clock::get);
    c.onNetworkReview(new NetTarget(0, Long.MAX_VALUE, 1_200_000, Long.MAX_VALUE), clock.get());
    assertEquals(1_200_000, c.wouldBytes(), "one step would pass the goal: stops at it");
    c.onNetworkReview(new NetTarget(0, Long.MAX_VALUE, 0, 600_000), clock.get());
    assertEquals(600_000, c.wouldBytes());
  }

  @Test
  void shadowSteeringLeavesTheAppliedCapAtTheFixedCap() {
    ForgeEbAdaptive c = controller(Mode.SHADOW, Steer.SHADOW, 2000, clock);
    ForgeEbAdaptive.install(c);
    try {
      c.onNetworkReview(NetTarget.goal(5000, 0), clock.get());
      assertEquals(2250, c.wouldTxs());
      assertEquals(Mode.SHADOW, c.mode());
      assertEquals(2000, ForgeEbAdaptive.effectiveMaxTxs(2000), "shadow applies nothing");
      assertEquals(0, ForgeEbAdaptive.effectiveMaxBytes(0));
      assertEquals(2000, c.appliedTxs());
    } finally {
      ForgeEbAdaptive.install(null);
    }
  }

  @Test
  void bucketEdgesAreInclusiveSoACapAtAnEdgeStaysInsideItsBucket() {
    assertEquals(0, ForgeEbNetworkStats.bucketOf(500, 500));
    assertEquals(1, ForgeEbNetworkStats.bucketOf(501, 500));
    assertEquals(1, ForgeEbNetworkStats.bucketOf(1000, 500));
    assertEquals(2, ForgeEbNetworkStats.bucketOf(1001, 500));
    assertEquals(16, ForgeEbNetworkStats.bucketOf(8001, 500));
    ForgeEbNetworkStats s = stats(null);
    // Full EBs under a cap of exactly 1000 sit in the bucket whose upper edge is 1000: a failing
    // bucket above it (ceiling 1000) is never fed by them, and a raise goal of 1000 is exactly
    // what they have shown.
    add(s, Kind.CERTIFIED, 25, 1000, 3000, 1.0);
    add(s, Kind.TALLY_BELOW_TAU, 25, 1001, 3000, 0.1);
    NetTarget t = s.computeTarget();
    assertEquals(1000, t.raiseTxs());
    assertEquals(1000, t.ceilTxs());
    // Bytes the same: 262,144 B is bucket 0, one more byte is bucket 1.
    assertEquals(0, ForgeEbNetworkStats.bucketOf(262_144, ForgeEbNetworkStats.BYTE_WIDTH));
    assertEquals(1, ForgeEbNetworkStats.bucketOf(262_145, ForgeEbNetworkStats.BYTE_WIDTH));
  }

  @Test
  void anApplyControllerWithNoOrUnreadableStateStartsItsCooldown(@TempDir Path dir)
      throws Exception {
    Map<String, String> props = new HashMap<>();
    props.put(ForgeEbAdaptive.MODE_PROPERTY, "apply");
    long before = System.currentTimeMillis();
    ForgeEbAdaptive none =
        new ForgeEbAdaptive(
            ForgeEbAdaptive.Config.fromProperties(props::get, 2000, 0), null, () -> 2000);
    none.setNetSteer(new NetSteer(Steer.APPLY, 500, 512 * 1024, HOUR));
    assertEquals(2000, none.onNetworkReview(NetTarget.goal(5000, 0), before + 1000));

    Path bad = dir.resolve("bad.properties");
    // A malformed unicode escape makes Properties.load throw.
    java.nio.file.Files.writeString(bad, "would=\\uzzzz\n");
    ForgeEbAdaptive broken =
        new ForgeEbAdaptive(
            ForgeEbAdaptive.Config.fromProperties(props::get, 2000, 0), bad, () -> 2000);
    broken.setNetSteer(new NetSteer(Steer.APPLY, 500, 512 * 1024, HOUR));
    assertEquals(2000, broken.onNetworkReview(NetTarget.goal(5000, 0), before + 1000));
    assertEquals(
        2500,
        broken.onNetworkReview(NetTarget.goal(5000, 0), before + HOUR + 1000),
        "after the cooldown the network may raise");
    // The raise queued an async state write into @TempDir: let it land before JUnit deletes it.
    broken.flush();
  }

  @Test
  void prometheusNamesTheTargetGauges() {
    ForgeEbNetworkStats s = stats(null);
    add(s, Kind.CERTIFIED, 25, 600, 3000, 1.0);
    s.computeTarget();
    String text = s.prometheus();
    assertTrue(text.contains("bean_forge_eb_network_target_txs 1000"), text);
    assertTrue(text.contains("bean_forge_eb_network_target_bytes "), text);
    assertTrue(text.contains("bean_forge_eb_network_ceiling_txs -1"), text);
    String line = s.summaryLine();
    assertTrue(line.startsWith("📐 eb-network: buckets=[500-1000:25/100%/100%/3.0s/100%]"), line);
    assertTrue(line.contains("target=1000/maxtxs"), line);
  }
}
