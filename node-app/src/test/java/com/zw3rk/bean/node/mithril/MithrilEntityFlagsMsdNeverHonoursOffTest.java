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

import com.zw3rk.bean.node.mithril.MithrilEntityFlags.Mode;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Round-2 architect decision item 8 ({@code
 * lode/plan/2026-10-04-mithril-full-signer-implementation.md} §8): "MSD never honours OFF" — {@code
 * cardano.bean.mithril.msd.mode=off} is logged and ignored, consistent with plan §2 decision 5
 * ("MSD and forging are never affected"). This resolves the open question {@link
 * MithrilEntityFlagsTest} (pre-existing, not edited by this workstream) and the carried S0 finding
 * ({@code mithril-r2-S0-findings.md} Low #4) both left open. Every other entity (and MSD's own
 * SHADOW/SIGN values) are unaffected.
 */
final class MithrilEntityFlagsMsdNeverHonoursOffTest {

  @Test
  void msdModeOffIsIgnoredAndResolvesToSign() {
    MithrilEntityFlags flags =
        MithrilEntityFlags.resolve(Map.of("cardano.bean.mithril.msd.mode", "off")::get);
    assertEquals(Mode.SIGN, flags.msd());
    assertEquals(Mode.SIGN, flags.mode(SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION));
  }

  @Test
  void msdModeOffIsIgnoredCaseInsensitively() {
    MithrilEntityFlags flags =
        MithrilEntityFlags.resolve(Map.of("cardano.bean.mithril.msd.mode", "OFF")::get);
    assertEquals(Mode.SIGN, flags.msd());
  }

  @Test
  void msdModeShadowIsStillHonoured() {
    // Only OFF is special-cased (plan §8 item 8 names OFF specifically) — SHADOW for MSD resolves
    // normally, unlike OFF.
    MithrilEntityFlags flags =
        MithrilEntityFlags.resolve(Map.of("cardano.bean.mithril.msd.mode", "shadow")::get);
    assertEquals(Mode.SHADOW, flags.msd());
  }

  @Test
  void msdModeSignIsUnaffected() {
    MithrilEntityFlags flags =
        MithrilEntityFlags.resolve(Map.of("cardano.bean.mithril.msd.mode", "sign")::get);
    assertEquals(Mode.SIGN, flags.msd());
  }

  @Test
  void otherEntitiesStillHonourOffNormally() {
    // The MSD-specific override must not leak into csd/cdb/ctx.
    Map<String, String> props =
        Map.of(
            "cardano.bean.mithril.msd.mode", "off",
            "cardano.bean.mithril.csd.mode", "off",
            "cardano.bean.mithril.cdb.mode", "off",
            "cardano.bean.mithril.ctx.mode", "off");
    MithrilEntityFlags flags = MithrilEntityFlags.resolve(props::get);
    assertEquals(Mode.SIGN, flags.msd(), "MSD forced back to SIGN despite off");
    assertEquals(Mode.OFF, flags.csd());
    assertEquals(Mode.OFF, flags.cdb());
    assertEquals(Mode.OFF, flags.ctx());
  }

  @Test
  void msdDefaultsToSignWhenUnsetExactlyAsBefore() {
    // Regression guard: the override must not change the already-correct unset-property default.
    MithrilEntityFlags flags = MithrilEntityFlags.resolve(name -> null);
    assertEquals(Mode.SIGN, flags.msd());
  }
}
