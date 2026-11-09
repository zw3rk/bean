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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.forge.LeiosAdaptiveEndorsements.Config;
import com.zw3rk.bean.node.forge.LeiosAdaptiveEndorsements.Sample;
import com.zw3rk.bean.node.forge.LeiosAdaptiveEndorsements.Sampler;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The rc-2026w45 AIMD controller ({@code ouroboros-consensus 1f2984cc}, {@code
 * LeiosAdaptiveEndorsements.hs}): a miss multiplies by Decrease, a reached quorum adds Increase,
 * floor MinScale, ceiling 1; the w44 keys are ignored.
 */
final class LeiosAdaptiveEndorsementsW45Test {

  private static final double EPS = 1e-12;
  private static final Config D = Config.DEFAULT;

  // ── the rule ────────────────────────────────────────────────────────────────────────────────

  @Test
  void defaultsAreUpstreams() {
    assertEquals(new Config(0.8, 0.02, 0.1), D);
    assertEquals("decrease=0.8 increase=0.02 minScale=0.1", D.text());
  }

  @Test
  void aMissMultipliesByDecreaseAndAQuorumAddsIncrease() {
    assertEquals(0.8, LeiosAdaptiveEndorsements.step(D, true, 1.0), EPS);
    assertEquals(0.64, LeiosAdaptiveEndorsements.step(D, true, 0.8), EPS);
    assertEquals(0.52, LeiosAdaptiveEndorsements.step(D, false, 0.5), EPS);
  }

  @Test
  void theCeilingIsOneAndTheFloorIsMinScale() {
    assertEquals(1.0, LeiosAdaptiveEndorsements.step(D, false, 1.0), 0.0);
    assertEquals(1.0, LeiosAdaptiveEndorsements.step(D, false, 0.99), 0.0);
    assertEquals(0.1, LeiosAdaptiveEndorsements.step(D, true, 0.11), 0.0, "0.088 floors to 0.1");
    double s = 1.0;
    for (int i = 0; i < 200; i++) {
      s = LeiosAdaptiveEndorsements.step(D, true, s);
      assertTrue(s >= 0.1 && s <= 1.0);
    }
    assertEquals(0.1, s, 0.0);
    Config c = new Config(0.5, 0.1, 0.4);
    assertEquals(0.4, LeiosAdaptiveEndorsements.step(c, true, 0.6), 0.0);
  }

  @Test
  void theRecoveryIsGradual() {
    double s = 0.1;
    int n = 0;
    while (s < 1.0) {
      s = LeiosAdaptiveEndorsements.step(D, false, s);
      n++;
    }
    assertEquals(45, n, "0.1 -> 1.0 in steps of 0.02");
  }

  // ── the sampler: reached / missed / certifiable ─────────────────────────────────────────────

  private static final class Fake implements LeiosAdaptiveEndorsements.Inputs {
    final Set<String> announcing = new HashSet<>();
    final Map<String, Map<String, Double>> voters = new HashMap<>();
    long gap = 5;
    OptionalDouble tau = OptionalDouble.of(0.75);

    @Override
    public boolean announced(byte[] rbHash) {
      return announcing.contains(HexFormat.of().formatHex(rbHash));
    }

    @Override
    public OptionalLong minCertificationGap(long tipSlot) {
      return OptionalLong.of(gap);
    }

    @Override
    public OptionalDouble threshold(long tipSlot) {
      return tau;
    }

    @Override
    public Map<String, Double> voters(String rbKey) {
      return voters.getOrDefault(rbKey, Map.of());
    }
  }

  private static byte[] h(int n) {
    byte[] b = new byte[32];
    b[31] = (byte) n;
    return b;
  }

  private static String k(int n) {
    return HexFormat.of().formatHex(h(n));
  }

  /** Announce RB {@code n} with {@code weight} of votes, then sample it {@code dt} slots later. */
  private static Sample announceAndSample(
      Sampler s, Fake in, int n, double weight, long slot, long dt) {
    in.announcing.add(k(n));
    in.voters.put(k(n), Map.of("a", weight));
    s.onTip(h(n), slot, true, true, in);
    return s.onTip(h(n + 1), slot + dt, true, true, in).orElseThrow();
  }

  @Test
  void aCertifiableMissCuts() {
    Fake in = new Fake();
    Sampler s = new Sampler(D);
    s.onTip(h(0), 90, false, true, in);
    Sample x = announceAndSample(s, in, 1, 0.5, 100, 10);
    assertTrue(x.certifiable());
    assertTrue(x.missed());
    assertFalse(x.reached());
    assertEquals(0.8, x.scale(), EPS);
    assertEquals(0.8, s.scale(), EPS);
  }

  @Test
  void aNonCertifiableMissLeavesTheScaleAlone() {
    Fake in = new Fake();
    Sampler s = new Sampler(D);
    s.onTip(h(0), 90, false, true, in);
    Sample x = announceAndSample(s, in, 1, 0.5, 100, 4); // 4 < gap 5
    assertFalse(x.certifiable());
    assertTrue(x.missed(), "still a miss in the trace");
    assertEquals(1.0, x.scale(), 0.0);
    // exactly at the gap it is certifiable (inclusive)
    Sample y = announceAndSample(s, in, 3, 0.5, 200, 5);
    assertTrue(y.certifiable());
    assertEquals(0.8, y.scale(), EPS);
  }

