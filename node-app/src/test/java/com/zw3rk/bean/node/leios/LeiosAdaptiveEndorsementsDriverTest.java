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

/** The driver feeds bean's chain and votes to the upstream sampler. */
final class LeiosAdaptiveEndorsementsDriverTest {

  private static byte[] h(int n) {
    byte[] b = new byte[32];
    b[31] = (byte) n;
    return b;
  }

  private static String k(int n) {
    return HexFormat.of().formatHex(h(n));
  }

  /** A linear chain the test extends block by block. */
  private static final class FakeChain implements LeiosAdaptiveEndorsementsDriver.Chain {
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

  private static class FakeProducer implements LeiosAdaptiveEndorsementsDriver.Producer {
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
      ForgeEbSizing.Upstream mode, FakeChain chain, FakeProducer producer, long[] wall) {
    Map<String, String> props = new HashMap<>();
    props.put(LeiosAdaptiveEndorsementsDriver.PREFIX + "certWaitMs", "0"); // never sleep in tests
    return new LeiosAdaptiveEndorsementsDriver(
        LeiosAdaptiveEndorsements.Config.DEFAULT,
        mode,
        chain,
        producer,
        () -> wall[0],
        props::get,
        () -> 0L);
  }

  @Test
  void certificateSignersWidenBeansOwnTally() {
    FakeChain chain = new FakeChain();
    FakeProducer producer = new FakeProducer();
    long[] wall = {200};
    LeiosAdaptiveEndorsementsDriver d = driver(ForgeEbSizing.Upstream.APPLY, chain, producer, wall);
    producer.announcing.add(k(1));
    producer.tally.put(k(1), Map.of("a", 0.4)); // bean heard only "a"
    chain.add(1, 100);
    assertTrue(d.poll().isEmpty());
    d.onCertSigners(h(1), Map.of("a", 0.4, "b", 0.4)); // the certificate names "b" too
    chain.add(2, 110);
    LeiosAdaptiveEndorsements.Sample s = d.poll().orElseThrow();
    assertEquals(0.8, s.participation(), 1e-12, "bean's tally ∪ the certificate's signers");
    assertEquals(0.8, s.alive(), 1e-12);
    assertEquals(1.0, d.appliedScale(), 0.0);
  }

  @Test
  void applyModeAppliesTheScaleAndShadowModeNever() {
    for (ForgeEbSizing.Upstream mode :
        new ForgeEbSizing.Upstream[] {
          ForgeEbSizing.Upstream.APPLY, ForgeEbSizing.Upstream.SHADOW
        }) {
      FakeChain chain = new FakeChain();
      FakeProducer producer = new FakeProducer();
      LeiosAdaptiveEndorsementsDriver d = driver(mode, chain, producer, new long[] {1000});
      chain.add(0, 100);
      d.poll();
      // Announcement 0 drew {a, b}; then every later one only {a}: the margin is lost.
      producer.announcing.add(k(0));
      producer.tally.put(k(0), Map.of("a", 0.45, "b", 0.45));
      for (int i = 1; i <= 10; i++) {
        producer.announcing.add(k(i));
        producer.tally.put(k(i), Map.of("a", 0.45));
        chain.add(i, 100 + 10L * i);
        d.poll().orElseThrow();
      }
      assertTrue(d.wouldScale() < 1.0, mode + ": the controller cut " + d.wouldScale());
      assertEquals(10, d.certifiableSamples());
      if (mode == ForgeEbSizing.Upstream.APPLY) {
        assertEquals(d.wouldScale(), d.appliedScale(), 0.0);
      } else {
        assertEquals(1.0, d.appliedScale(), 0.0, "shadow never reaches the forge");
      }
      assertTrue(d.summaryLine().contains("mode=" + mode.label()), d.summaryLine());
      assertTrue(d.prometheus().contains("bean_forge_eb_upstream_would_scale"), d.prometheus());
    }
  }

  @Test
  void aReplayFarBehindTheWallClockSamplesNothing() {
    FakeChain chain = new FakeChain();
    FakeProducer producer = new FakeProducer();
    long[] wall = {100_000};
    LeiosAdaptiveEndorsementsDriver d = driver(ForgeEbSizing.Upstream.APPLY, chain, producer, wall);
    producer.announcing.add(k(1));
    chain.add(1, 100);
    d.poll();
    chain.add(2, 110); // 99,890 slots behind the wall clock: not caught up
    assertTrue(d.poll().isEmpty());
    assertEquals(0, d.samples());
    // Caught up again: the next extension of an announcement samples.
    wall[0] = 130;
    producer.announcing.add(k(2));
    chain.add(3, 120);
    assertTrue(d.poll().isPresent());
  }

