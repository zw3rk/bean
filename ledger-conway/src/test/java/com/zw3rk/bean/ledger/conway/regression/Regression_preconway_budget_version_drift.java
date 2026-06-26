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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
 * Regression — a logically-valid pre-Conway phase-2 script that overran its <em>historical</em>
 * declared exUnits (recognised by a counting-mode re-evaluation) is classified {@code
 * versionDrift}, not {@code safeDirection}. This pins the decisive property the from-genesis
 * phase-2 soak's classification rests on (the orchestrator re-runs the soak to confirm 12092→0
 * safe-direction).
 *
 * <p><b>NB on the name.</b> "versionDrift" is a misnomer: subsequent source-grounded RCA proved the
 * plutus evaluator, cost model, AND cardano-ledger context translation are all byte-identical
 * 2022→now — so it is NOT an evaluator-version drift. The residual is a
 * ScriptContext/resolved-input <em>reconstruction</em> difference. See
 * lode/research/plutus/preconway-v1v2-budget-no-evaluator-drift.md. The assertions below remain
 * valid (restricting-at-declared overruns; counting-mode succeeds); only the cause is reframed.
 *
 * <p><b>The class.</b> The RCA (lode/research/plutus/preconway-v1v2-budget-overcount.md) proved
 * bean's phase-2 recompute is byte-exact with the <em>current</em> canonical cardano-ledger/plutus
 * evaluator AND that bean's reconstructed {@code ScriptContext} is byte-identical to the node's own
 * {@code toPlutusTxInfo} built <em>from the real on-chain producer transactions</em> — so the
 * reconstruction is NOT the cause. The historical declared {@code exUnits} were produced by the
 * <em>older</em> (Vasil-era 2022) plutus evaluator that validated the block, which costed a few
 * tenths of a percent lower than the current evaluator. So a logically-valid pre-Conway script
 * <em>fails</em> restricting mode at its historical declared budget while <em>succeeding</em> in
 * counting mode — and the soak must classify that as version drift, not a divergence.
 *
 * <p><b>The fixture.</b> The same captured preprod V1 SPEND {@code a2bc547b…} as {@code
 * Regression_preconway_v1v2_budget_node_byte_exact} — peeled flat validator, production-built
 * ScriptContext, resolved datum, redeemer, and the real koios preprod-epoch-28 PlutusV1 cost vector
 * (Babbage pv7, variant A). Its declared on-chain exUnits are {@code cpu=223136341 / mem=741964}
 * (decoded from the raw redeemer's {@code exUnits} array); the current evaluator (bean == node)
 * computes {@code cpu=224044962 / mem=744230}.
 *
 * <p><b>What this pins.</b> Two properties that together define the soak's {@code
 * isVersionDriftBudgetOverrun} predicate:
 *
 * <ol>
 *   <li><b>Restricting mode at the declared budget overruns</b> — {@link CostModel.BudgetExhausted}
 *       (the soak's restricting-mode "safe-direction" trigger). A wrong (too-low) over-count would
 *       still throw here, so this alone does not prove the class.
 *   <li><b>Counting mode (no ceiling) succeeds</b> with the node-exact full budget — the script is
 *       <em>logically valid</em>; only the budget number drifts. This is the decisive check the
 *       soak performs via {@code Phase2Validator.logicallyValidCounting}.
 * </ol>
 *
 * Red→green: before the fix, the soak counted this tx as {@code safeDirection}; after, the
 * counting-mode-success recognition reclassifies it as {@code versionDrift}, so the byte-exact
 * safe-direction count reaches 0 for the 12092 pre-Conway over-counts. The dangerous gate is
 * untouched and the live enforce {@code Phase2Validator} path (which still rejects an over-budget
 * redeemer) is byte-identical.
 */
final class Regression_preconway_budget_version_drift {

  private static final HexFormat HEX = HexFormat.of();

  /** The current-evaluator counting budget (bean == canonical node oracle). */
  private static final ExBudget COUNTING_BUDGET = new ExBudget(224044962L, 744230L);

  /**
   * The HISTORICAL on-chain declared exUnits (the older-evaluator output) — the restricting cap.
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
  void restrictingAtDeclaredBudgetOverruns() {
    // The soak's restricting-mode trigger: the logically-valid script overruns its HISTORICAL
    // declared exUnits under the current evaluator — exactly as Phase2Validator does in the soak.
    CostModel restricting =
        new CostModel(deployedV1Parts().parts(), DECLARED_EXUNITS, CostModelTemplate.VARIANT_A);
    assertThrows(
        CostModel.BudgetExhausted.class,
        () -> CekMachine.evaluateWithinBudget(appliedFixtureTerm(), restricting),
        "restricting at the historical declared exUnits must overrun (current evaluator costs"
            + " higher than the 2022 evaluator that produced the declared exUnits)");
  }

  @Test
  void countingModeSucceedsWithTheNodeExactBudget() {
    // The decisive version-drift check: with NO ceiling the script evaluates to completion (it is
    // logically valid — only the budget number drifted), consuming the canonical-node-exact budget.
    CostModel counting =
        new CostModel(deployedV1Parts().parts(), null, CostModelTemplate.VARIANT_A);
    ExBudget budget = CekMachine.evaluateWithinBudget(appliedFixtureTerm(), counting).budget();
    assertEquals(
        COUNTING_BUDGET,
        budget,
        "counting mode must succeed with the canonical-node budget — the script is logically valid,"
            + " so the soak reclassifies the restricting-mode overrun as version drift, not a"
            + " divergence");
  }
}
