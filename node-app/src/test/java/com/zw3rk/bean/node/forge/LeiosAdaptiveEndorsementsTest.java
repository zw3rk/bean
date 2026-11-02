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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.forge.LeiosAdaptiveEndorsements.Config;
import com.zw3rk.bean.node.forge.LeiosAdaptiveEndorsements.Sample;
import com.zw3rk.bean.node.forge.LeiosAdaptiveEndorsements.Sampler;
import com.zw3rk.bean.node.forge.LeiosAdaptiveEndorsements.State;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The upstream controller ({@code ouroboros-consensus 2416493b}, {@code
 * LeiosAdaptiveEndorsements.hs}) against hand-computed cases of its formulas.
 */
final class LeiosAdaptiveEndorsementsTest {

  private static final double EPS = 1e-12;
  private static final Config D = Config.DEFAULT;

  // ── the constants ───────────────────────────────────────────────────────────────────────────

  @Test
  void defaultsAreUpstreams() {
    assertEquals(new Config(2, 0.1, 0.03, 0.1, 20), D);
    assertEquals(new State(0, 1), State.INITIAL);
  }

  // ── lostMarginShare ─────────────────────────────────────────────────────────────────────────

  @Test
  void lostMarginShareHandCases() {
    // (participation − alive) / (alive − τ)
    assertEquals(-0.5, LeiosAdaptiveEndorsements.lostMarginShare(0.75, 0.95, 0.85), EPS);
    assertEquals(0.0, LeiosAdaptiveEndorsements.lostMarginShare(0.75, 0.95, 0.95), EPS);
    assertEquals(-0.25, LeiosAdaptiveEndorsements.lostMarginShare(0.6, 1.0, 0.9), EPS);
    // clipped at -1: (0.5 − 0.95) / 0.2 = −2.25
    assertEquals(-1.0, LeiosAdaptiveEndorsements.lostMarginShare(0.75, 0.95, 0.5), EPS);
  }

  @Test
  void noMarginLeftReadsAsAllOfItLost() {
    assertEquals(-1.0, LeiosAdaptiveEndorsements.lostMarginShare(0.75, 0.75, 0.75), EPS);
    assertEquals(-1.0, LeiosAdaptiveEndorsements.lostMarginShare(0.75, 0.70, 0.70), EPS);
    assertEquals(-1.0, LeiosAdaptiveEndorsements.lostMarginShare(0.75, 0.0, 0.0), EPS);
  }

  @Test
  void aParticipationAboveAliveIsAPositiveShare() {
    // Possible only for a non-certifiable sample (it is not in the window); it never moves state.
    assertEquals(0.5, LeiosAdaptiveEndorsements.lostMarginShare(0.5, 0.7, 0.8), 1e-9);
  }

  // ── stepAdaptiveEb ──────────────────────────────────────────────────────────────────────────

  @Test
  void aFallingErrorUsesTheAttackGain() {
    State s1 = LeiosAdaptiveEndorsements.step(D, -0.5, State.INITIAL);
    // filtered = 0 + 0.1 · (−0.5 − 0) = −0.05; scale = exp(2 · −0.05)
    assertEquals(-0.05, s1.filteredError(), EPS);
    assertEquals(Math.exp(-0.1), s1.scale(), EPS);
    State s2 = LeiosAdaptiveEndorsements.step(D, -0.5, s1);
    // −0.05 + 0.1 · (−0.5 + 0.05) = −0.095
    assertEquals(-0.095, s2.filteredError(), EPS);
    assertEquals(Math.exp(-0.19), s2.scale(), EPS);
  }

  @Test
  void aRisingErrorUsesTheReleaseGain() {
    State low = new State(-0.5, Math.exp(-1.0));
    State up = LeiosAdaptiveEndorsements.step(D, 0.0, low);
    // −0.5 + 0.03 · (0 + 0.5) = −0.485
    assertEquals(-0.485, up.filteredError(), EPS);
    assertEquals(Math.exp(-0.97), up.scale(), EPS);
  }

