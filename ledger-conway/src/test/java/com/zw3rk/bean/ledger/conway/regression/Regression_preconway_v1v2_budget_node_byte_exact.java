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
 * Regression — the pre-Conway V1/V2 phase-2 "budget over-count" RCA close-out: the over-count is a
 * {@code txInfoValidRange} reconstruction difference (now FIXED), and the corrected context's
 * budget <b>matches the on-chain declared exUnits exactly</b>.
 *
 * <p><b>The claim under test (and the RCA conclusion).</b> A from-genesis preprod phase-2 soak
 * reported ~18.5k safe-direction budget over-counts on Alonzo/Babbage PlutusV1/V2 scripts (bean's
 * recomputed {@code ExBudget} a few tenths of a percent above the on-chain declared {@code
 * exUnits}). Two earlier RCAs were both wrong: a <em>cost-accumulation divergence</em> (bean's CEK
 * over-charges) AND an <em>evaluator-version drift</em>. The true cause is a single {@code
 * ScriptContext} reconstruction field — the {@code txInfoValidRange} <b>upper-bound closure</b>. A
 * captured fixture built bean's context with the Conway <em>exclusive</em> upper bound (Closure
 * {@code Constr 0}); the correct pre-Conway (Alonzo/Babbage, PV≤8) form is <em>inclusive</em>
 * (Closure {@code Constr 1}, {@code PV1.to t}), now produced by {@link
 * com.zw3rk.bean.ledger.conway.ScriptDataBuilder} (the {@code upperExclusive} PV gating).
 * That single Closure flip makes a {@code ttl}-checking validator take a different branch, and
 * accounts for the entire {@code +908621 cpu / +2266 mem} gap — confirmed both by the per-category
 * {@code tallyv1v2} diff and a field-by-field structural diff of bean's {@code TxInfo} against the
 * node's {@code ctxdump v1info} built {@code FromProducers} (the real on-chain producing txs):
 * every field — inputs, outputs, fee, mint, dcert, wdrl, signatories, data, id — is byte-identical;
 * <em>only</em> {@code validRange} differed, and there the node oracle is the one that lags (it
 * runs at Conway PV10, exclusive), while bean's PV7 inclusive form equals the real 2022 on-chain
 * context.
 *
 * <p><b>The fixture is the prior RCA's headline tx</b> — preprod V1 SPEND {@code
 * a2bc547b956fccf9b7d805626b852a66acb2b3310e4835398bfc6de162311ab6} (Babbage, chunk 499, epoch 28).
 * The peeled flat validator, the production-built {@code ScriptContext} (now the correct inclusive
 * form), the resolved spending datum, and the redeemer were captured verbatim from the production
 * {@code V2CtxRcaMain lean} dump (the same carried UTxO + builder the from-genesis soak uses, via
 * {@link com.zw3rk.bean.ledger.conway.ScriptContextBuilder}); the deployed cost vector is the
 * real koios preprod epoch-28 PlutusV1 {@code cost_models} (166 params, byte-identical to the
 * vendored e13 segment).
 *
 * <p><b>The oracle.</b> The canonical node evaluator — {@code ctxdump tallyv1v2 V1 7 <flat> <ctx>
 * <vec> <datum> <redeemer>} (cardano-ledger's {@code PlutusLedgerApi.V1} {@code
 * mkEvaluationContext} + {@code mkTermToEvaluate} + {@code runCekDeBruijn}) — on the corrected
 * (inclusive) context computes {@code cpu=223136341 mem=741964}, which is <em>exactly the tx's
 * on-chain declared exUnits</em>. So bean's CEK on its (now-correct) reconstructed context
 * reproduces the declared budget to the byte: the over-count is gone, not reclassified. (Full RCA:
 * {@code lode/research/plutus/preconway-v1v2-budget-no-evaluator-drift.md}.)
 */
final class Regression_preconway_v1v2_budget_node_byte_exact {

  private static final HexFormat HEX = HexFormat.of();

  /**
   * The on-chain DECLARED exUnits of the {@code a2bc547b} V1 SPEND — and, on the corrected
   * (inclusive-validRange) ScriptContext, both bean's CEK and the canonical node ({@code ctxdump
   * tallyv1v2 V1 7}) compute exactly this. The over-count is gone: budget == declared, a MATCH.
   */
  private static final ExBudget DECLARED_AND_NODE_BUDGET = new ExBudget(223136341L, 741964L);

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
  void v1SpendBudgetMatchesTheOnChainDeclaredExUnits() {
    // The real on-chain peeled flat validator + its production-built (corrected,
    // inclusive-validRange)
    // ScriptContext + resolved datum + redeemer (the captured a2bc547b V1 SPEND).
    UplcAst.Program program =
        UplcFlatDecoder.decode(HEX.parseHex(readFixture("a2bc547b-v1spend.flat")));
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
    // Counting mode (no ceiling) — the full budget — under the template's own semantics (HC34).
    CostModel cost = new CostModel(parts, null, CostModelTemplate.VARIANT_A);

    ExBudget budget = CekMachine.evaluateWithBudget(applied, cost).budget();

    // The over-count is GONE: on the corrected (inclusive-validRange) context bean's CEK budget
    // equals the tx's on-chain declared exUnits exactly — which is also what the canonical node
    // computes (ctxdump tallyv1v2 V1 7 on the same context). A regression that re-introduced the
    // Conway-exclusive upper bound for a pre-Conway script would push this back to
    // 224044962/744230.
    assertEquals(
        DECLARED_AND_NODE_BUDGET,
        budget,
        "bean's CEK budget for the a2bc547b V1 SPEND must equal the on-chain declared exUnits "
            + "(== the canonical node tally) on the corrected inclusive-validRange context");
  }
}
