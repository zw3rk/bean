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

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression HC38: the compiled (L2b) tier numbers fused groups with a {@code short}, so a program
 * of more than 32,767 groups (about one per AST node) cannot compile. {@code
 * CompiledProgram.forUses} let that {@code IllegalStateException} escape, and {@code
 * Phase2Validator.runTier} calls it before its own internal-error fallback, so under {@code
 * -Dcardano.bean.plutus.ir=true} the script failed phase 2 on every hot use — a verdict upstream
 * (no such limit) never produces. A tier limit must fall back to the interpreted tiers.
 *
 * <p>(-) fails before the fix (forUses throws); (+) holds on both.
 */
final class Regression_hc38_compiled_group_cap_falls_back {

  private static UplcAst.Program wideConstr(int fields) {
    List<UplcAst.Term> kids = new ArrayList<>(fields);
    for (int i = 0; i < fields; i++) {
      kids.add(new UplcAst.Term.Constant(UplcAst.Const.IntegerValue.of(i)));
    }
    return new UplcAst.Program(
        new UplcAst.Version(1, 1, 0), new UplcAst.Term.Constr(BigInteger.ZERO, kids));
  }

  private static PlutusProgramCache.Decoded lastDecoded;

  private static CompiledProgram hotForUses(UplcAst.Program program) throws InterruptedException {
    String prev = System.getProperty(CompiledProgram.ENABLE_PROPERTY);
    System.setProperty(CompiledProgram.ENABLE_PROPERTY, "true");
    try {
      PlutusProgramCache.Decoded decoded = new PlutusProgramCache.Decoded(new byte[] {0}, program);
      lastDecoded = decoded;
      CompiledProgram first = CompiledProgram.forUses(decoded, CompiledProgram.COMPILE_AFTER_USES);
      // Compilation runs on the background pool now (the first hot use enqueues it and returns
      // null): wait for it before asking again, so the tier's answer is the installed program or
      // its decline.
      CompiledProgram.awaitPendingForTest(10_000);
      CompiledProgram again =
          CompiledProgram.forUses(decoded, CompiledProgram.COMPILE_AFTER_USES + 1);
      return first == null ? again : first;
    } finally {
      if (prev == null) {
        System.clearProperty(CompiledProgram.ENABLE_PROPERTY);
      } else {
        System.setProperty(CompiledProgram.ENABLE_PROPERTY, prev);
      }
    }
  }

  /** (-) Past the group cap the tier declines (null) instead of throwing a verdict. */
  @Test
  void overGroupCapDeclinesToCompile() throws InterruptedException {
    UplcAst.Program program = wideConstr(40_000);
    assertNull(hotForUses(program));
    // The tier declined for good: a dropped task or an expired await would also read null.
    assertTrue(lastDecoded.irRefused(), "the compile ran and refused the over-cap program");
    // The interpreted tier still evaluates it.
    assertInstanceOf(CekMachine.CekValue.ConstrApp.class, CekMachine.evaluate(program.term()));
  }

  /** (+) A program under the cap still compiles. */
  @Test
  void underGroupCapStillCompiles() throws InterruptedException {
    assertNotNull(hotForUses(wideConstr(100)));
  }
}
