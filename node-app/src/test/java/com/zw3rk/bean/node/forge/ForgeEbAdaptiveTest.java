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

import com.zw3rk.bean.node.forge.ForgeEbAdaptive.Config;
import com.zw3rk.bean.node.forge.ForgeEbAdaptive.Decision;
import com.zw3rk.bean.node.forge.ForgeEbAdaptive.Mode;
import com.zw3rk.bean.node.forge.ForgeEbAdaptive.Outcome;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The AIMD rule of the E35 controller (pure; no node). */
class ForgeEbAdaptiveTest {

  private static Config config(Mode mode, long fixedTxs, long fixedBytes, Map<String, String> extra) {
    Map<String, String> props = new HashMap<>(extra);
    props.put(ForgeEbAdaptive.MODE_PROPERTY, mode.name());
    return Config.fromProperties(props::get, fixedTxs, fixedBytes);
  }

  private static ForgeEbAdaptive controller(Mode mode, long fixed) {
    return new ForgeEbAdaptive(config(mode, fixed, 0, Map.of()), null, () -> fixed);
  }

  /** An EB that filled the cap of {@code cap} txs; the network certified it iff tally >= 0.75. */
  private static Outcome eb(long cap, double tally, long p90Ms, int signers, int late) {
    return ebNet(cap, tally >= 0.75, tally, p90Ms, signers, late);
  }

  /** As {@link #eb} with the network's verdict given separately from bean's (lower-bound) tally. */
  private static Outcome ebNet(
      long cap, boolean certified, double tally, long p90Ms, int signers, int late) {
    return new Outcome("rb", (int) cap, cap * 800, cap, certified, tally, 0.75, signers, p90Ms, late);
  }

  private static Outcome good(long cap) {
    return eb(cap, 0.85, 5000, 50, 0);
  }

  @Test
  void raisesByTheStepOnlyAfterNConsecutiveGoodEbs() {
    ForgeEbAdaptive c = controller(Mode.SHADOW, 2000);
    for (int i = 0; i < 4; i++) {
      Decision d = c.onOutcome(good(2000));
      assertEquals("hold", d.action());
      assertEquals(2000, c.wouldTxs(), "no raise before the fifth");
    }
    Decision d = c.onOutcome(good(2000));
    assertEquals("raise", d.action());
    assertEquals(2250, c.wouldTxs());
    assertEquals(0, c.run(), "the run restarts after a raise");
  }

  @Test
  void cutsToHalfWhenTheNetworkDidNotCertifyOrOnLateVotes() {
    ForgeEbAdaptive miss = controller(Mode.SHADOW, 4000);
    assertEquals("not-certified", miss.onOutcome(eb(4000, 0.60, 5000, 50, 0)).reason());
    assertEquals(2000, miss.wouldTxs());

    // Not certified is a miss whatever bean's own (lower-bound) tally says.
    ForgeEbAdaptive near = controller(Mode.SHADOW, 4000);
    assertEquals(
        "not-certified", near.onOutcome(ebNet(4000, false, 0.77, 5000, 50, 0)).reason());
    assertEquals(2000, near.wouldTxs());

    ForgeEbAdaptive late = controller(Mode.SHADOW, 4000);
    Decision d = late.onOutcome(eb(4000, 0.90, 5000, 50, 6));
    assertTrue(d.reason().startsWith("late-votes"), d.reason());
    assertEquals(2000, late.wouldTxs());

    // Exactly 10% late (5 of 50) is tolerated.
    ForgeEbAdaptive edge = controller(Mode.SHADOW, 4000);
    assertEquals("hold", edge.onOutcome(eb(4000, 0.90, 5000, 50, 5)).action());
    assertEquals(4000, edge.wouldTxs());
  }

  @Test
  void aCutResetsTheRun() {
    ForgeEbAdaptive c = controller(Mode.SHADOW, 2000);
    for (int i = 0; i < 4; i++) {
      c.onOutcome(good(2000));
    }
    c.onOutcome(eb(2000, 0.70, 5000, 50, 0));
    assertEquals(1000, c.wouldTxs());
    for (int i = 0; i < 4; i++) {
      c.onOutcome(good(1000));
    }
    assertEquals(1000, c.wouldTxs(), "four good after the cut are not five in a row");
    c.onOutcome(good(1000));
    assertEquals(1250, c.wouldTxs());
  }