  @Test
  void aForkSwitchIsNotAnExtension() {
    FakeChain chain = new FakeChain();
    FakeProducer producer = new FakeProducer();
    LeiosAdaptiveEndorsementsDriver d =
        driver(ForgeEbSizing.Upstream.APPLY, chain, producer, new long[] {500});
    producer.announcing.add(k(1));
    chain.add(1, 100);
    d.poll();
    chain.blocks.clear(); // the selection switched to another fork
    chain.add(7, 101);
    chain.add(8, 120);
    assertTrue(d.poll().isEmpty(), "8 does not extend 1");
  }

  @Test
  void parametersThatCannotBeReadMakeASampleUncertifiableNotAFailure() {
    FakeChain chain = new FakeChain();
    FakeProducer producer =
        new FakeProducer() {
          @Override
          public long minCertificationGapAt(long slot) {
            throw new IllegalStateException("no params for that epoch");
          }
        };
    LeiosAdaptiveEndorsementsDriver d =
        driver(ForgeEbSizing.Upstream.APPLY, chain, producer, new long[] {500});
    producer.announcing.add(k(1));
    chain.add(1, 100);
    d.poll();
    chain.add(2, 120);
    LeiosAdaptiveEndorsements.Sample s = d.poll().orElseThrow();
    assertTrue(!s.certifiable(), "unknown gap: not certifiable");
    assertEquals(1.0, d.appliedScale(), 0.0);
  }

  @Test
  void eachSampleBreaksParticipationDownAndEstimatesTheNetworksView() {
    FakeChain chain = new FakeChain();
    FakeProducer producer = new FakeProducer();
    LeiosAdaptiveEndorsementsDriver d =
        driver(ForgeEbSizing.Upstream.SHADOW, chain, producer, new long[] {500});
    producer.announcing.add(k(1));
    producer.tally.put(k(1), Map.of("a", 0.25, "b", 0.25)); // bean heard 0.5
    chain.add(1, 100);
    d.poll();
    // A certificate frozen at tau: a, c, d (0.7); bean heard only a of it.
    d.onCertSigners(h(1), Map.of("a", 0.25, "c", 0.25, "d", 0.2));
    chain.add(2, 110);
    LeiosAdaptiveEndorsements.Sample s = d.poll().orElseThrow();
    LeiosAdaptiveEndorsementsDriver.Detail x = d.lastDetail();
    assertEquals(0.5, x.own(), 1e-12);
    assertEquals(0.7, x.cert(), 1e-12);
    assertEquals(0.95, x.union(), 1e-12);
    assertEquals(s.participation(), x.union(), 0.0);
    assertEquals(0.25 / 0.7, x.coverage(), 1e-12);
    // own / coverage = 1.4, capped at alive (0.95)
    assertEquals(0.95, x.estParticipation(), 1e-12);
    assertEquals(0.0, x.estMargin(), 1e-12);
    assertEquals(1.0, x.estScale(), 0.0);
    String line = d.sampleLine(s, x);
    for (String field :
        new String[] {"own=0.5000", "cert=0.7000", "participation=0.9500", "alive=0.9500"}) {
      assertTrue(line.contains(field), line);
    }
    String prom = d.prometheus();
    for (String metric :
        new String[] {
          "bean_forge_eb_upstream_participation_own 0.500000",
          "bean_forge_eb_upstream_participation_cert 0.700000",
          "bean_forge_eb_upstream_participation_union 0.950000",
          "bean_forge_eb_upstream_alive 0.950000",
          "bean_forge_eb_upstream_est_participation 0.950000",
          "bean_forge_eb_upstream_cert_waits_total 0",
          "bean_forge_eb_upstream_cert_wait_timeouts_total 0"
        }) {
      assertTrue(prom.contains(metric), metric + " in\n" + prom);
    }
  }

  @Test
  void withoutACertificateTheEstimateIsTheUnion() {
    FakeChain chain = new FakeChain();
    FakeProducer producer = new FakeProducer();
    LeiosAdaptiveEndorsementsDriver d =
        driver(ForgeEbSizing.Upstream.SHADOW, chain, producer, new long[] {500});
    producer.announcing.add(k(1));
    producer.tally.put(k(1), Map.of("a", 0.4));
    chain.add(1, 100);
    d.poll();
    chain.add(2, 110);
    d.poll().orElseThrow();
    assertTrue(Double.isNaN(d.lastDetail().coverage()));
    assertEquals(0.4, d.lastDetail().estParticipation(), 1e-12);
    assertTrue(d.prometheus().contains("bean_forge_eb_upstream_coverage NaN"), d.prometheus());
  }

  @Test
  void aRepointedDriverReadsTheNewerProducer() {
    FakeChain chain = new FakeChain();
    FakeProducer first = new FakeProducer();
    LeiosAdaptiveEndorsementsDriver d =
        driver(ForgeEbSizing.Upstream.APPLY, chain, first, new long[] {500});
    chain.add(1, 100);
    d.poll();
    FakeProducer second = new FakeProducer();
    second.announcing.add(k(1));
    second.tally.put(k(1), Map.of("a", 0.9));
    d.repoint(second);
    chain.add(2, 110);
    assertEquals(0.9, d.poll().orElseThrow().participation(), 1e-12);
  }
}