  @Test
  void attackAndReleaseAreAsymmetric() {
    State mid = new State(-0.5, Math.exp(-1.0));
    double down = LeiosAdaptiveEndorsements.step(D, -1.0, mid).filteredError() - (-0.5);
    double up = LeiosAdaptiveEndorsements.step(D, 0.0, mid).filteredError() - (-0.5);
    // the same 0.5 distance either way: 0.1 · 0.5 down, 0.03 · 0.5 up
    assertEquals(-0.05, down, EPS);
    assertEquals(0.015, up, EPS);
    // Equal error is not "falling": the release branch, filtered unchanged.
    assertEquals(-0.5, LeiosAdaptiveEndorsements.step(D, -0.5, mid).filteredError(), EPS);
  }

  @Test
  void noLostMarginKeepsTheFullCapacity() {
    State s = State.INITIAL;
    for (int i = 0; i < 1000; i++) {
      s = LeiosAdaptiveEndorsements.step(D, 0.0, s);
    }
    assertEquals(1.0, s.scale(), 0.0);
    // A positive error never raises above the protocol capacity.
    assertEquals(1.0, LeiosAdaptiveEndorsements.step(D, 0.5, State.INITIAL).scale(), 0.0);
  }

  @Test
  void aPersistentLossHoldsAFixedCutNotTheFloor() {
    // upstream prop_persistentLoss: settles at max(minScale, exp(−gainP · loss))
    for (double loss : new double[] {0.1, 0.4, 1.0}) {
      State s = State.INITIAL;
      for (int i = 0; i < 1000; i++) {
        s = LeiosAdaptiveEndorsements.step(D, -loss, s);
      }
      assertEquals(Math.max(0.1, Math.exp(-2 * loss)), s.scale(), 1e-6, "loss " + loss);
    }
  }

  @Test
  void theScaleNeverDropsBelowMinScale() {
    Config hard = new Config(5, 0.1, 0.03, 0.1, 20); // exp(−5) = 0.0067 < 0.1
    State s = State.INITIAL;
    for (int i = 0; i < 500; i++) {
      s = LeiosAdaptiveEndorsements.step(hard, -1.0, s);
      assertTrue(s.scale() >= 0.1 && s.scale() <= 1.0, "bounded " + s);
    }
    assertEquals(0.1, s.scale(), 0.0, "the floor binds");
    // and with the default gain it is never reached: exp(−2) = 0.135
    State d = State.INITIAL;
    for (int i = 0; i < 500; i++) {
      d = LeiosAdaptiveEndorsements.step(D, -1.0, d);
    }
    assertEquals(Math.exp(-2), d.scale(), 1e-9);
  }

  // ── the node-config section and the -D overrides ────────────────────────────────────────────

  @Test
  void theSectionsFieldsOverrideTheDefaultsOneByOne() {
    assertEquals(D, Config.fromSection(Map.of("Enabled", true)));
    assertEquals(D, Config.fromSection(null));
    Config c =
        Config.fromSection(
            Map.of(
                "GainP",
                3L,
                "Attack",
                new java.math.BigDecimal("0.2"),
                "MinScale",
                new java.math.BigDecimal("0.25"),
                "AliveWindow",
                5L));
    assertEquals(new Config(3, 0.2, 0.03, 0.25, 5), c);
  }

  @Test
  void dOverridesWinOverTheSection() {
    Map<String, String> p = new HashMap<>();
    p.put(Config.OVERRIDE_PREFIX + "gainP", "4");
    p.put(Config.OVERRIDE_PREFIX + "release", "0.05");
    p.put(Config.OVERRIDE_PREFIX + "aliveWindow", "bogus");
    assertEquals(new Config(4, 0.1, 0.05, 0.1, 20), D.withOverrides(p::get));
  }

