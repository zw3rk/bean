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
 * Regression — the pre-Conway V1/V2 phase-2 over-count is <b>NOT</b> a plutus-evaluator-version
 * drift, and <b>NOT</b> a cost-model semantics-variant effect. This pins the three CI-able facts
 * that <em>refute</em> the earlier "evaluator-version drift" RCA
 * (lode/research/plutus/preconway-v1v2-budget-no-evaluator-drift.md).
 *
 * <p><b>The corrected RCA, in one line.</b> The plutus-core evaluator + builtin cost functions, the
 * cost-model parameters, and the cardano-ledger {@code toPlutusTxInfo} translation are all
 * byte-identical between Vasil-2022 and current for a Babbage PlutusV1 PV7 script (verified by
 * source diff of {@code IntersectMBO/plutus} {@code a56c965}↔{@code d42f3e6} and {@code
 * IntersectMBO/cardano-ledger} {@code node/1.35.3}↔master). So the same script + context + cost
 * vector yields the <em>same</em> budget under 2022 and current plutus — there is no evaluator
 * drift to vendor. The +908621/+2266 gap vs the on-chain declared exUnits was therefore a
 * <em>ScriptContext reconstruction</em> residual — and it has now been pinned to a single field and
 * FIXED: the {@code txInfoValidRange} upper-bound <b>closure</b>. The fixture was captured with the
 * Conway <em>exclusive</em> upper bound (Closure {@code Constr 0}); the correct pre-Conway
 * (Alonzo/Babbage, PV≤8) form is <em>inclusive</em> (Closure {@code Constr 1}, {@code PV1.to t}),
 * which {@link com.zw3rk.bean.ledger.conway.ScriptDataBuilder} now produces (the {@code
 * upperExclusive} PV gating). The single Closure flip makes a {@code ttl}-checking validator take a
 * different branch — that accounts for the entire +908621/+2266 (per-category {@code tallyv1v2}
 * diff + a field-by-field structural diff of bean's {@code TxInfo} vs the node's {@code ctxdump
 * v1info FromProducers}, built from the real on-chain producing txs: only {@code validRange}
 * differed; inputs/outputs/fee/mint/dcert/wdrl/signatories/data/id were byte-identical, so there is
 * NO resolved-input difference). The fixture is regenerated to the corrected inclusive form.
 *
 * <p><b>The fixture.</b> The captured preprod V1 SPEND {@code a2bc547b…} (Babbage pv7, validity
 * upper bound POSIX {@code 1666472925000} = 2022-10-22): peeled flat validator, production-built
 * ScriptContext (the corrected inclusive form), resolved datum, redeemer, and the real koios
 * preprod-e13 Babbage PlutusV1 166-param cost vector. Its builtins are <em>only</em> {@code
 * unConstrData}, {@code fstPair}, {@code sndPair}, {@code headList}, {@code tailList}, {@code
 * chooseList}, {@code ifThenElse}, {@code un{B,I,List,Map}Data}, {@code equalsInteger}, {@code
 * equalsByteString} — it uses <em>neither</em> {@code multiplyInteger} nor {@code
 * verifyEd25519Signature}, the only two builtins whose cost-function <em>shape</em> differs between
 * variants A and B.
 *
 * <p><b>What this pins (and why each matters):</b>
 *
 * <ol>
 *   <li><b>Variant independence.</b> The budget is identical under variants A, B, and D — so the
 *       "{@code multiplyInteger} {@code added_sizes}↔{@code multiplied_sizes}" theory is falsified
 *       for this script. A future change that introduced a variant-sensitive divergence here would
 *       break this assertion (red).
 *   <li><b>bean == declared exUnits.</b> On the corrected (inclusive-validRange) context the
 *       counting budget equals the tx's on-chain declared exUnits {@code 223136341/741964} exactly
 *       — which is also what the canonical node computes ({@code ctxdump tallyv1v2 V1 7} on the
 *       same context). The over-count is gone (a MATCH), confirming the validRange closure was the
 *       sole cause. A regression that re-introduced the Conway-exclusive upper bound for a
 *       pre-Conway script would push this back to {@code 224044962/744230} and break the assertion
 *       (red).
 * </ol>
 */
final class Regression_preconway_no_evaluator_drift {

