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

import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * {@link MithrilSignerLoop.TickOutcome}'s full ordinal order (interface freeze S0, plan §4 I1 "New
 * TickOutcome values per entity"). Locks the complete, exact list — the six pre-existing values
 * untouched, in their original order, followed by the six new S0 additions in declaration order —
 * so a future edit to this enum cannot silently reorder or drop a constant that {@link
 * MithrilSignerLoop}'s {@code rank()} / {@code moreSignificant} (both outside S0's scope) or a
 * persisted {@link BeaconLedger} record depend on by ordinal.
 */
final class TickOutcomeOrderingTest {

  @Test
  void fullOrdinalOrderIsExactlyThis() {
    List<String> expected =
        List.of(
            "INIT",
            "REGISTERED",
            "ENTITY_NOT_ADVERTISED",
            "REGISTRATION_BLOCKED",
            "NO_OPEN_MESSAGE",
            "CARDANO_DATABASE_UNAVAILABLE",
            "ALREADY_SIGNED",
            "NOT_ELIGIBLE",
            "LOTTERY_LOST",
            "SIGNED",
            "ERROR",
            "CARDANO_STAKE_DISTRIBUTION_UNAVAILABLE",
            "CARDANO_TRANSACTIONS_UNAVAILABLE",
            "CARDANO_STAKE_DISTRIBUTION_DISABLED",
            "CARDANO_TRANSACTIONS_DISABLED",
            "CARDANO_DATABASE_DISABLED",
            "SHADOW_ONLY");
    List<String> actual =
        java.util.Arrays.stream(MithrilSignerLoop.TickOutcome.values())
            .map(Enum::name)
            .collect(Collectors.toList());
    assertEquals(expected, actual);
  }

  @Test
  void everyPreS0ValueKeepsItsOriginalOrdinal() {
    // The six values that existed before this interface freeze must not move — anything already
    // persisted or logged by ordinal (or compared via the existing rank()/moreSignificant, both
    // outside S0's scope) must keep meaning what it always meant.
    assertEquals(0, MithrilSignerLoop.TickOutcome.INIT.ordinal());
    assertEquals(1, MithrilSignerLoop.TickOutcome.REGISTERED.ordinal());
    assertEquals(2, MithrilSignerLoop.TickOutcome.ENTITY_NOT_ADVERTISED.ordinal());
    assertEquals(3, MithrilSignerLoop.TickOutcome.REGISTRATION_BLOCKED.ordinal());
    assertEquals(4, MithrilSignerLoop.TickOutcome.NO_OPEN_MESSAGE.ordinal());
    assertEquals(5, MithrilSignerLoop.TickOutcome.CARDANO_DATABASE_UNAVAILABLE.ordinal());
    assertEquals(6, MithrilSignerLoop.TickOutcome.ALREADY_SIGNED.ordinal());
    assertEquals(7, MithrilSignerLoop.TickOutcome.NOT_ELIGIBLE.ordinal());
    assertEquals(8, MithrilSignerLoop.TickOutcome.LOTTERY_LOST.ordinal());
    assertEquals(9, MithrilSignerLoop.TickOutcome.SIGNED.ordinal());
    assertEquals(10, MithrilSignerLoop.TickOutcome.ERROR.ordinal());
  }

  @Test
  void theSixNewS0ValuesAreAllPresentAndDistinct() {
    var newOnes =
        java.util.EnumSet.of(
            MithrilSignerLoop.TickOutcome.CARDANO_STAKE_DISTRIBUTION_UNAVAILABLE,
            MithrilSignerLoop.TickOutcome.CARDANO_TRANSACTIONS_UNAVAILABLE,
            MithrilSignerLoop.TickOutcome.CARDANO_STAKE_DISTRIBUTION_DISABLED,
            MithrilSignerLoop.TickOutcome.CARDANO_TRANSACTIONS_DISABLED,
            MithrilSignerLoop.TickOutcome.CARDANO_DATABASE_DISABLED,
            MithrilSignerLoop.TickOutcome.SHADOW_ONLY);
    assertEquals(6, newOnes.size());
  }
}