  @Test
  void anAliveWindowAtOrBelowZeroKeepsTheWindowEmptyAsInHaskell() {
    // Seq.drop (length window + 1 - w) (window |> rb) is empty for w <= 0: alive reads 0, so a
    // certifiable sample reads the whole margin lost and still moves the state.
    for (int w : new int[] {0, -3}) {
      Fake in = new Fake();
      in.announcing.add(k(1));
      in.voters.put(k(1), Map.of("a", 0.9));
      Sampler s = new Sampler(new Config(2, 0.1, 0.03, 0.1, w));
      s.onTip(h(1), 100, false, true, in);
      Sample x = s.onTip(h(2), 110, true, true, in).orElseThrow();
      assertTrue(x.certifiable());
      assertTrue(s.window().isEmpty(), "w=" + w);
      assertEquals(0.0, x.alive(), EPS);
      assertEquals(-1.0, x.marginShare(), EPS);
      assertEquals(-0.1, x.filteredError(), EPS);
    }
  }

  // ── the sampler (runAdaptiveEndorsements) ───────────────────────────────────────────────────

  /** Hand-built inputs: announcing RBs, voters per RB, the gap and τ. */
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

  @Test
  void aCertifiableSampleTakesParticipationAgainstAliveAndMovesTheScale() {
    Fake in = new Fake();
    Sampler s = new Sampler(D);
    in.announcing.add(k(1));
    in.voters.put(k(1), Map.of("a", 0.4, "b", 0.4));
    assertTrue(s.onTip(h(1), 100, false, true, in).isEmpty(), "first tip: nothing to sample");
    Sample first = s.onTip(h(2), 110, true, true, in).orElseThrow();
    assertTrue(first.certifiable());
    assertEquals(0.8, first.participation(), EPS);
    assertEquals(0.8, first.alive(), EPS);
    assertEquals(0.0, first.marginShare(), EPS);
    assertEquals(1.0, first.scale(), 0.0);
    assertEquals(List.of(k(1)), s.window());

    // A later announcement only "a" voted on: alive is still {a, b} = 0.8 from the window.
    in.announcing.add(k(3));
    in.voters.put(k(3), Map.of("a", 0.4));
    s.onTip(h(3), 120, true, true, in); // 2 did not announce: no sample
    Sample second = s.onTip(h(4), 130, true, true, in).orElseThrow();
    assertEquals(0.4, second.participation(), EPS);
    assertEquals(0.8, second.alive(), EPS);
    // (0.4 − 0.8) / (0.8 − 0.75) = −8 → −1; filtered = 0.1 · −1; scale = exp(−0.2)
    assertEquals(-1.0, second.marginShare(), EPS);
    assertEquals(-0.1, second.filteredError(), EPS);
    assertEquals(Math.exp(-0.2), second.scale(), EPS);
    assertEquals(Math.exp(-0.2), s.scale(), EPS);
    assertEquals(List.of(k(1), k(3)), s.window());
  }

  @Test
  void aSampleBeforeTheCertificationGapIsTracedButMovesNothing() {
    Fake in = new Fake();
    in.gap = 10;
    in.announcing.add(k(1));
    in.voters.put(k(1), Map.of("a", 0.1));
    Sampler s = new Sampler(D);
    s.onTip(h(1), 100, false, true, in);
    Sample early = s.onTip(h(2), 109, true, true, in).orElseThrow(); // 9 < 10
    assertFalse(early.certifiable());
    assertEquals(State.INITIAL, s.state(), "state untouched");
    assertTrue(s.window().isEmpty(), "not entered into the window");
    assertEquals(0.0, early.alive(), EPS, "alive over the (empty) window");
    assertEquals(-1.0, early.marginShare(), EPS);
    assertEquals(1.0, early.scale(), 0.0);
    // At exactly the gap it is certifiable (inclusive).
    in.announcing.add(k(2));
    in.voters.put(k(2), Map.of("a", 0.9));
    assertTrue(s.onTip(h(3), 119, true, true, in).orElseThrow().certifiable());
  }

  @Test
  void noCommitteeMeansNotCertifiable() {
    Fake in = new Fake();
    in.tau = OptionalDouble.empty();
    in.announcing.add(k(1));
    Sampler s = new Sampler(D);
    s.onTip(h(1), 100, false, true, in);
    Sample x = s.onTip(h(2), 200, true, true, in).orElseThrow();
    assertFalse(x.certifiable());
    assertEquals(1.0, x.threshold(), 0.0, "threshold reads as 1 without a committee");
  }

