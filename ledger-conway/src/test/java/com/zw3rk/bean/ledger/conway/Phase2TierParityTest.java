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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.plutus.uplc.CompiledProgram;
import com.zw3rk.bean.plutus.uplc.CompiledRegion;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * End-to-end tier parity through {@link Phase2Validator#evaluateWithArguments}: repeated runs heat
 * the L1 program cache, the L2a prefix template and (with the IR flag) the L2b compiled program and
 * L3 regions, and every run must return the same verdict and the same budget.
 */
final class Phase2TierParityTest {

  private static final long BUDGET = 10_000_000L;
  private static final byte[] UNIT = {(byte) 0xd8, 0x79, (byte) 0x80};

  private static WitnessSet.PlutusScript script(
      WitnessSet.PlutusScript.Language language, String body) {
    String text = "(program 1.1.0 " + body + ")";
    byte[] flat = UplcFlatEncoder.encode(UplcParser.toDeBruijn(UplcParser.parse(text)));
    return new WitnessSet.PlutusScript(language, new CborWriter().writeBytes(flat).toByteArray());
  }

  private static ProtocolParams pparams() {
    long[] v3 =
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V3, CostModelFromFlat.CostModelTemplate.VARIANT_E);
    Map<Integer, long[]> models = new HashMap<>();
    models.put(
        CostModels.PLUTUS_V1,
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V1, CostModelFromFlat.CostModelTemplate.VARIANT_D));
    models.put(
        CostModels.PLUTUS_V2,
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V2, CostModelFromFlat.CostModelTemplate.VARIANT_D));
    models.put(CostModels.PLUTUS_V3, v3);
    models.put(CostModels.PLUTUS_V4, Arrays.copyOf(v3, 251));
    return new ProtocolParams(
        0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, new CostModels(models));
  }

  private static Phase2Validator.ScriptRun runOnce(
      WitnessSet.PlutusScript script, List<byte[]> args, long mem, long steps) {
    return Phase2Validator.evaluateWithArguments(
        script, args, mem, steps, pparams(), 12, LeiosPrototype.W42);
  }

  /** Repeated runs agree exactly: L1 hits, L2a templates and L2b compiles change no verdict. */
  @Test
  void heatedRunsReturnIdenticalVerdictAndBudget() {
    WitnessSet.PlutusScript passing =
        script(WitnessSet.PlutusScript.Language.V4, "(lam ctx (con unit ()))");
    List<Phase2Validator.ScriptRun> runs = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      runs.add(runOnce(passing, List.of(UNIT.clone()), BUDGET, BUDGET));
    }
    Phase2Validator.ScriptRun first = runs.get(0);
    assertTrue(first.passed(), first.error());
    for (int i = 1; i < runs.size(); i++) {
      assertEquals(first.passed(), runs.get(i).passed(), "run " + i + " verdict");
      assertEquals(first.budget(), runs.get(i).budget(), "run " + i + " budget");
      assertEquals(first.error(), runs.get(i).error(), "run " + i + " error");
    }
  }

  /** A failing script reports the same error on every heat level, including the compiled tier. */
  @Test
  void heatedFailingRunsReportTheSameError() {
    String prevIr = System.getProperty(CompiledProgram.ENABLE_PROPERTY);
    System.setProperty(CompiledProgram.ENABLE_PROPERTY, "true");
    try {
      WitnessSet.PlutusScript failing =
          script(WitnessSet.PlutusScript.Language.V3, "(lam ctx (error))");
      List<Phase2Validator.ScriptRun> runs = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        runs.add(runOnce(failing, List.of(UNIT.clone()), BUDGET, BUDGET));
      }
      Phase2Validator.ScriptRun first = runs.get(0);
      assertFalse(first.passed());
      for (int i = 1; i < runs.size(); i++) {
        assertEquals(first.passed(), runs.get(i).passed(), "run " + i + " verdict");
        assertEquals(first.budget(), runs.get(i).budget(), "run " + i + " spent");
        assertEquals(first.error(), runs.get(i).error(), "run " + i + " error");
      }
    } finally {
      if (prevIr == null) {
        System.clearProperty(CompiledProgram.ENABLE_PROPERTY);
      } else {
        System.setProperty(CompiledProgram.ENABLE_PROPERTY, prevIr);
      }
    }
  }

  /** With IR and regions cut in, lambda-heavy runs stay identical once regions install. */
  @Test
  void regionRunsReturnIdenticalVerdictAndBudget() {
    String prevIr = System.getProperty(CompiledProgram.ENABLE_PROPERTY);
    String prevRegion = System.getProperty(CompiledRegion.ENABLE_PROPERTY);
    System.setProperty(CompiledProgram.ENABLE_PROPERTY, "true");
    System.setProperty(CompiledRegion.ENABLE_PROPERTY, "true");
    try {
      WitnessSet.PlutusScript script =
          script(WitnessSet.PlutusScript.Language.V4, "(lam ctx (force (delay (con unit ()))))");
      long installedBefore = CompiledRegion.regionsInstalled();
      List<Phase2Validator.ScriptRun> runs = new ArrayList<>();
      for (int i = 0; i < 48; i++) {
        runs.add(runOnce(script, List.of(UNIT.clone()), BUDGET, BUDGET));
      }
      Phase2Validator.ScriptRun first = runs.get(0);
      assertTrue(first.passed(), first.error());
      for (int i = 1; i < runs.size(); i++) {
        assertEquals(first.budget(), runs.get(i).budget(), "run " + i + " budget");
        assertEquals(first.error(), runs.get(i).error(), "run " + i + " error");
      }
      long deadline = System.currentTimeMillis() + 20_000L;
      while (CompiledRegion.regionsInstalled() <= installedBefore
          && System.currentTimeMillis() < deadline) {
        runs.add(runOnce(script, List.of(UNIT.clone()), BUDGET, BUDGET));
      }
      assertTrue(CompiledRegion.regionsInstalled() > installedBefore, "an L3 region must install");
      Phase2Validator.ScriptRun last = runs.get(runs.size() - 1);
      assertEquals(first.budget(), last.budget(), "post-region budget");
      assertTrue(last.passed(), last.error());
    } finally {
      if (prevIr == null) {
        System.clearProperty(CompiledProgram.ENABLE_PROPERTY);
      } else {
        System.setProperty(CompiledProgram.ENABLE_PROPERTY, prevIr);
      }
      if (prevRegion == null) {
        System.clearProperty(CompiledRegion.ENABLE_PROPERTY);
      } else {
        System.setProperty(CompiledRegion.ENABLE_PROPERTY, prevRegion);
      }
    }
  }

  /** The exact declared budget passes; one unit less on either dimension fails. */
  @Test
  void exactBudgetPassesAndOneLessFails() {
    WitnessSet.PlutusScript passing =
        script(WitnessSet.PlutusScript.Language.V4, "(lam ctx (con unit ()))");
    Phase2Validator.ScriptRun ample = runOnce(passing, List.of(UNIT.clone()), BUDGET, BUDGET);
    assertTrue(ample.passed(), ample.error());
    long cpu = ample.budget().cpu();
    long mem = ample.budget().memory();
    Phase2Validator.ScriptRun exact = runOnce(passing, List.of(UNIT.clone()), mem, cpu);
    assertTrue(exact.passed(), exact.error());
    assertEquals(ample.budget(), exact.budget(), "exact budget spend");
    Phase2Validator.ScriptRun shortCpu =
        runOnce(passing, List.of(UNIT.clone()), mem, Math.max(0L, cpu - 1));
    assertFalse(shortCpu.passed(), "one cpu unit short must fail");
    Phase2Validator.ScriptRun shortMem =
        runOnce(passing, List.of(UNIT.clone()), Math.max(0L, mem - 1), cpu);
    assertFalse(shortMem.passed(), "one memory unit short must fail");
    Phase2Validator.ScriptRun tiny = runOnce(passing, List.of(UNIT.clone()), 1, 1);
    assertFalse(tiny.passed(), "a tiny budget must fail");
  }

  /** Caller argument arrays are never retained: mutating them after a run changes nothing. */
  @Test
  void callerArgumentArraysAreNeverRetained() {
    WitnessSet.PlutusScript passing =
        script(WitnessSet.PlutusScript.Language.V4, "(lam ctx (con unit ()))");
    byte[] arg = UNIT.clone();
    Phase2Validator.ScriptRun first = runOnce(passing, List.of(arg), BUDGET, BUDGET);
    assertTrue(first.passed(), first.error());
    Arrays.fill(arg, (byte) 0x00);
    Phase2Validator.ScriptRun second = runOnce(passing, List.of(UNIT.clone()), BUDGET, BUDGET);
    assertEquals(first.budget(), second.budget(), "mutated caller array changes nothing");
    assertTrue(second.passed(), second.error());
  }
}
