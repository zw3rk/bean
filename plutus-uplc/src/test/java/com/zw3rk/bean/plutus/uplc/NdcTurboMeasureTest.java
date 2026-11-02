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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelParts;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.NdcTurboStats.Row;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Positive and negative tests of {@link NdcTurboMeasure} on tiny flat programs built here, so the
 * failure paths of {@code measure} (which the 10,000-script run cannot show: every production
 * script measures) are covered. Flat is written bit by bit: version {@code 1.0.0}, the 4-bit term
 * tags, and the byte-aligning filler.
 */
@Tag("ndc")
@Tag("ndc-turbo")
class NdcTurboMeasureTest {

  /** Plutus Core 1.0.0 program header: three naturals, one byte each. */
  private static final String VERSION = "00000001" + "00000000" + "00000000";

  /**
   * A flat program from its term bits: header, term, then zeros and a one up to a byte boundary.
   */
  private static byte[] flat(String termBits) {
    StringBuilder bits = new StringBuilder(VERSION).append(termBits.replace(" ", ""));
    do {
      bits.append('0');
    } while (bits.length() % 8 != 0);
    bits.setCharAt(bits.length() - 1, '1');
    // the filler is "0* 1": a program already ending on a boundary needs a whole extra byte, which
    // the loop above produced by appending at least one bit.
    byte[] out = new byte[bits.length() / 8];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(bits.substring(8 * i, 8 * i + 8), 2);
    }
    return out;
  }

  /** {@code (con unit ())}: term tag 4, type list [unit = 3], no payload. */
  private static final byte[] UNIT = flat("0100 1 0011 0");

  /** {@code (error)}: term tag 6. */
  private static final byte[] ERROR = flat("0110");

  /** {@code ((\x -> x x) (\x -> x x))}: apply, two lambdas each applying variable 1 to itself. */
  private static final byte[] LOOP =
      flat(
          "0011" // apply
              + "0010 0011 0000 00000001 0000 00000001" // lam (apply (var 1) (var 1))
              + "0010 0011 0000 00000001 0000 00000001");

  private static final int PV = 8;

  private static ExBudget startup() {
    CostModelTemplate template =
        CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V1, PV);
    CostModelParts parts = new NdcTurboMeasure().partsFor(PlutusLanguage.PLUTUS_V1, PV);
    CostModel cost = new CostModel(parts, NdcTurboMeasure.LIMIT, template);
    cost.chargeStartup();
    return cost.total();
  }

  @Test
  void aConstantProgramIsMeasuredWithTheBudgetOfAnIndependentEvaluation() {
    NdcTurboMeasure m = new NdcTurboMeasure();
    Row r = m.measure("unit-v1.flat", "V1", PV, UNIT);
    assertNull(r.error(), r.error());
    assertEquals(UNIT.length, r.sizeBytes());
    assertTrue(r.cpuUs() >= 0 && r.flatUs() >= 0 && r.memBytes() >= 0);

    // The expected budget comes from the PUBLIC entries, a different path than measure() takes.
    CostModelTemplate template =
        CostModelTemplate.forLanguageAndProtocol(PlutusLanguage.PLUTUS_V1, PV);
    CostModelParts parts = m.partsFor(PlutusLanguage.PLUTUS_V1, PV);
    UplcAst.Program p =
        UplcFlatDecoder.decode(UNIT, PlutusLanguage.PLUTUS_V1, PV, PlutusRules.LEGACY_1_68);
    ExBudget expected =
        CekMachine.evaluateWithinBudget(
                p.term(), new CostModel(parts, NdcTurboMeasure.LIMIT, template))
            .budget();
    assertEquals(expected.cpu(), r.budgetCpu());
    assertEquals(expected.memory(), r.budgetMem());
    // Startup alone is strictly less than startup plus the constant's step.
    assertTrue(r.budgetCpu() > startup().cpu(), "budget must include the term's step cost");
    assertTrue(r.budgetMem() >= startup().memory());
  }

  @Test
  void anErrorProgramIsAnErrorRowNotAPass() {
    Row r = new NdcTurboMeasure().measure("err-v1.flat", "V1", PV, ERROR);
    assertNotNull(r.error());
    assertTrue(r.error().startsWith("evaluation failed"), r.error());
    assertNull(r.budgetCpu());
    assertNull(r.cpuUs());
    assertNull(r.memBytes());
  }

  @Test
  void aCostlyProgramUnderATinyLimitIsBudgetExhausted() {
    Row r =
        new NdcTurboMeasure()
            .measure("loop-v1.flat", "V1", PV, LOOP, new ExBudget(1_000_000L, 100_000L));
    assertNotNull(r.error());
    assertTrue(r.error().startsWith("budget exhausted"), r.error());
    assertNull(r.budgetCpu());
  }

  @Test
  void aLimitBelowTheStartupCostIsBudgetExhaustedEvenForAConstant() {
    Row r = new NdcTurboMeasure().measure("unit-v1.flat", "V1", PV, UNIT, new ExBudget(1L, 1L));
    assertNotNull(r.error());
    assertTrue(r.error().startsWith("budget exhausted"), r.error());
  }

  @Test
  void garbageFlatIsADecodeErrorRow() {
    Row r = new NdcTurboMeasure().measure("bad-v1.flat", "V1", PV, new byte[] {0x01, 0x00});
    assertNotNull(r.error());
    assertTrue(r.error().startsWith("flat decode failed"), r.error());
  }

  @Test
  void theAsShippedBasisAgreesWithTheCurrentThreadBudget() {
    NdcTurboMeasure m = new NdcTurboMeasure();
    Row cur = m.measure("unit-v1.flat", "V1", PV, UNIT);
    double[] caller = new double[1];
    Row shipped = m.measureAsShipped(cur, UNIT, caller);
    assertNull(shipped.error(), shipped.error());
    assertEquals(cur.budgetCpu(), shipped.budgetCpu());
    assertEquals(cur.budgetMem(), shipped.budgetMem());
    assertEquals(cur.memBytes(), shipped.memBytes(), "mem_bytes is carried over, see the javadoc");
    // The evaluation ran on a DeepStack thread: the caller thread saw almost none of its
    // allocation.
    assertTrue(
        caller[0] < cur.memBytes() || cur.memBytes() < 1024, caller[0] + " vs " + cur.memBytes());
  }

  @Test
  void theAsShippedBasisKeepsAnErrorRowAndCatchesABudgetMismatch() {
    NdcTurboMeasure m = new NdcTurboMeasure();
    Row err = m.measure("err-v1.flat", "V1", PV, ERROR);
    assertEquals(err, m.measureAsShipped(err, ERROR, new double[1]));

    Row cur = m.measure("unit-v1.flat", "V1", PV, UNIT);
    Row wrong =
        Row.measured(
            cur.bench(), "V1", PV, cur.budgetCpu() + 1, cur.budgetMem(), 1, 1, 1, cur.sizeBytes());
    Row shipped = m.measureAsShipped(wrong, UNIT, new double[1]);
    assertNotNull(shipped.error());
    assertTrue(shipped.error().contains("differs from the current-thread budget"), shipped.error());
  }

  @Test
  void theRetryCheckCountsFlatAgainstTheCpuBudget() {
    // Budget of 1,000 us: cpu alone (1,500 us) is under 2x, but cpu plus flat (2,500 us) exceeds
    // it outside the 200 us tolerance, so a transient spike is plausible and worth retrying.
    Row spiked =
        Row.measured("spike-v1.flat", "V1", PV, 1_000_000_000L, 1_000L, 1500.0, 1000.0, 500.0, 42L);
    assertTrue(NdcTurboMeasure.cpuExceedsBudget(spiked));
    // A null flat is treated as zero: 1,500 us against 1,000 us is not a spike.
    Row noFlat =
        new Row("spike-v1.flat", "V1", PV, 1_000_000_000L, 1_000L, 1500.0, null, 500.0, 42L, null);
    assertFalse(NdcTurboMeasure.cpuExceedsBudget(noFlat));
    // Within the 200 us absolute tolerance there is no retry, however large the ratio.
    Row tiny =
        Row.measured("tiny-v1.flat", "V1", PV, 100_000_000L, 1_000L, 150.0, 100.0, 500.0, 42L);
    assertFalse(NdcTurboMeasure.cpuExceedsBudget(tiny));
    // Error rows and rows without a cpu figure are deterministic and never retried.
    assertFalse(NdcTurboMeasure.cpuExceedsBudget(Row.failed("bad-v1.flat", "V1", PV, 42L, "boom")));
    assertFalse(
        NdcTurboMeasure.cpuExceedsBudget(
            new Row("nocpu-v1.flat", "V1", PV, 1_000_000_000L, 1_000L, null, 1.0, 1.0, 42L, null)));
  }

  @Test
  void aTwoByteLengthHeadThatRunsPastTheEndIsRejected() {
    // 0x59: byte string with a 2-byte length. Truncated length, then a length past the end.
    assertThrows(
        IllegalArgumentException.class,
        () -> NdcTurboMeasure.unwrapCborBytes(new byte[] {0x59, 0x01}));
    assertThrows(
        IllegalArgumentException.class,
        () -> NdcTurboMeasure.unwrapCborBytes(new byte[] {0x59, 0x01, 0x00, 1, 2, 3}));
    // Exactly in range is accepted.
    assertEquals(2, NdcTurboMeasure.unwrapCborBytes(new byte[] {0x59, 0x00, 0x02, 7, 8}).length);
  }
}
