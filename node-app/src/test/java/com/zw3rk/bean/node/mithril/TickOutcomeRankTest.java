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

import com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link MithrilSignerLoop#rank} / {@link MithrilSignerLoop#moreSignificant} (round-2 architect
 * decision, plan §8 item 8 — the "explicit TickOutcome ranks" half left open by S0b's prior round;
 * resolved by a narrowly-scoped, supervisor-approved edit to {@code MithrilSignerLoop.java} — see
 * the in-code note preceding the {@code TickOutcome} enum). Pins the full 17-value rank table so a
 * future edit cannot silently change a rank; a new, unranked {@code TickOutcome} already fails to
 * compile ({@code rank}'s {@code switch} is an exhaustive expression with no {@code default}), and
 * this test additionally pins every existing value's rank by name. {@link TickOutcomeOrderingTest}
 * (pre-existing, not edited here) is unrelated — it pins ordinals only, never {@code rank()}.
 */
final class TickOutcomeRankTest {

  private static final Map<TickOutcome, Integer> EXPECTED =
      Map.ofEntries(
          Map.entry(TickOutcome.SIGNED, 6),
          Map.entry(TickOutcome.LOTTERY_LOST, 5),
          Map.entry(TickOutcome.NOT_ELIGIBLE, 4),
          Map.entry(TickOutcome.SHADOW_ONLY, 4),
          Map.entry(TickOutcome.CARDANO_DATABASE_UNAVAILABLE, 3),
          Map.entry(TickOutcome.CARDANO_STAKE_DISTRIBUTION_UNAVAILABLE, 3),
          Map.entry(TickOutcome.CARDANO_TRANSACTIONS_UNAVAILABLE, 3),
          Map.entry(TickOutcome.ALREADY_SIGNED, 2),
          Map.entry(TickOutcome.NO_OPEN_MESSAGE, 1),
          Map.entry(TickOutcome.INIT, 0),
          Map.entry(TickOutcome.REGISTERED, 0),
          Map.entry(TickOutcome.ENTITY_NOT_ADVERTISED, 0),
          Map.entry(TickOutcome.REGISTRATION_BLOCKED, 0),
          Map.entry(TickOutcome.ERROR, 0),
          Map.entry(TickOutcome.CARDANO_STAKE_DISTRIBUTION_DISABLED, 0),
          Map.entry(TickOutcome.CARDANO_TRANSACTIONS_DISABLED, 0),
          Map.entry(TickOutcome.CARDANO_DATABASE_DISABLED, 0));

  @Test
  void rankMatchesTheFullTableForAllSeventeenValues() {
    assertEquals(
        17, TickOutcome.values().length, "this table must cover every TickOutcome value (17)");
    assertEquals(EXPECTED.keySet().size(), TickOutcome.values().length);
    for (TickOutcome o : TickOutcome.values()) {
      assertEquals(EXPECTED.get(o), MithrilSignerLoop.rank(o), "rank(" + o + ")");
    }
  }

  @Test
  void theThreeUnavailableValuesTieAtThree() {
    int databaseUnavailable = MithrilSignerLoop.rank(TickOutcome.CARDANO_DATABASE_UNAVAILABLE);
    assertEquals(3, databaseUnavailable);
    assertEquals(
        databaseUnavailable,
        MithrilSignerLoop.rank(TickOutcome.CARDANO_TRANSACTIONS_UNAVAILABLE),
        "CARDANO_TRANSACTIONS_UNAVAILABLE must rank equal to CARDANO_DATABASE_UNAVAILABLE");
    assertEquals(
        databaseUnavailable,
        MithrilSignerLoop.rank(TickOutcome.CARDANO_STAKE_DISTRIBUTION_UNAVAILABLE),
        "CARDANO_STAKE_DISTRIBUTION_UNAVAILABLE must rank equal to"
            + " CARDANO_DATABASE_UNAVAILABLE");
  }

  @Test
  void moreSignificantPicksShadowOnlyOverAnUnavailableUnableEntity() {
    assertEquals(
        TickOutcome.SHADOW_ONLY,
        MithrilSignerLoop.moreSignificant(
            TickOutcome.SHADOW_ONLY, TickOutcome.CARDANO_TRANSACTIONS_UNAVAILABLE),
        "a computed-and-compared shadow result outranks an unattempted/unavailable entity");
  }

  @Test
  void moreSignificantPicksLotteryLostOverShadowOnly() {
    assertEquals(
        TickOutcome.LOTTERY_LOST,
        MithrilSignerLoop.moreSignificant(TickOutcome.LOTTERY_LOST, TickOutcome.SHADOW_ONLY),
        "an actual lottery attempt outranks a shadow-only comparison");
  }

  @Test
  void moreSignificantPicksNoOpenMessageOverADisabledEntity() {
    assertEquals(
        TickOutcome.NO_OPEN_MESSAGE,
        MithrilSignerLoop.moreSignificant(
            TickOutcome.CARDANO_DATABASE_DISABLED, TickOutcome.NO_OPEN_MESSAGE),
        "an open-but-unsigned message outranks deliberate non-participation");
  }
}
