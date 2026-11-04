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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.node.forge.ForgeBodyPrebuild;
import com.zw3rk.bean.node.forge.ForgePendingWait;
import com.zw3rk.bean.node.forge.ForgePhaseTimers;
import com.zw3rk.bean.node.forge.ForgeReconcileWait;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The live Leios producer's flags, checked in as {@code producer-profiles/darwin2-leios.properties}
 * (mirror of the supervisor script), must leave every forge fast path ACTIVE. The profile's system
 * properties are applied for the duration of each test and restored afterwards. Two regressions
 * motivate this: a poison bench silently disabled the body pre-build, and the reference-script
 * walks looked each input up four times. Both only showed up on the live host.
 */
final class ProducerProfileContractTest {

  private static final String PROFILE = "/producer-profiles/darwin2-leios.properties";

  private static final String COMPOSITION_SEED =
      com.zw3rk.bean.node.forge.ForgeEbComposition.SEED_PROPERTY;

  /** A seed whose first draw gives the fixture a non-trivial EB share. */
  private static final String FIXTURE_SEED = "1";

  private final Map<String, String> saved = new HashMap<>();
  private Properties profile;

  @BeforeEach
  void applyProfile() throws IOException {
    profile = new Properties();
    try (InputStream in = ProducerProfileContractTest.class.getResourceAsStream(PROFILE)) {
      assertNotNull(in, PROFILE);
      profile.load(in);
    }
    for (String key : profile.stringPropertyNames()) {
      if (key.startsWith("cli.") || "<elided>".equals(profile.getProperty(key))) {
        continue;
      }
      saved.put(key, System.getProperty(key));
      System.setProperty(key, profile.getProperty(key));
    }
    // Fixture repair: the profile's ebTxCountRange draws each EB's target tx count from a
    // SecureRandom, and a small draw left the walk-budget fixture's EB share trivial in ~9% of
    // runs. A fixed seed makes the draw (and the test) deterministic; the live flags are unchanged.
    saved.put(COMPOSITION_SEED, System.getProperty(COMPOSITION_SEED));
    System.setProperty(COMPOSITION_SEED, FIXTURE_SEED);
    ForgePhaseTimers.resetForTest(); // re-read cardano.bean.forge.phaseTimers
  }

  @AfterEach
  void restoreProperties() {
    saved.forEach(
        (key, old) -> {
          if (old == null) {
            System.clearProperty(key);
          } else {
            System.setProperty(key, old);
          }
        });
    ForgePhaseTimers.resetForTest();
  }

  @Test
  void editTripwire_theProfileStillCarriesTheFlagsTheFastPathChecksRelyOn() {
    // A tripwire against editing the profile into something vacuous; completeness against the
    // supervisor is `make producer-profile-check`.
    assertEquals("true", profile.getProperty("cardano.bean.forge.poisonBench"));
    assertEquals("true", profile.getProperty("cardano.bean.forge.phaseTimers"));
    assertEquals("monitor", profile.getProperty("cardano.bean.forge.partitionVeto"));
    assertEquals("20000", profile.getProperty("cardano.bean.mempool.txcount"));
    assertEquals("134217728", profile.getProperty("cardano.bean.mempool.bytes"));
    assertEquals("false", profile.getProperty("cardano.bean.leios.eb.enforce"));
    assertTrue(profile.getProperty("cli.forge").contains("--forge-spin-to-boundary"));
    assertTrue(profile.getProperty("cli.forge").contains("--forge-veto-ahead-fork enforce"));
  }

  @Test
  void everyForgeFastPathIsActiveUnderTheLiveProfile() {
    // The wiring's own switches, read the way the producer reads them.
    boolean benchEnforcing = ProducerWiring.poisonBenchEnabled();
    assertTrue(benchEnforcing, "the profile enforces the poison bench");
    assertTrue(ForgePhaseTimers.enabled(), "phase timers are on");
    long prebuildMs = ForgeBodyPrebuild.configuredPrebuildMs();
    long waitMs = ForgePendingWait.configuredWaitMs();
    assertEquals(400L, prebuildMs, "the pre-build lead is not overridden by the profile");
    assertEquals(400L, waitMs, "the pending wait is not overridden by the profile");
    assertEquals(
        600L,
        ForgeReconcileWait.configuredWaitMs(),
        "the E27 reconcile wait is 600 ms in the live profile");

    // Pre-build: the production body wiring, with the poison bench present, keeps it enabled.
    Regression_forge_work_budget.Rig rig =
        new Regression_forge_work_budget.Rig(prebuildMs, benchEnforcing);
    assertTrue(rig.body.prebuild().enabled(), "pre-build enabled under the live profile");
    assertEquals(400L, rig.body.prebuild().prebuildMs());

    // Pending wait: the production gate wrapper wires a gate (it returns the inner gate when off).
    ForgeLoop.ForgeableGate inner = (slot, tip) -> ForgeLoop.Verdict.forgeOn(tip);
    ForgeLoop.ForgeableGate wired =
        ForgePendingWait.wrap(
            inner, null, null, s -> 0L, () -> 0L, null, waitMs, new ForgePendingWait.Stats());
    assertNotSame(inner, wired, "the pending-block wait is wired");

    // Walk memo: the lookup budget holds when the production body builder runs under the profile.
    Regression_forge_work_budget.runAndAssertWalkBudget(rig);

    // The boot line says all of that, from the same predicates.
    Matcher spin =
        Pattern.compile("--forge-spin-pre-boundary-ms (\\d+)")
            .matcher(profile.getProperty("cli.forge"));
    assertTrue(spin.find());
    assertEquals(
        "⚒️  forge fast paths: prebuild=on(400ms, schedule=yes) pendingWait=on(400ms)"
            + " poisonBench=on phaseTimers=on spinToBoundary=on(25ms)"
            // Plan item 2: off in the live profile until a measured deploy turns it on.
            + " prebuildEb=off(prebuildEb=false)"
            // Item 4a: likewise off until measured.
            + " prebuildRearm=off(prebuildRearm=false)"
            // Plan item 1: OWNER 2026-11-03 A/B on the live line (ref-script lookups ~20k -> ~2k).
            + " txFacts=on(explicit)"
            // Item 3 + 4b: shadow on the live line to count agreement on real data (never forges).
            + " speculative=shadow"
            // E27: on at 600 ms in the live profile (Fable-approved).
            + " reconcileWait=on(600ms)"
            // E32 A/B: EB capped at 2000 txs so Haskell voters can validate it inside the vote window.
            + " ebMaxTxs=2000 ebMaxClosureBytes=off"
            // OWNER 2026-10-30: size sweep, each EB draws its closure limit from [1 MB, 2 MB].
            + " ebClosureBytesRange=1000000-2000000"
            // OWNER 2026-11-03: joint (count, bytes) sweep over the whole protocol space; the count
            // range is clamped to the live references capacity (~8,555 minimum-size txs).
            + " ebTxCountRange=64-9000 ebComposition=joint ebJointTxBytes=220-16384",
        ForgeFastPaths.line(
            rig.body,
            prebuildMs,
            true,
            true,
            waitMs,
            true,
            benchEnforcing,
            true,
            Long.parseLong(spin.group(1)),
            ForgeReconcileWait.configuredWaitMs()));
  }
}
