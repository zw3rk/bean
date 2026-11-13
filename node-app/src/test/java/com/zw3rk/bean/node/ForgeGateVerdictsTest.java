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

import org.junit.jupiter.api.Test;

/** The per-slot forge gate reads as a gate verdict, not as a missed leader slot, and is counted. */
class ForgeGateVerdictsTest {

  @Test
  void behindNetworkLineSaysForgeGateAndKeepsEveryField() {
    String l = ForgeGateVerdicts.behindNetworkLine(100L, 90L, 95L, 100L, false);
    assertEquals(
        "⚒️  forge gate: slot 100: bean tip 90 behind network 95 / wall-clock 100"
            + " (net signal STALE) — catching up before forging",
        l);
    assertFalse(l.contains("not leading"), l);
    assertTrue(
        ForgeGateVerdicts.behindNetworkLine(100L, 90L, 95L, 100L, true)
            .contains("(net signal fresh)"));
  }

  @Test
  void tipTooStaleLineSaysForgeGateAndKeepsEveryField() {
    String l = ForgeGateVerdicts.tipTooStaleLine(7L, 5L, 6L);
    assertEquals(
        "⚒️  forge gate: slot 7: bean tip block 5 is behind a validated peer chain at block 6"
            + " — provably behind the network by height, skipping rather than forging a"
            + " born-orphan",
        l);
    assertFalse(l.contains("not leading"), l);
  }

  @Test
  void worseForkLineSaysForgeGateAndKeepsEveryField() {
    String l =
        ForgeGateVerdicts.worseForkLine(
            9L, 5L, 5L, "0123456789abcdef0123", "equal-height sibling wins the Praos VRF tiebreak");
    assertEquals(
        "⚒️  forge gate: slot 9: bean tip block 5 loses to candidate block 5 (0123456789abcdef…)"
            + " — equal-height sibling wins the Praos VRF tiebreak, skipping rather than forging"
            + " a born-orphan",
        l);
    assertFalse(l.contains("not leading"), l);
  }

  @Test
  void everyEvaluationIsCountedOnceUnderItsVerdictPassIncluded() {
    ForgeGateVerdicts g = new ForgeGateVerdicts();
    g.count(ForgeGateVerdicts.Verdict.PASS);
    g.count(ForgeGateVerdicts.Verdict.PASS);
    g.count(ForgeGateVerdicts.Verdict.ON_WORSE_FORK);
    assertEquals(2L, g.get(ForgeGateVerdicts.Verdict.PASS));
    assertEquals(1L, g.get(ForgeGateVerdicts.Verdict.ON_WORSE_FORK));
    assertEquals(0L, g.get(ForgeGateVerdicts.Verdict.BEHIND_NETWORK));
    String p = g.prometheus();
    assertTrue(p.contains("# TYPE bean_forge_gate_verdicts_total counter\n"), p);
    assertTrue(p.contains("bean_forge_gate_verdicts_total{verdict=\"pass\"} 2\n"), p);
    assertTrue(
        p.contains("bean_forge_gate_verdicts_total{verdict=\"on_worse_fork\"} 1\n"), p);
    assertTrue(
        p.contains("bean_forge_gate_verdicts_total{verdict=\"behind_network\"} 0\n"), p);
    assertTrue(p.contains("{verdict=\"tip_too_stale\"} 0\n"), p);
  }
}