  @Test
  void aCertifiedEbIsGoodEvenWhenBeanTallyWasBelowTau() {
    // Bean hears ~13 peers: it under-counts the network, so 0.70 here is a lower bound.
    ForgeEbAdaptive c = controller(Mode.SHADOW, 2000);
    for (int i = 0; i < 5; i++) {
      c.onOutcome(ebNet(2000, true, 0.70, 5000, 20, 0));
    }
    assertEquals(2250, c.wouldTxs());
    assertTrue(c.lastOutcomes().get(0).startsWith("C0.700"), c.lastOutcomes().toString());
  }

  @Test
  void aSlowOrUntimedCertifiedEbResetsTheRunAndChangesNothing() {
    ForgeEbAdaptive c = controller(Mode.SHADOW, 2000);
    for (int i = 0; i < 4; i++) {
      c.onOutcome(good(2000));
    }
    assertEquals("slow-p90", c.onOutcome(eb(2000, 0.90, 6500, 50, 0)).reason());
    assertEquals(0, c.run());
    c.onOutcome(good(2000));
    assertEquals("no-vote-timing", c.onOutcome(ebNet(2000, true, 0.0, -1, 0, 0)).reason());
    assertEquals(2000, c.wouldTxs());
    assertEquals(0, c.run());
  }

  @Test
  void floorAndCeilingHold() {
    ForgeEbAdaptive low = controller(Mode.SHADOW, 1000);
    low.onOutcome(eb(1000, 0.50, 5000, 50, 0));
    assertEquals(1000, low.wouldTxs(), "never below the floor");

    ForgeEbAdaptive top = controller(Mode.SHADOW, 7900);
    for (int i = 0; i < 5; i++) {
      top.onOutcome(good(7900));
    }
    assertEquals(8000, top.wouldTxs(), "clamped to the ceiling");
    for (int i = 0; i < 5; i++) {
      top.onOutcome(good(8000));
    }
    assertEquals(8000, top.wouldTxs());

    // The protocol bound lowers the ceiling.
    ForgeEbAdaptive bounded =
        new ForgeEbAdaptive(
            config(Mode.SHADOW, 2000, 0, Map.of(ForgeEbAdaptive.MODE_PROPERTY + ".protocolMaxTxs", "2100")),
            null,
            () -> 2000);
    for (int i = 0; i < 5; i++) {
      bounded.onOutcome(good(2000));
    }
    assertEquals(2100, bounded.wouldTxs());
  }

  @Test
  void anEbFarUnderItsCapNeitherRaisesNorResets() {
    ForgeEbAdaptive c = controller(Mode.SHADOW, 2000);
    for (int i = 0; i < 4; i++) {
      c.onOutcome(good(2000));
    }
    Outcome small = new Outcome("rb", 300, 240_000, 2000, true, 0.95, 0.75, 50, 3000, 0);
    assertTrue(c.onOutcome(small).reason().startsWith("small-eb"));
    assertEquals(4, c.run());
    assertEquals("raise", c.onOutcome(good(2000)).action());
  }

  @Test
  void anEbThatFilledItsByteCapIsInformativeUnderTheTxCap() {
    ForgeEbAdaptive c = controller(Mode.SHADOW, 2000);
    Outcome filled = new Outcome("rb", 300, 950_000, 2000, 1_000_000, true, 0.95, 0.75, 50, 3000, 0);
    assertTrue(!c.onOutcome(filled).reason().startsWith("small-eb"));
    assertEquals(1, c.run());
    Outcome notFilled = new Outcome("rb", 300, 400_000, 2000, 1_000_000, true, 0.95, 0.75, 50, 3000, 0);
    assertTrue(c.onOutcome(notFilled).reason().startsWith("small-eb"));
  }