  @Test
  void onlyADirectExtensionWhileCaughtUpAfterAnAnnouncementIsSampled() {
    Fake in = new Fake();
    in.announcing.add(k(1));
    in.announcing.add(k(2));
    in.announcing.add(k(3));
    Sampler s = new Sampler(D);
    s.onTip(h(1), 100, false, true, in);
    assertTrue(s.onTip(h(2), 200, false, true, in).isEmpty(), "a switch, not an extension");
    assertTrue(s.onTip(h(3), 300, true, false, in).isEmpty(), "not caught up");
    assertTrue(s.onTip(h(3), 300, true, true, in).isEmpty(), "the same tip again");
    assertTrue(s.onTip(h(4), 400, true, true, in).isPresent(), "3 announced, 4 extends it");
    assertTrue(s.onTip(h(5), 500, true, true, in).isEmpty(), "4 announced nothing");
  }

  @Test
  void theWindowKeepsTheLastAliveWindowCertifiableSamples() {
    Fake in = new Fake();
    Sampler s = new Sampler(new Config(2, 0.1, 0.03, 0.1, 2));
    s.onTip(h(1), 100, false, true, in);
    Sample last = null;
    for (int i = 1; i <= 4; i++) {
      in.announcing.add(k(i));
      in.voters.put(k(i), Map.of("p" + i, 0.2));
      last = s.onTip(h(i + 1), 100 + 10L * i, true, true, in).orElseThrow();
    }
    assertEquals(List.of(k(3), k(4)), s.window());
    assertEquals(0.4, last.alive(), EPS, "p3 and p4 only: p1 and p2 left the window");
  }

  @Test
  void lateVotesCountTowardAliveAtTheNextSample() {
    Fake in = new Fake();
    Sampler s = new Sampler(D);
    in.announcing.add(k(1));
    in.voters.put(k(1), new HashMap<>(Map.of("a", 0.5)));
    s.onTip(h(1), 100, false, true, in);
    Sample one = s.onTip(h(2), 110, true, true, in).orElseThrow();
    assertEquals(0.5, one.alive(), EPS);
    // "b" voted on 1 after its sample.
    in.voters.get(k(1)).put("b", 0.4);
    in.announcing.add(k(2));
    in.voters.put(k(2), Map.of("a", 0.5, "b", 0.4));
    Sample two = s.onTip(h(3), 120, true, true, in).orElseThrow();
    assertEquals(0.9, two.alive(), EPS, "read now, so the late vote counts");
    assertEquals(0.0, two.marginShare(), EPS);
  }

  // ── the voter book ──────────────────────────────────────────────────────────────────────────

  @Test
  void theVoterBookIsAUnionThatForgetsNothingForAnRb() {
    LeiosAdaptiveEndorsements.VoterBook b = new LeiosAdaptiveEndorsements.VoterBook();
    b.merge("rb", Map.of("a", 0.3));
    b.merge("rb", Map.of("b", 0.2, "a", 0.9)); // a's first weight stays
    b.merge("rb", Map.of()); // a pruned tally adds nothing and removes nothing
    assertEquals(Map.of("a", 0.3, "b", 0.2), b.voters("rb"));
    assertTrue(b.has("rb"));
    assertFalse(b.has("other"));
    assertEquals(0.5, LeiosAdaptiveEndorsements.weight(b.voters("rb")), EPS);
  }

  @Test
  void theVoterBookIsBounded() {
    LeiosAdaptiveEndorsements.VoterBook b = new LeiosAdaptiveEndorsements.VoterBook();
    for (int i = 0; i <= LeiosAdaptiveEndorsements.VoterBook.MAX_RBS; i++) {
      b.merge("rb" + i, Map.of("a", 0.1));
    }
    assertFalse(b.has("rb0"), "the oldest is evicted");
    assertTrue(b.has("rb" + LeiosAdaptiveEndorsements.VoterBook.MAX_RBS));
  }

  @Test
  void anEmptyTipSequenceSamplesNothing() {
    assertEquals(Optional.empty(), new Sampler(D).onTip(h(9), 1, true, true, new Fake()));
  }
}
