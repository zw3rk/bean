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

import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.CostModel;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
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
 * Regression — the pre-Conway V1/V2 phase-2 "budget over-count" RCA close-out.
 *
 * <p><b>The claim under test (and the prior hypothesis it disproves).</b> A from-genesis preprod
 * phase-2 soak reported ~18.5k safe-direction budget over-counts on Alonzo/Babbage PlutusV1/V2
 * scripts (bean's recomputed {@code ExBudget} a few tenths of a percent above the on-chain declared
 * {@code exUnits}). An earlier RCA hypothesised a <em>cost-accumulation divergence</em> — that
 * bean's CEK charges slightly more per the same program + context + cost model than the node. This
 * regression <strong>disproves</strong> that: on a <em>byte-identical</em> (script, ScriptContext,
 * deployed cost vector, argument list) bean's CEK budget is <strong>byte-exact</strong> with the
 * canonical Plutus evaluator.
 *
 * <p><b>The fixture is the prior RCA's headline tx</b> — preprod V1 SPEND
 * {@code a2bc547b956fccf9b7d805626b852a66acb2b3310e4835398bfc6de162311ab6} (Babbage, chunk 499,
 * epoch 28). The peeled flat validator, the production-built {@code ScriptContext}, the resolved
 * spending datum, and the redeemer were captured verbatim from the production
 * {@link com.zw3rk.bean.ledger.conway.Phase2Validator} forensic hook
 * ({@code -Dcardano.bean.phase2.capture}); the deployed cost vector is the real koios preprod
 * epoch-28 PlutusV1 {@code cost_models} (166 params, byte-identical to the vendored e13 segment).
 *
 * <p><b>The oracle.</b> The canonical node evaluator — {@code ctxdump tallyv1v2 V1 7 <flat> <ctx>
 * <vec> <datum> <redeemer>} (cardano-ledger's {@code PlutusLedgerApi.V1} {@code mkEvaluationContext}
 * + {@code mkTermToEvaluate} + {@code runCekDeBruijn}) — computes {@code cpu=224044962
 * mem=744230} for these exact inputs. The node's reconstructed V1 {@code TxInfo} ({@code ctxdump
 * v1info}) was additionally verified byte-identical to bean's built {@code ScriptContext} TxInfo, so
 * the context fed here is the node's, not merely bean's. This test pins that bean's CEK reproduces
 * the same {@code ExBudget} exactly. (Full RCA: {@code
 * lode/research/plutus/preconway-v1v2-budget-overcount.md}.)
 *
 * <p><b>Note on the residual.</b> The full counting budget (224044962) exceeds this tx's on-chain
 * declared exUnits (223136341) — but so does the canonical node's, on the identical reconstructed
 * context. Bean is therefore <em>not</em> over-counting relative to the node; the residual lives in
 * the historical-replay {@code ScriptContext} reconstruction (the era-translation / resolved-UTxO
 * the from-genesis soak carries), not in bean's CEK or cost model. All affected redeemers are
 * safe-direction ({@code dangerous=0}); the live deployed-tip path is unaffected.
 */
final class Regression_preconway_v1v2_budget_node_byte_exact {

  private static final HexFormat HEX = HexFormat.of();

  /** The canonical-node {@code ctxdump tallyv1v2} budget for the V1 SPEND fixture (the oracle). */
  private static final ExBudget NODE_ORACLE_BUDGET = new ExBudget(224044962L, 744230L);

  private static final String FIXTURE_DIR = "/phase2/preconway-budget/";

  private static String readFixture(String name) {
    try (InputStream in =
        Regression_preconway_v1v2_budget_node_byte_exact.class.getResourceAsStream(
            FIXTURE_DIR + name)) {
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

  @Test
  void v1SpendBudgetIsByteExactWithTheCanonicalNode() {
    // The real on-chain peeled flat validator + its production-built ScriptContext + resolved
    // datum + redeemer (the captured a2bc547b V1 SPEND).
    UplcAst.Program program = UplcFlatDecoder.decode(HEX.parseHex(readFixture("a2bc547b-v1spend.flat")));
    String ctx = readFixture("a2bc547b-v1spend.ctx");
    String datum = readFixture("a2bc547b-v1spend.datum");
    String redeemer = readFixture("a2bc547b-v1spend.redeemer");

    // V1 SPEND calling convention: (datum, redeemer, context), applied in that order — exactly as
    // ScriptContextBuilder.apply does for a spending validator.
    UplcAst.Term applied = program.term();
    applied = new UplcAst.Term.Apply(applied, dataConst(datum));
    applied = new UplcAst.Term.Apply(applied, dataConst(redeemer));
    applied = new UplcAst.Term.Apply(applied, dataConst(ctx));

    // The deployed Babbage (pv7, pre-Chang) cost model: the real koios preprod-epoch-28 PlutusV1
    // vector folded onto variant A — the production fold path (Phase2Validator#costModelFor selects
    // variant A for pv<9, CostModel#fromFlatList builds it).
    long[] deployedV1 = readVector("v1-e13-babbage.csv");
    var parts =
        CostModel.fromFlatList(PlutusLanguage.PLUTUS_V1, deployedV1, CostModelTemplate.VARIANT_A);
    CostModel cost = new CostModel(parts, null); // counting mode (no ceiling) — the full budget

    ExBudget budget = CekMachine.evaluateWithBudget(applied, cost).budget();

    // Byte-exact with the canonical node oracle: NO cost-accumulation divergence.
    assertEquals(
        NODE_ORACLE_BUDGET,
        budget,
        "bean's CEK budget for the a2bc547b V1 SPEND must equal the canonical node tally exactly");
  }
}