  @Test
  void aReachedQuorumAddsIncreaseEvenWhenNotCertifiable() {
    Fake in = new Fake();
    Sampler s = new Sampler(D);
    s.onTip(h(0), 90, false, true, in);
    announceAndSample(s, in, 1, 0.5, 100, 10); // 0.8
    Sample x = announceAndSample(s, in, 3, 0.75, 200, 1); // exactly tau, not certifiable
    assertFalse(x.certifiable());
    assertTrue(x.reached(), "participation >= tau is inclusive");
    assertFalse(x.missed());
    assertEquals(0.82, x.scale(), EPS);
  }

  @Test
  void aSequenceOfEventsGivesTheExpectedScale() {
    Fake in = new Fake();
    Sampler s = new Sampler(D);
    s.onTip(h(0), 90, false, true, in);
    // miss(cert), miss(cert), reach(cert), reach(not cert), miss(not cert), miss(cert)
    double[][] ev = {{0.1, 10}, {0.2, 10}, {0.8, 10}, {0.9, 1}, {0.1, 1}, {0.1, 10}};
    double[] want = {0.8, 0.64, 0.66, 0.68, 0.68, 0.544};
    for (int i = 0; i < ev.length; i++) {
      Sample x = announceAndSample(s, in, 1 + 2 * i, ev[i][0], 100 + 100L * i, (long) ev[i][1]);
      assertEquals(want[i], x.scale(), 1e-9, "event " + i);
    }
  }

  @Test
  void withoutACommitteeThresholdNothingIsReachedMissedOrCertifiable() {
    Fake in = new Fake();
    in.tau = OptionalDouble.empty();
    Sampler s = new Sampler(D);
    s.onTip(h(0), 90, false, true, in);
    Sample x = announceAndSample(s, in, 1, 0.1, 100, 100);
    assertFalse(x.reached());
    assertFalse(x.missed());
    assertFalse(x.certifiable());
    assertEquals(1.0, x.scale(), 0.0);
    assertTrue(Double.isNaN(x.threshold()));
  }

  @Test
  void onlyADirectExtensionWhileCaughtUpAfterAnAnnouncementIsSampled() {
    Fake in = new Fake();
    in.announcing.add(k(1));
    in.announcing.add(k(3));
    Sampler s = new Sampler(D);
    s.onTip(h(1), 100, false, true, in);
    assertTrue(s.onTip(h(2), 200, false, true, in).isEmpty(), "a switch, not an extension");
    assertTrue(s.onTip(h(3), 300, true, false, in).isEmpty(), "not caught up");
    assertTrue(s.onTip(h(3), 300, true, true, in).isEmpty(), "the same tip again");
    assertTrue(s.onTip(h(4), 400, true, true, in).isPresent(), "3 announced, 4 extends it");
    assertTrue(s.onTip(h(5), 500, true, true, in).isEmpty(), "4 announced nothing");
    assertEquals(0.8, s.scale(), EPS, "only the one sample (a certifiable miss) moved it");
  }

  // ── the node-config section and the overrides ───────────────────────────────────────────────

  @Test
  void theSectionsFieldsOverrideTheDefaults() {
    assertEquals(D, Config.fromSection(Map.of("Enabled", true)));
    assertEquals(D, Config.fromSection(null));
    assertEquals(
        new Config(0.5, 0.02, 0.25),
        Config.fromSection(Map.of("Decrease", 0.5, "MinScale", new java.math.BigDecimal("0.25"))));
    assertEquals(new Config(0.8, 0.05, 0.1), Config.fromSection(Map.of("Increase", 0.05)));
  }

  @Test
  void aNonNumberFieldRefusesAndNullTakesTheDefault() {
    for (String key : new String[] {"Decrease", "Increase", "MinScale"}) {
      assertThrows(IllegalArgumentException.class, () -> Config.fromSection(Map.of(key, "0.5")));
      assertThrows(IllegalArgumentException.class, () -> Config.fromSection(Map.of(key, true)));
    }
    Map<String, Object> nulls = new HashMap<>();
    nulls.put("Decrease", null);
    assertEquals(D, Config.fromSection(nulls));
  }

  @Test
  void theW44KeysAreIgnoredEvenWhenMalformed() {
    Map<String, Object> section = new HashMap<>();
    section.put("GainP", "not a number");
    section.put("Attack", true);
    section.put("Release", List.of());
    section.put("AliveWindow", 2.5);
    section.put("Decrease", 0.7);
    assertEquals(new Config(0.7, 0.02, 0.1), Config.fromSection(section));
    assertEquals(List.of("GainP", "Attack", "Release", "AliveWindow"), Config.ignoredKeys(section));
    assertEquals(List.of(), Config.ignoredKeys(Map.of("Enabled", true, "Decrease", 0.7)));
    Map<String, Object> nullKey = new HashMap<>();
    nullKey.put("GainP", null);
    assertEquals(List.of(), Config.ignoredKeys(nullKey), "null reads as absent");
  }

  @Test
  void dOverridesWinAndTheW44OverridesAreIgnored() {
    Map<String, String> p = new HashMap<>();
    p.put(Config.OVERRIDE_PREFIX + "decrease", "0.5");
    p.put(Config.OVERRIDE_PREFIX + "increase", "bogus");
    p.put(Config.OVERRIDE_PREFIX + "gainP", "4");
    p.put(Config.OVERRIDE_PREFIX + "aliveWindow", "3");
    assertEquals(new Config(0.5, 0.02, 0.1), D.withOverrides(p::get));
    assertEquals(
        List.of(Config.OVERRIDE_PREFIX + "gainP", Config.OVERRIDE_PREFIX + "aliveWindow"),
        Config.ignoredOverrides(p::get));
  }
}
