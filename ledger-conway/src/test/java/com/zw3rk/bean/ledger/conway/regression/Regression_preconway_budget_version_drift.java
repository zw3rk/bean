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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.CostModel;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatDecoder;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression — the two engine-level facts behind the pre-Conway phase-2 budget over-count, AFTER it
 * was root-caused to the {@code txInfoValidRange} closure and fixed: on the corrected (inclusive,
 * pre-Conway PV7) ScriptContext a logically-valid pre-Conway script <em>succeeds within</em> its
 * historical declared exUnits in restricting mode (no overrun — the over-count is gone), and
 * counting mode consumes exactly the declared budget. Both are pinned directly on {@link
 * CekMachine} + {@link CostModel}, independent of any soak classification.
 *
 * <p><b>No reclassification — fixed at the source.</b> An earlier band-aid added a {@code
 * versionDrift} soak counter that moved such over-counts OUT of {@code safeDirection} on the
 * premise of a plutus-evaluator-version drift. That premise is <b>refuted</b>: the plutus
 * evaluator, cost model, AND cardano-ledger context translation are all byte-identical 2022→now.
 * The residual was a single ScriptContext field — the {@code txInfoValidRange} upper-bound closure
 * (Conway emits an <em>exclusive</em> bound; pre-Conway PV≤8 is <em>inclusive</em>, {@code PV1.to
 * t}) — now produced correctly by {@link com.zw3rk.bean.ledger.conway.ScriptDataBuilder}. The
 * over-count is FIXED, not hidden; the counter has been removed (see
 * lode/research/plutus/preconway-v1v2-budget-no-evaluator-drift.md).
 *
 * <p><b>The fixture.</b> The same captured preprod V1 SPEND {@code a2bc547b…} as {@code
 * Regression_preconway_v1v2_budget_node_byte_exact} — peeled flat validator, production-built
 * ScriptContext (the corrected inclusive form), resolved datum, redeemer, and the real koios
 * preprod-epoch-28 PlutusV1 cost vector (Babbage pv7, variant A). Its declared on-chain exUnits are
 * {@code cpu=223136341 / mem=741964} (decoded from the raw redeemer's {@code exUnits} array); on
 * the corrected context the current evaluator (bean == node) computes <em>exactly</em> that.
 *
 * <p><b>What this pins.</b>
 *
 * <ol>
 *   <li><b>Restricting mode at the declared budget SUCCEEDS</b> — no {@link
 *       CostModel.BudgetExhausted}: on the corrected context the script fits exactly within its
 *       declared exUnits, matching the on-chain {@code is_valid=true}. (The stale Conway-exclusive
 *       form overran here.)
 *   <li><b>Counting mode (no ceiling) consumes exactly the declared budget</b> — the over-count is
 *       gone; bean == node == the on-chain declared exUnits.
 * </ol>
 *
 * The dangerous gate is untouched and the live enforce {@code Phase2Validator} path is
 * byte-identical.
 */
final class Regression_preconway_budget_version_drift {

  private static final HexFormat HEX = HexFormat.of();

  /**
   * The on-chain declared exUnits of the {@code a2bc547b} V1 SPEND — and, on the corrected
   * (inclusive-validRange) context, both the current-evaluator counting budget (bean == canonical
   * node) and the restricting cap the script fits within exactly.
   */
  private static final ExBudget DECLARED_EXUNITS = new ExBudget(223136341L, 741964L);

  private static final String FIXTURE_DIR = "/phase2/preconway-budget/";

  private static String readFixture(String name) {
    try (InputStream in =
        Regression_preconway_budget_version_drift.class.getResourceAsStream(FIXTURE_DIR + name)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture: " + FIXTURE_DIR + name);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
    } catch (IOException e) {
      throw new IllegalStateException("failed reading fixture " + name, e);
    }
  }

  private static long[] readVector(String name) {
    String[] toks = readFixture(name).split(",");
    long[] v = new long[toks.length];
    for (int i = 0; i < toks.length; i++) {
      v[i] = Long.parseLong(toks[i].trim());
    }
    return v;
  }

  private static UplcAst.Term dataConst(String hex) {
    return new UplcAst.Term.Constant(new UplcAst.Const.DataValue(HEX.parseHex(hex)));
  }

  /** Build the applied V1 SPEND term: program (datum) (redeemer) (context). */
  private static UplcAst.Term appliedFixtureTerm() {
    UplcAst.Program program =
        UplcFlatDecoder.decode(HEX.parseHex(readFixture("a2bc547b-v1spend.flat")));
    UplcAst.Term applied = program.term();
    applied = new UplcAst.Term.Apply(applied, dataConst(readFixture("a2bc547b-v1spend.datum")));
    applied = new UplcAst.Term.Apply(applied, dataConst(readFixture("a2bc547b-v1spend.redeemer")));
    applied = new UplcAst.Term.Apply(applied, dataConst(readFixture("a2bc547b-v1spend.ctx")));
    return applied;
  }

  /** The deployed Babbage (pv7, variant A) PlutusV1 cost-model parts (koios preprod e28). */
  private static CostModelFromFlatParts deployedV1Parts() {
    long[] deployedV1 = readVector("v1-e13-babbage.csv");
    return new CostModelFromFlatParts(
        CostModel.fromFlatList(PlutusLanguage.PLUTUS_V1, deployedV1, CostModelTemplate.VARIANT_A));
  }

  /** A tiny holder so the two test bodies share the reconstructed cost-model halves. */
  private record CostModelFromFlatParts(
      com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelParts parts) {}

  @Test
  void restrictingAtDeclaredBudgetSucceeds() {
    // The over-count is gone: on the corrected (inclusive-validRange) context the logically-valid
    // script fits EXACTLY within its declared exUnits, so restricting mode does NOT abort — exactly
    // as Phase2Validator does in the soak (bean VALID == is_valid=true, a MATCH). Restricting
    // aborts
    // only on strict overrun (CostModel#charge: budget > ceiling), and budget == ceiling here.
    CostModel restricting =
        new CostModel(deployedV1Parts().parts(), DECLARED_EXUNITS, CostModelTemplate.VARIANT_A);
    assertDoesNotThrow(
        () -> CekMachine.evaluateWithinBudget(appliedFixtureTerm(), restricting),
        "restricting at the declared exUnits must succeed — bean's recompute on the corrected"
            + " inclusive-validRange context fits exactly within the declared budget");
  }

  @Test
  void countingModeConsumesExactlyTheDeclaredBudget() {
    // With NO ceiling the script evaluates to completion (logically valid) consuming exactly the
    // on-chain declared budget — the over-count is gone; bean == canonical node == declared
    // exUnits.
    CostModel counting =
        new CostModel(deployedV1Parts().parts(), null, CostModelTemplate.VARIANT_A);
    ExBudget budget = CekMachine.evaluateWithinBudget(appliedFixtureTerm(), counting).budget();
    assertEquals(
        DECLARED_EXUNITS,
        budget,
        "counting mode must consume exactly the on-chain declared exUnits (== the canonical node)"
            + " on the corrected inclusive-validRange context — the over-count is gone");
  }
}
