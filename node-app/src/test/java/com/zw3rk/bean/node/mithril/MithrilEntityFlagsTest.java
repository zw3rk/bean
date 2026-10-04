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
 * {@link MithrilEntityFlags} parsing and defaults (interface freeze S0, plan §4 I6): MSD defaults
 * to {@link Mode#SIGN} (today's behaviour, unchanged), the three new entities default to {@link
 * Mode#OFF}, every property name is {@code cardano.bean.mithril.<entity>.mode}, and an unrecognised
 * value on one entity falls back to that entity's own default and never throws (REVIEW: {@link
 * #resolve} is reached from {@code MithrilSignerService.startIfEnabled}'s wiring, so a typo must
 * never disable or abort MSD).
 */
final class MithrilEntityFlagsTest {

  @Test
  void propertyNamesMatchTheDocumentedPattern() {
    assertEquals(
        "cardano.bean.mithril.msd.mode",
        MithrilEntityFlags.propertyName(SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION));
    assertEquals(
        "cardano.bean.mithril.csd.mode",
        MithrilEntityFlags.propertyName(SignedEntityKind.CARDANO_STAKE_DISTRIBUTION));
    assertEquals(
        "cardano.bean.mithril.cdb.mode",
        MithrilEntityFlags.propertyName(SignedEntityKind.CARDANO_DATABASE));
    assertEquals(
        "cardano.bean.mithril.ctx.mode",
        MithrilEntityFlags.propertyName(SignedEntityKind.CARDANO_TRANSACTIONS));
  }

  @Test
  void defaultsPreserveTodaysBehaviour() {
    // Unset every property: MSD must still default to SIGN (today's shipped behaviour for the only
    // entity bean signs in production); the three new entities must default to OFF (plan §4 I6 —
    // nothing new is wired into the loop by the interface freeze regardless of this flag).
    MithrilEntityFlags flags = MithrilEntityFlags.resolve(name -> null);
    assertEquals(Mode.SIGN, flags.mode(SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION));
    assertEquals(Mode.OFF, flags.mode(SignedEntityKind.CARDANO_STAKE_DISTRIBUTION));
    assertEquals(Mode.OFF, flags.mode(SignedEntityKind.CARDANO_DATABASE));
    assertEquals(Mode.OFF, flags.mode(SignedEntityKind.CARDANO_TRANSACTIONS));
    assertEquals(Mode.SIGN, flags.msd());
    assertEquals(Mode.OFF, flags.csd());
    assertEquals(Mode.OFF, flags.cdb());
    assertEquals(Mode.OFF, flags.ctx());
  }

  @Test
  void eachEntityIsResolvedIndependentlyAndCaseInsensitively() {
    Map<String, String> props =
        Map.of(
            "cardano.bean.mithril.csd.mode", "shadow",
            "cardano.bean.mithril.ctx.mode", "SIGN",
            "cardano.bean.mithril.cdb.mode", "Off");
    MithrilEntityFlags flags = MithrilEntityFlags.resolve(props::get);
    assertEquals(Mode.SIGN, flags.msd(), "msd property unset — must keep its SIGN default");
    assertEquals(Mode.SHADOW, flags.csd());
    assertEquals(Mode.SIGN, flags.ctx());
    assertEquals(Mode.OFF, flags.cdb());
  }

  @Test
  void anUnrecognisedValueFallsBackToTheEntityDefaultAndNeverThrows() {
    // REVIEW: every property reads "bogus" — each entity must independently fall back to its OWN
    // default (SIGN for MSD, OFF for the rest), not to a shared/first-seen value, and resolve()
    // must not throw (a typo must never disable MSD or abort signer start-up).
    MithrilEntityFlags flags = MithrilEntityFlags.resolve(name -> "bogus");
    assertEquals(Mode.SIGN, flags.msd());
    assertEquals(Mode.OFF, flags.csd());
    assertEquals(Mode.OFF, flags.cdb());
    assertEquals(Mode.OFF, flags.ctx());
  }

  @Test
  void parseItselfReturnsTheFallbackOnAnUnrecognisedValueRatherThanThrowing() {
    assertEquals(Mode.SIGN, MithrilEntityFlags.parse("bogus", Mode.SIGN));
    assertEquals(Mode.OFF, MithrilEntityFlags.parse("bogus", Mode.OFF));
  }

  @Test
  void parseNullYieldsTheSuppliedFallback() {
    assertEquals(Mode.SIGN, MithrilEntityFlags.parse(null, Mode.SIGN));
    assertEquals(Mode.OFF, MithrilEntityFlags.parse(null, Mode.OFF));
  }
}