  private static final HexFormat HEX = HexFormat.of();
  private static final String DIR = "/phase2/preconway-budget/";

  /**
   * The on-chain DECLARED exUnits of the {@code a2bc547b} V1 SPEND. On the corrected
   * (inclusive-validRange) ScriptContext, bean's CEK (== the canonical node) computes exactly this
   * — a MATCH, not an over-count. (The stale fixture's Conway-exclusive validRange gave 224044962 /
   * 744230, the +908621 / +2266 over-count this RCA pinned to the validRange closure flip.)
   */
  private static final ExBudget DECLARED_EXUNITS = new ExBudget(223136341L, 741964L);

  private static String fx(String name) {
    try (InputStream in =
        Regression_preconway_no_evaluator_drift.class.getResourceAsStream(DIR + name)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture: " + DIR + name);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
    } catch (IOException e) {
      throw new IllegalStateException("failed reading fixture " + name, e);
    }
  }

  private static UplcAst.Term dataConst(String hex) {
    return new UplcAst.Term.Constant(new UplcAst.Const.DataValue(HEX.parseHex(hex)));
  }

  /** The applied V1 SPEND term: program (datum) (redeemer) (context). */
  private static UplcAst.Term appliedTerm() {
    UplcAst.Program program = UplcFlatDecoder.decode(HEX.parseHex(fx("a2bc547b-v1spend.flat")));
    UplcAst.Term applied = program.term();
    applied = new UplcAst.Term.Apply(applied, dataConst(fx("a2bc547b-v1spend.datum")));
    applied = new UplcAst.Term.Apply(applied, dataConst(fx("a2bc547b-v1spend.redeemer")));
    applied = new UplcAst.Term.Apply(applied, dataConst(fx("a2bc547b-v1spend.ctx")));
    return applied;
  }

  private static long[] deployedV1Vector() {
    String[] toks = fx("v1-e13-babbage.csv").split(",");
    long[] v = new long[toks.length];
    for (int i = 0; i < toks.length; i++) {
      v[i] = Long.parseLong(toks[i].trim());
    }
    return v;
  }

  /** Counting-mode budget under {@code template}'s cost-function shapes. */
  private static ExBudget budgetUnder(CostModelTemplate template) {
    var parts = CostModel.fromFlatList(PlutusLanguage.PLUTUS_V1, deployedV1Vector(), template);
    CostModel cost = new CostModel(parts, null, template);
    return CekMachine.evaluateWithinBudget(appliedTerm(), cost).budget();
  }

  @Test
  void budgetIsIdenticalAcrossVariantsAandBandD() {
    // The variant/multiplyInteger theory is FALSIFIED for this script: the cost-function-shape
    // differences between A, B, D touch only multiplyInteger + verifyEd25519Signature, which this
    // script never calls — so all three give the same budget.
    ExBudget a = budgetUnder(CostModelTemplate.VARIANT_A);
    ExBudget b = budgetUnder(CostModelTemplate.VARIANT_B);
    ExBudget d = budgetUnder(CostModelTemplate.VARIANT_D);
    assertEquals(
        a, b, "variant A vs B must be identical (script uses no variant-sensitive builtin)");
    assertEquals(
        a, d, "variant A vs D must be identical (script uses no variant-sensitive builtin)");
  }

  @Test
  void beanMatchesTheOnChainDeclaredExUnits() {
    // The over-count is GONE. On the corrected (inclusive-validRange) reconstructed context, bean's
    // CEK + cost model under the era variant (A) computes EXACTLY the on-chain declared exUnits —
    // which is also what the canonical node computes (ctxdump tallyv1v2 V1 7) on the same context.
    // This pins that the reconstruction residual was the txInfoValidRange upper-bound closure and
    // is
    // fixed: bean's reconstructed context now equals the real 2022 on-chain (PV7) context to the
    // byte, so the budget matches. (The stale Conway-exclusive form gave 224044962/744230.)
    assertEquals(
        DECLARED_EXUNITS,
        budgetUnder(CostModelTemplate.VARIANT_A),
        "bean's recompute on the corrected inclusive-validRange context must equal the on-chain "
            + "declared exUnits exactly (the over-count is gone)");
  }
}
