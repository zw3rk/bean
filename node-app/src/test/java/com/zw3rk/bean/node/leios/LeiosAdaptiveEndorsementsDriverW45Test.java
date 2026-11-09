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

import com.zw3rk.bean.node.forge.ForgeEbSizing;
import com.zw3rk.bean.node.forge.LeiosAdaptiveEndorsements;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The driver's rc-2026w45 outputs: reached and missed counters, the scale, shadow vs apply. */
final class LeiosAdaptiveEndorsementsDriverW45Test {

  private static byte[] h(int n) {
    byte[] b = new byte[32];
    b[30] = (byte) (n >> 8);
    b[31] = (byte) n;
    return b;
  }

  private static String k(int n) {
    return HexFormat.of().formatHex(h(n));
  }

  private static final class Chain implements LeiosAdaptiveEndorsementsDriver.Chain {
    final List<LeiosAdaptiveEndorsementsDriver.Tip> blocks = new ArrayList<>();

    void add(int n, long slot) {
      blocks.add(new LeiosAdaptiveEndorsementsDriver.Tip(h(n), slot));
    }

    @Override
    public long tipVersion() {
      return blocks.size();
    }

    @Override
    public void awaitTipChange(long lastSeenVersion, Duration timeout) {}

    @Override
    public Optional<LeiosAdaptiveEndorsementsDriver.Tip> tip() {
      return blocks.isEmpty() ? Optional.empty() : Optional.of(blocks.get(blocks.size() - 1));
    }

    @Override
    public boolean isChild(byte[] parent, byte[] child) {
      for (int i = 0; i + 1 < blocks.size(); i++) {
        if (java.util.Arrays.equals(blocks.get(i).hash(), parent)) {
          return java.util.Arrays.equals(blocks.get(i + 1).hash(), child);
        }
      }
      return false;
    }
  }

  private static final class Producer implements LeiosAdaptiveEndorsementsDriver.Producer {
    final Set<String> announcing = new HashSet<>();
    final Map<String, Map<String, Double>> tally = new HashMap<>();

    @Override
    public boolean announcesEb(byte[] rbHash) {
      return announcing.contains(HexFormat.of().formatHex(rbHash));
    }

    @Override
    public long minCertificationGapAt(long slot) {
      return 5;
    }

    @Override
    public OptionalDouble quorumThresholdAt(long slot) {
      return OptionalDouble.of(0.75);
    }

    @Override
    public Map<String, Double> ebVoterWeights(byte[] rbHash) {
      return tally.getOrDefault(HexFormat.of().formatHex(rbHash), Map.of());
    }
  }

  private static LeiosAdaptiveEndorsementsDriver driver(
      ForgeEbSizing.Upstream mode, Chain chain, Producer producer) {
    Map<String, String> props = new HashMap<>();
    props.put(LeiosAdaptiveEndorsementsDriver.PREFIX + "certWaitMs", "0");
    return new LeiosAdaptiveEndorsementsDriver(
        LeiosAdaptiveEndorsements.Config.DEFAULT,
        mode,
        chain,
        producer,
        () -> 1000L,
        props::get,
        () -> 0L);
  }

  /** Announce RB n at slot 100n, give it weight w, add the next block dt slots later, poll. */
  private static void round(
      Chain chain, Producer p, LeiosAdaptiveEndorsementsDriver d, int n, double w, long dt) {
    p.announcing.add(k(n));
    p.tally.put(k(n), Map.of("a", w));
    long slot = 100L * n;
    chain.add(n, slot);
    d.poll();
    chain.add(n + 1000, slot + dt);
    d.poll().orElseThrow();
  }

  @Test
  void countersSeparateReachedMissedAndCertifiableMisses() {
    Chain chain = new Chain();
    Producer p = new Producer();
    LeiosAdaptiveEndorsementsDriver d = driver(ForgeEbSizing.Upstream.SHADOW, chain, p);
    round(chain, p, d, 1, 0.2, 10); // certifiable miss
    round(chain, p, d, 2, 0.2, 1); // miss, not certifiable
    round(chain, p, d, 3, 0.9, 1); // reached, not certifiable
    round(chain, p, d, 4, 0.9, 10); // reached
    assertEquals(4, d.samples());
    assertEquals(2, d.reachedQuorums());
    assertEquals(2, d.missedQuorums());
    assertEquals(1, d.missedCertifiable());
    assertEquals(0.8 + 0.02 + 0.02, d.wouldScale(), 1e-12);
    String m = d.prometheus();
    for (String line :
        List.of(
            "bean_forge_eb_upstream_reached_total 2",
            "bean_forge_eb_upstream_missed_total 2",
            "bean_forge_eb_upstream_missed_certifiable_total 1",
            "bean_forge_eb_upstream_missed_yet_certified_total 0",
            "bean_forge_eb_upstream_samples_total{certifiable=\"true\"} 2")) {
      assertTrue(m.contains(line), line + "\n" + m);
    }
    assertTrue(
        d.summaryLine().contains("reached=2 missed=2 missedCertifiable=1"), d.summaryLine());
  }

  @Test
  void aMissOnBeansTallyForACertifiedRbCountsAsAFalseMiss() {
    Chain chain = new Chain();
    Producer p = new Producer();
    LeiosAdaptiveEndorsementsDriver d = driver(ForgeEbSizing.Upstream.SHADOW, chain, p);
    p.announcing.add(k(1));
    p.tally.put(k(1), Map.of("a", 0.2));
    chain.add(1, 100);
    d.poll();
    d.onCertSigners(h(1), Map.of("a", 0.2)); // a certificate that names no more than bean heard
    chain.add(2, 110);
    LeiosAdaptiveEndorsements.Sample s = d.poll().orElseThrow();
    assertTrue(s.missed());
    assertEquals(1, d.missedYetCertified());
    // with enough signers the certificate makes it reached instead
    p.announcing.add(k(2));
    d.onCertSigners(h(2), Map.of("a", 0.5, "b", 0.4));
    chain.add(3, 120);
    assertTrue(d.poll().orElseThrow().reached());
    assertEquals(1, d.missedYetCertified());
  }

  @Test
  void shadowNeverAppliesAndApplyDoes() {
    for (ForgeEbSizing.Upstream mode :
        new ForgeEbSizing.Upstream[] {
          ForgeEbSizing.Upstream.SHADOW, ForgeEbSizing.Upstream.APPLY
        }) {
      Chain chain = new Chain();
      Producer p = new Producer();
      LeiosAdaptiveEndorsementsDriver d = driver(mode, chain, p);
      round(chain, p, d, 1, 0.1, 10);
      assertEquals(0.8, d.wouldScale(), 1e-12);
      assertEquals(mode == ForgeEbSizing.Upstream.APPLY ? 0.8 : 1.0, d.appliedScale(), 1e-12);
    }
  }
}