  @Test
  void theByteCapFollowsWhenConfigured() {
    ForgeEbAdaptive c =
        new ForgeEbAdaptive(config(Mode.SHADOW, 2000, 1_000_000, Map.of()), null, () -> 2000);
    assertEquals(1_000_000, c.wouldBytes());
    c.onOutcome(eb(2000, 0.5, 5000, 50, 0));
    assertEquals(500_000, c.wouldBytes());
    ForgeEbAdaptive off = controller(Mode.SHADOW, 2000);
    off.onOutcome(eb(2000, 0.5, 5000, 50, 0));
    assertEquals(0, off.wouldBytes(), "an off byte cap stays off");
  }

  @Test
  void shadowAppliesNothingApplyDoes() {
    ForgeEbAdaptive shadow = controller(Mode.SHADOW, 2000);
    ForgeEbAdaptive.install(shadow);
    try {
      shadow.onOutcome(eb(2000, 0.5, 5000, 50, 0));
      assertEquals(1000, shadow.wouldTxs());
      assertEquals(2000, ForgeEbAdaptive.effectiveMaxTxs(2000), "shadow: the fixed cap stays");
      assertEquals(2000, shadow.appliedTxs());
    } finally {
      ForgeEbAdaptive.install(null);
    }
    ForgeEbAdaptive apply = controller(Mode.APPLY, 2000);
    ForgeEbAdaptive.install(apply);
    try {
      apply.onOutcome(eb(2000, 0.5, 5000, 50, 0));
      assertEquals(1000, ForgeEbAdaptive.effectiveMaxTxs(2000), "apply: the learned cap");
      assertEquals(1000, apply.appliedTxs());
    } finally {
      ForgeEbAdaptive.install(null);
    }
    assertEquals(2000, ForgeEbAdaptive.effectiveMaxTxs(2000), "none installed: untouched");
  }

  @Test
  void shadowNeverLearnsPastTheFixedCapPlusOneStep() {
    // With a fixed cap of 2000 the forge never builds a bigger EB, so nothing above 2000 is tested.
    ForgeEbAdaptive c = controller(Mode.SHADOW, 2000);
    for (int i = 0; i < 5; i++) {
      c.onOutcome(good(2000));
    }
    assertEquals(2250, c.wouldTxs());
    for (int i = 0; i < 20; i++) {
      c.onOutcome(good(2000)); // EBs of 2000 txs cannot vouch for 2250 or more
    }
    assertEquals(2250, c.wouldTxs(), "no rise beyond fixed cap + one step");
  }

  @Test
  void shadowStillLearnsCutsBelowTheFixedCap() {
    ForgeEbAdaptive c = controller(Mode.SHADOW, 4000);
    c.onOutcome(eb(4000, 0.1, 5000, 50, 0));
    assertEquals(2000, c.wouldTxs());
    // An EB of 4000 certifying shows 2250 would have done: a raise is judged against the lower
    // cap, so the run counts.
    for (int i = 0; i < 5; i++) {
      c.onOutcome(good(4000));
    }
    assertEquals(2250, c.wouldTxs());
  }

  @Test
  void applyJudgesTheFillAgainstTheCapItForged() {
    ForgeEbAdaptive c = controller(Mode.APPLY, 2000);
    for (int i = 0; i < 5; i++) {
      c.onOutcome(good(2000));
    }
    assertEquals(2250, c.wouldTxs());
    for (int i = 0; i < 5; i++) {
      c.onOutcome(good(2250));
    }
    assertEquals(2500, c.wouldTxs(), "apply tests what it applies, so it keeps climbing");
  }

  @Test
  void applyStartsAtTheFixedCapWhenTheSavedStateCameFromShadow(@TempDir Path dir) {
    Path file = dir.resolve("state.properties");
    ForgeEbAdaptive shadow = new ForgeEbAdaptive(config(Mode.SHADOW, 2000, 0, Map.of()), file, () -> 2000);
    for (int i = 0; i < 5; i++) {
      shadow.onOutcome(good(2000));
    }
    assertEquals(2250, shadow.wouldTxs());
    shadow.flush();
    ForgeEbAdaptive apply = new ForgeEbAdaptive(config(Mode.APPLY, 2000, 0, Map.of()), file, () -> 2000);
    assertEquals(2000, apply.wouldTxs(), "a shadow-learned cap was never applied");
    // Apply's own state does restore.
    for (int i = 0; i < 5; i++) {
      apply.onOutcome(good(2000));
    }
    apply.flush();
    ForgeEbAdaptive again = new ForgeEbAdaptive(config(Mode.APPLY, 2000, 0, Map.of()), file, () -> 2000);
    assertEquals(2250, again.wouldTxs());
  }

