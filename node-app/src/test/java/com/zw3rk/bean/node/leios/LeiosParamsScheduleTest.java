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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.PParamUpdateGrammar;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.DijkstraGenesis.LeiosGenesisParams;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * LEI30-1: the schedule exposes the governed {@code maxEndorserBlockExecutionUnits} (update key 47)
 * per epoch for the EB forge. Ungoverned (non-positive) budgets read as {@link Long#MAX_VALUE} — no
 * budget — so the forge packs exactly as before until a key-47 update is enacted.
 */
final class LeiosParamsScheduleTest {

  private static final LeiosGenesisParams UNGOVERNED =
      new LeiosGenesisParams(
          1_000, 4_000, 40_000, 900, Ratio.of(3, 4), 100_000, 1_000_000, 0, 0, 4_000_000);

  private static final LeiosGenesisParams GOVERNED =
      new LeiosGenesisParams(
          1_000, 4_000, 40_000, 900, Ratio.of(3, 4), 100_000, 1_000_000, 5_000, 7_000, 4_000_000);

  @BeforeEach
  @AfterEach
  void narrow() {
    PParamUpdateGrammar.useWiderUpdateKeys(false);
  }

  @Test
  void ungovernedBudgetsAreUnlimited() {
    LeiosParamsSchedule s = new LeiosParamsSchedule(UNGOVERNED, 1_000, 90_112);
    for (long epoch : new long[] {0, 4, 5, 100}) {
      assertEquals(Long.MAX_VALUE, s.maxEbExUnitsMemFor(epoch), "ungoverned mem is no budget");
      assertEquals(Long.MAX_VALUE, s.maxEbExUnitsStepsFor(epoch), "ungoverned steps is no budget");
    }
  }

  @Test
  void genesisBudgetsHoldForEveryEpoch() {
    LeiosParamsSchedule s = new LeiosParamsSchedule(GOVERNED, 1_000, 90_112);
    assertEquals(5_000, s.maxEbExUnitsMemFor(0));
    assertEquals(7_000, s.maxEbExUnitsStepsFor(0));
    assertEquals(5_000, s.maxEbExUnitsMemFor(42));
    assertEquals(7_000, s.maxEbExUnitsStepsFor(42));
  }

  @Test
  void anEnactedKey47UpdateMovesTheBudgetsFromItsEpoch() {
    LeiosParamsSchedule s = new LeiosParamsSchedule(UNGOVERNED, 1_000, 90_112);
    s.enact(5, List.of(exUnitsUpdate(11_000, 13_000)));
    assertEquals(Long.MAX_VALUE, s.maxEbExUnitsMemFor(4), "before the entering epoch");
    assertEquals(Long.MAX_VALUE, s.maxEbExUnitsStepsFor(4));
    assertEquals(11_000, s.maxEbExUnitsMemFor(5), "in force from the entering epoch");
    assertEquals(13_000, s.maxEbExUnitsStepsFor(5));
    assertEquals(11_000, s.maxEbExUnitsMemFor(6));
    assertEquals(13_000, s.maxEbExUnitsStepsFor(6));
  }

  /** A {@code protocol_param_update} map carrying only key 47 ({@code [mem, steps]}). */
  private static byte[] exUnitsUpdate(long mem, long steps) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(47)
        .writeArrayHeader(2)
        .writeUInt(mem)
        .writeUInt(steps)
        .toByteArray();
  }
}
