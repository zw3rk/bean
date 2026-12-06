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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.PParamUpdateGrammar;
import com.zw3rk.bean.consensus.leios.LeiosParams;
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

  /** A {@code protocol_param_update} map carrying only key 44 ({@code #6.30([n, d])}). */
  private static byte[] quorumUpdate(long numerator, long denominator) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(44)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(numerator) // a negative long is the Word64 above 2^63-1
        .writeUInt(denominator)
        .toByteArray();
  }

  // AD47 (+): a valid enacted threshold whose reduced Word64 terms exceed 2^63-1 derives (it used to
  // throw in longValueExact, refusing the boundary and keeping the old tau). The derived tau is the
  // exact threshold rounded UP at 2^-62, so the quorum test never accepts less than the chain's.
  @Test
  void ad47_anEnactedThresholdWithTermsAbove2Pow63Derives() {
    LeiosParamsSchedule s = new LeiosParamsSchedule(UNGOVERNED, 1_000, 90_112);
    // (2^64 - 2) / (2^64 - 1): both terms above Long.MAX_VALUE, reduced.
    s.enact(5, List.of(quorumUpdate(-2L, -1L)));
    LeiosParams before = s.paramsFor(4);
    LeiosParams after = s.paramsFor(5);
    assertEquals(3, before.tauNum());
    assertEquals(4, before.tauDen(), "before the entering epoch the old tau holds");
    assertTrue(after.tauNum() > 0 && after.tauNum() <= after.tauDen(), "a fraction in (0,1]");
    // tau' >= tau and tau' - tau < 2^-62: tauNum/tauDen vs (2^64-2)/(2^64-1).
    java.math.BigInteger n = java.math.BigInteger.valueOf(after.tauNum());
    java.math.BigInteger d = java.math.BigInteger.valueOf(after.tauDen());
    java.math.BigInteger exactN = java.math.BigInteger.TWO.pow(64).subtract(java.math.BigInteger.TWO);
    java.math.BigInteger exactD = java.math.BigInteger.TWO.pow(64).subtract(java.math.BigInteger.ONE);
    assertTrue(n.multiply(exactD).compareTo(exactN.multiply(d)) >= 0, "never below the exact tau");
    // (+) a small threshold is carried exactly, as before.
    s.enact(6, List.of(quorumUpdate(2, 3)));
    assertEquals(2, s.paramsFor(6).tauNum());
    assertEquals(3, s.paramsFor(6).tauDen());
  }

  // AD47 (-): a threshold that is not a fraction in (0,1] is still refused (the enactment throws and
  // leaves the schedule as it was), and a zero denominator never reaches a long.
  @Test
  void ad47_aThresholdAboveOneStaysRefused() {
    LeiosParamsSchedule s = new LeiosParamsSchedule(UNGOVERNED, 1_000, 90_112);
    assertThrows(RuntimeException.class, () -> s.enact(5, List.of(quorumUpdate(-1L, -2L))));
    assertEquals(3, s.paramsFor(5).tauNum(), "the old tau still holds");
    assertThrows(RuntimeException.class, () -> s.enact(5, List.of(quorumUpdate(1, 0))));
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
