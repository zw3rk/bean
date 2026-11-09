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

import com.zw3rk.bean.node.forge.LeiosAdaptiveEndorsements.Sampler;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The upstream controller's tip handling and voter book (the w45 rule itself is pinned by
 * LeiosAdaptiveEndorsementsW45Test).
 */
final class LeiosAdaptiveEndorsementsTest {

  private static final double EPS = 1e-12;
  private static final LeiosAdaptiveEndorsements.Config D =
      LeiosAdaptiveEndorsements.Config.DEFAULT;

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