  @Test
  void theFloorAndStartNeverLieAboveTheConfiguredCap() {
    Config c = config(Mode.APPLY, 500, 100_000, Map.of());
    assertEquals(500, c.startTxs(), "start <= the fixed cap");
    assertEquals(500, c.floorTxs(), "floor <= the fixed cap");
    assertEquals(100_000, c.startBytes());
    assertEquals(100_000, c.bytesFloor());
    ForgeEbAdaptive a = new ForgeEbAdaptive(c, null, () -> 500);
    a.onOutcome(eb(500, 0.1, 5000, 50, 0));
    assertEquals(500, a.wouldTxs(), "a cut cannot go below the floor, which is the fixed cap");
    assertEquals(100_000, a.wouldBytes());
  }

  @Test
  void modeParsingDefaultsToShadow() {
    assertEquals(Mode.SHADOW, Mode.parse(null));
    assertEquals(Mode.SHADOW, Mode.parse("garbage"));
    assertEquals(Mode.APPLY, Mode.parse("Apply"));
    assertEquals(Mode.OFF, Mode.parse("off"));
  }

  @Test
  void p90IsNearestRank() {
    assertEquals(-1, ForgeEbAdaptive.p90(new long[0]));
    assertEquals(9, ForgeEbAdaptive.p90(new long[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10}));
    assertEquals(9000, ForgeEbAdaptive.p90(new long[] {1000, 9000, 2000, 3000, 4000, 5000, 6000, 7000, 8000, 10000}));
  }

  @Test
  void stateSurvivesARestart(@TempDir Path dir) {
    Path file = dir.resolve("nested/eb-adaptive-state.properties");
    Config cfg = config(Mode.SHADOW, 2000, 0, Map.of());
    ForgeEbAdaptive first = new ForgeEbAdaptive(cfg, file, () -> 2000);
    for (int i = 0; i < 5; i++) {
      first.onOutcome(good(2000));
    }
    first.onOutcome(good(2250));
    first.onOutcome(good(2250));
    assertEquals(2250, first.wouldTxs());
    first.flush();
    assertTrue(Files.isRegularFile(file));

    ForgeEbAdaptive second = new ForgeEbAdaptive(cfg, file, () -> 2000);
    assertEquals(2250, second.wouldTxs(), "a reload does not reset to the start");
    assertEquals(2, second.run());
    assertEquals(first.lastOutcomes(), second.lastOutcomes());
  }

  @Test
  void aRestoredShadowCapIsClampedToTheFixedCapPlusOneStep(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("state.properties");
    Files.writeString(file, "mode=shadow\nwould=7000\nrun=0\n");
    ForgeEbAdaptive c = new ForgeEbAdaptive(config(Mode.SHADOW, 2000, 0, Map.of()), file, () -> 2000);
    assertEquals(2250, c.wouldTxs());
  }

  @Test
  void aCorruptStateFileFallsBackToTheStart(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("state.properties");
    Files.writeString(file, "would=not-a-number\n");
    ForgeEbAdaptive c = new ForgeEbAdaptive(config(Mode.SHADOW, 2000, 0, Map.of()), file, () -> 2000);
    assertEquals(2000, c.wouldTxs());
  }

  @Test
  void restoredStateIsClampedToTheBounds(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("state.properties");
    Files.writeString(file, "mode=apply\nwould=99999\nrun=0\n");
    ForgeEbAdaptive c = new ForgeEbAdaptive(config(Mode.APPLY, 2000, 0, Map.of()), file, () -> 2000);
    assertEquals(8000, c.wouldTxs());
  }
}
