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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilEntityFlags.Mode;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The {@code --mithril-mode} scope: parsing, history-posture defaults, and entity gating. */
final class MithrilModeTest {

  @Test
  void parseAcceptsTheThreeWireNamesCaseInsensitively() {
    assertEquals(MithrilMode.SIGMA_ONLY, MithrilMode.parse("sigma-only"));
    assertEquals(MithrilMode.SIGMA_ONLY, MithrilMode.parse("  SIGMA-ONLY "));
    assertEquals(MithrilMode.FULL, MithrilMode.parse("full"));
    assertEquals(MithrilMode.ADDITIVE, MithrilMode.parse("Additive"));
  }

  @Test
  void parseBlankMeansNotGiven() {
    assertNull(MithrilMode.parse(null), "unset flag resolves to the history-posture default");
    assertNull(MithrilMode.parse(""), "blank resolves to the history-posture default");
    assertNull(MithrilMode.parse("   "), "blank resolves to the history-posture default");
  }

  @Test
  void parseUnknownFailsFast() {
    assertThrows(
        IllegalArgumentException.class,
        () -> MithrilMode.parse("pruned"),
        "a typo must never silently sign a different entity set");
  }

  @Test
  void defaultIsFullOnArchivalAndSigmaOnlyOtherwise() {
    assertEquals(
        MithrilMode.FULL,
        MithrilMode.defaultFor(false, false),
        "archival [0, N]: no snapshot, no retention");
    assertEquals(
        MithrilMode.SIGMA_ONLY,
        MithrilMode.defaultFor(true, false),
        "snapshot-booted defaults to sigma-only");
    assertEquals(
        MithrilMode.SIGMA_ONLY,
        MithrilMode.defaultFor(false, true),
        "pruned (--history-retention) defaults to sigma-only");
    assertEquals(
        MithrilMode.SIGMA_ONLY,
        MithrilMode.defaultFor(true, true),
        "snapshot-booted and pruned defaults to sigma-only");
  }

  @Test
  void explicitFlagAlwaysWinsOverThePostureDefault() {
    assertEquals(
        MithrilMode.ADDITIVE,
        MithrilMode.resolve("additive", true, true),
        "explicit additive on a pruned node stays additive");
    assertEquals(
        MithrilMode.SIGMA_ONLY,
        MithrilMode.resolve("sigma-only", false, false),
        "explicit sigma-only on an archival node stays sigma-only");
    assertEquals(
        MithrilMode.FULL,
        MithrilMode.resolve(null, false, false),
        "absent flag on archival is full");
    assertEquals(
        MithrilMode.SIGMA_ONLY,
        MithrilMode.resolve(null, true, false),
        "absent flag on snapshot-booted is sigma-only");
  }

  @Test
  void sigmaOnlySignsTheTwoStakeDistributionsOnly() {
    assertEquals(Mode.SIGN, MithrilMode.SIGMA_ONLY.defaultFor(SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION));
    assertEquals(Mode.SIGN, MithrilMode.SIGMA_ONLY.defaultFor(SignedEntityKind.CARDANO_STAKE_DISTRIBUTION));
    assertEquals(Mode.OFF, MithrilMode.SIGMA_ONLY.defaultFor(SignedEntityKind.CARDANO_DATABASE));
    assertEquals(Mode.OFF, MithrilMode.SIGMA_ONLY.defaultFor(SignedEntityKind.CARDANO_TRANSACTIONS));
  }

  @Test
  void fullAndAdditiveSignEverything() {
    for (MithrilMode mode : new MithrilMode[] {MithrilMode.FULL, MithrilMode.ADDITIVE}) {
      for (SignedEntityKind kind : SignedEntityKind.values()) {
        assertEquals(
            Mode.SIGN, mode.defaultFor(kind), mode.wireName() + " defaults " + kind + " to SIGN");
      }
    }
  }

  @Test
  void modeFlagsResolveWithExplicitPerEntityFlagsWinning() {
    Map<String, String> props = new HashMap<>();
    MithrilEntityFlags flags = MithrilEntityFlags.resolve(props::get, MithrilMode.FULL);
    assertEquals(
        new MithrilEntityFlags(Mode.SIGN, Mode.SIGN, Mode.SIGN, Mode.SIGN),
        flags,
        "full with no explicit flags signs everything");

    props.put(
        MithrilEntityFlags.propertyName(SignedEntityKind.CARDANO_STAKE_DISTRIBUTION), "off");
    flags = MithrilEntityFlags.resolve(props::get, MithrilMode.FULL);
    assertEquals(
        Mode.OFF,
        flags.csd(),
        "an explicit per-entity flag overrides the mode default for that entity");
    assertEquals(Mode.SIGN, flags.ctx(), "the other entities still follow the mode");

    MithrilEntityFlags sigmaOnly = MithrilEntityFlags.resolve(new HashMap<String, String>()::get,
        MithrilMode.SIGMA_ONLY);
    assertEquals(Mode.SIGN, sigmaOnly.msd());
    assertEquals(Mode.SIGN, sigmaOnly.csd());
    assertEquals(Mode.OFF, sigmaOnly.cdb());
    assertEquals(Mode.OFF, sigmaOnly.ctx());
  }

  @Test
  void msdIsNeverOffUnderAnyMode() {
    Map<String, String> props = new HashMap<>();
    props.put(MithrilEntityFlags.propertyName(SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION), "off");
    for (MithrilMode mode : MithrilMode.values()) {
      assertEquals(
          Mode.SIGN,
          MithrilEntityFlags.resolve(props::get, mode).msd(),
          "msd=off is forced back to SIGN under " + mode.wireName());
    }
  }

  @Test
  void nullModeKeepsThePreModeDefaults() {
    MithrilEntityFlags flags =
        MithrilEntityFlags.resolve(new HashMap<String, String>()::get, null);
    assertEquals(
        new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.OFF, Mode.OFF),
        flags,
        "a null mode is the pre-mode behaviour byte for byte");
  }

  @Test
  void everyModeNamesEveryEntityForCoverage() {
    for (MithrilMode mode : MithrilMode.values()) {
      for (SignedEntityKind kind : SignedEntityKind.values()) {
        assertTrue(
            mode.defaultFor(kind) == Mode.SIGN || mode.defaultFor(kind) == Mode.OFF,
            "every (mode, entity) pair has an explicit posture");
      }
    }
  }
}
