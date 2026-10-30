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

  private final AtomicLong clock = new AtomicLong(1_000_000_000L);

  private ForgeEbNetworkStats stats(Path state) {
    Map<String, String> props = new HashMap<>();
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
    assertEquals(Kind.NOT_EMBEDDED, s.classifyMiss(0.95));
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
    assertTrue(s.summaryLine().contains("uncalibrated=1"), s.summaryLine());
  }

  @Test
  void noTargetWithoutEnoughSamples() {
    ForgeEbNetworkStats s = stats(null);
    add(s, Kind.CERTIFIED, 19, 600, 3000, 1.0); // 19 < minSamples 20
    assertEquals(NetTarget.NONE, s.computeTarget());
    add(s, Kind.CERTIFIED, 1, 600, 3000, 1.0);
    assertEquals(1000, s.computeTarget().txs(), "the upper edge of the largest passing bucket");
    // 600 txs of 1000 B are 600,000 B: the third 256 KiB bucket, upper edge 3 x 262,144.
    assertEquals(786_432, s.computeTarget().bytes());
  }

  @Test
  void aFailingBucketCapsTheTargetEvenWhenALargerOneLooksGood() {
    ForgeEbNetworkStats s = stats(null);
    add(s, Kind.CERTIFIED, 25, 300, 2000, 1.0); // 0-500 passes
    add(s, Kind.CERTIFIED, 25, 700, 3000, 1.0); // 500-1000 passes
    assertEquals(1000, s.computeTarget().txs());
    add(s, Kind.CERTIFIED, 20, 1200, 3000, 1.0);
    add(s, Kind.TALLY_BELOW_TAU, 5, 1200, 3000, 0.1); // 1000-1500: 20/25 = 0.80 < 0.90
    add(s, Kind.CERTIFIED, 30, 2200, 3000, 1.0); // 2000-2500 looks good but is behind a fail
    assertEquals(1000, s.computeTarget().txs(), "the failing bucket caps the target");
  }

  @Test
  void aSlowBucketFailsEvenWithEveryEbCertified() {
    ForgeEbNetworkStats s = stats(null);
    add(s, Kind.CERTIFIED, 25, 300, 2000, 1.0);
    add(s, Kind.CERTIFIED, 25, 700, 6500, 1.0); // p90 6.5 s > onset+6 s
    assertEquals(500, s.computeTarget().txs());
  }

  @Test
  void anUnsampledGapDoesNotCapAndTheOpenTopBucketHasNoEdge() {
    ForgeEbNetworkStats s = stats(null);
    add(s, Kind.CERTIFIED, 25, 300, 2000, 1.0);
    add(s, Kind.CERTIFIED, 3, 800, 2000, 1.0); // too few: neither pass nor fail
    add(s, Kind.CERTIFIED, 25, 8500, 2000, 1.0);
    assertEquals(Long.MAX_VALUE, s.computeTarget().txs());
    assertEquals("max", s.computeTarget().text().split("txs")[0]);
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

  private static ForgeEbAdaptive controller(long fixed, AtomicLong clock) {
    Map<String, String> props = new HashMap<>();
    props.put(ForgeEbAdaptive.MODE_PROPERTY, "shadow");
    ForgeEbAdaptive c =
        new ForgeEbAdaptive(
            ForgeEbAdaptive.Config.fromProperties(props::get, fixed, 0), null, () -> fixed);
    c.setNetSteer(new NetSteer(true, 500, 512 * 1024, HOUR));
    c.setClock(clock::get);
    return c;
  }

  private static Outcome good(long cap) {
    return new Outcome("rb", (int) cap, cap * 800, cap, true, 0.85, 0.75, 50, 5000, 0);
  }

  @Test
  void theWouldCapMovesTowardTheTargetInBoundedStepsAndNeverAboveIt() {
    ForgeEbAdaptive c = controller(2000, clock);
    NetTarget t = new NetTarget(3200, 0);
    assertEquals(2500, c.onNetworkReview(t, clock.get()));
    assertEquals(3000, c.onNetworkReview(t, clock.get()));
    assertEquals(3200, c.onNetworkReview(t, clock.get()), "the last step stops at the target");
    assertEquals(3200, c.onNetworkReview(t, clock.get()));
    // A target that falls takes the cap down at once.
    assertEquals(1500, c.onNetworkReview(new NetTarget(1500, 0), clock.get()));
    // No target: no movement.
    assertEquals(1500, c.onNetworkReview(NetTarget.NONE, clock.get()));
    // The ceiling bounds an unbounded top-bucket target.
    ForgeEbAdaptive top = controller(7900, clock);
    assertEquals(8000, top.onNetworkReview(new NetTarget(Long.MAX_VALUE, 0), clock.get()));
    assertEquals(8000, top.onNetworkReview(new NetTarget(Long.MAX_VALUE, 0), clock.get()));
  }

  @Test
  void anOwnRaiseNeverGoesAboveTheTarget() {
    ForgeEbAdaptive c = controller(2000, clock);
    c.onNetworkReview(new NetTarget(2100, 0), clock.get()); // 2000 -> 2100
    assertEquals(2100, c.wouldTxs());
    ForgeEbAdaptive d = controller(2000, clock);
    d.onNetworkReview(new NetTarget(2000, 0), clock.get()); // at the target already
    ForgeEbAdaptive.Decision last = null;
    for (int i = 0; i < 5; i++) {
      last = d.onOutcome(good(2000));
    }
    assertEquals("raise", last.action());
    assertEquals(2000, d.wouldTxs(), "the own raise to 2250 is held at the target");
    assertTrue(last.reason().endsWith(":net-capped"), last.reason());
  }

  @Test
  void anOwnMissStillCutsBelowTheTargetAndTheNetworkWaitsOutTheCooldown() {
    ForgeEbAdaptive c = controller(4000, clock);
    NetTarget t = new NetTarget(4000, 0);
    c.onNetworkReview(t, clock.get());
    assertEquals(4000, c.wouldTxs());
    Outcome miss = new Outcome("rb", 4000, 3_200_000, 4000, false, 0.5, 0.75, 50, 5000, 0);
    assertEquals("cut", c.onOutcome(miss).action());
    assertEquals(2000, c.wouldTxs(), "the own cut goes below the network target");
    clock.addAndGet(HOUR / 2);
    assertEquals(2000, c.onNetworkReview(t, clock.get()), "still inside the cooldown");
    clock.addAndGet(HOUR / 2);
    assertEquals(2500, c.onNetworkReview(t, clock.get()), "after it the network steps back up");
  }

  @Test
  void steeringOffMovesNothing() {
    ForgeEbAdaptive c = controller(2000, clock);
    c.setNetSteer(new NetSteer(false, 500, 512 * 1024, HOUR));
    assertEquals(2000, c.onNetworkReview(new NetTarget(5000, 0), clock.get()));
    assertEquals(new NetTarget(5000, 0), c.netTarget(), "the target is still reported");
  }

  @Test
  void theByteCapFollowsItsOwnTarget() {
    Map<String, String> props = new HashMap<>();
    props.put(ForgeEbAdaptive.MODE_PROPERTY, "shadow");
    ForgeEbAdaptive c =
        new ForgeEbAdaptive(
            ForgeEbAdaptive.Config.fromProperties(props::get, 2000, 1_000_000),
            null,
            () -> 2000);
    c.setNetSteer(new NetSteer(true, 500, 256 * 1024, HOUR));
    c.setClock(clock::get);
    c.onNetworkReview(new NetTarget(2000, 1_200_000), clock.get());
    assertEquals(1_200_000, c.wouldBytes(), "one 256 KiB step would pass the target: stops at it");
    c.onNetworkReview(new NetTarget(2000, 600_000), clock.get());
    assertEquals(600_000, c.wouldBytes());
  }

  @Test
  void shadowSteeringLeavesTheAppliedCapAtTheFixedCap() {
    ForgeEbAdaptive c = controller(2000, clock);
    ForgeEbAdaptive.install(c);
    try {
      c.onNetworkReview(new NetTarget(5000, 0), clock.get());
      assertEquals(2500, c.wouldTxs());
      assertEquals(Mode.SHADOW, c.mode());
      assertEquals(2000, ForgeEbAdaptive.effectiveMaxTxs(2000), "shadow applies nothing");
      assertEquals(0, ForgeEbAdaptive.effectiveMaxBytes(0));
      assertEquals(2000, c.appliedTxs());
    } finally {
      ForgeEbAdaptive.install(null);
    }
  }

  @Test
  void prometheusNamesTheTargetGauges() {
    ForgeEbNetworkStats s = stats(null);
    add(s, Kind.CERTIFIED, 25, 600, 3000, 1.0);
    s.computeTarget();
    String text = s.prometheus();
    assertTrue(text.contains("bean_forge_eb_network_target_txs 1000"), text);
    assertTrue(text.contains("bean_forge_eb_network_target_bytes "), text);
    String line = s.summaryLine();
    assertTrue(line.startsWith("📐 eb-network: buckets=[500-1000:25/100%/3.0s/100%]"), line);
    assertTrue(line.contains("target=1000txs/"), line);
  }
}
