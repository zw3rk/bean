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

import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatDecoder;
import java.util.List;

/**
 * <b>Diagnostic-only bridge</b> (work/v2ctx-rca) exposing two {@link ScriptDataBuilder} primitives
 * to the RCA harness so it can assemble a node-derived V2 MINT {@code ScriptContext} (node TxInfo +
 * the same {@code ScriptPurpose}) for a CEK cross-eval. Not used in production.
 */
public final class ScriptDataBuilderBridge {

  private ScriptDataBuilderBridge() {}

  /** V2 MINT {@code ScriptPurpose} = {@code Constr 0 [CurrencySymbol]} (bare B policyId). */
  public static byte[] mintPurpose(byte[] policyId) {
    return ScriptDataBuilder.constr(0, List.of(ScriptDataBuilder.b(policyId)));
  }

  /** V1/V2 {@code ScriptContext} = {@code Constr 0 [TxInfo, ScriptPurpose]}. */
  public static byte[] scriptContextV1V2(byte[] txInfo, byte[] purpose) {
    return ScriptDataBuilder.scriptContextV1V2(txInfo, purpose);
  }

  /**
   * Harness seam: drive the FULL production phase-2 application for a single redeemer — resolve the
   * validator the way {@link Phase2Validator} does (witness OR reference script), peel +
   * flat-decode it, apply via {@link ScriptContextBuilder#apply} (the correct calling convention:
   * V1/V2 SPEND = 3 args {@code (datum, redeemer, ctx)}, mint/cert/reward = 2, V3 = 1), and
   * evaluate under bean's CEK. Unlike {@link #evalV2TwoArg}, which applies only 2 args and so never
   * reaches a spending validator's body, this reaches the real validator body — the faithful per-tx
   * repro the VERIFY_ECDSA RCA needed (the all-zero-signature false-reject only surfaces inside the
   * validator body). Returns a one-line verdict. Used by the single-tx harness ({@code
   * V2CtxRcaMain}).
   */
  public static String evalRedeemerProduction(
      WitnessSet.PlutusScript.Language lang,
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      WitnessSet ws,
      java.util.Map<Transaction.Input, UtxoEntry> utxo) {
    return evalRedeemerProduction(
        lang, redeemer, tx, ws, utxo, ScriptContextBuilder.DEFAULT_PROTOCOL_MAJOR);
  }

  /**
   * As above, with the per-block {@code protocolMajor} — so the harness reproduces the real
   * PV-conditional ScriptContext (the Conway bootstrap PV9 deposit drop; see {@link
   * ScriptContextBuilder#apply(com.zw3rk.bean.plutus.uplc.UplcAst.Program,
   * WitnessSet.PlutusScript.Language, WitnessSet.Redeemer, Transaction, WitnessSet, java.util.Map,
   * SlotTime, int)}).
   */
  public static String evalRedeemerProduction(
      WitnessSet.PlutusScript.Language lang,
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      WitnessSet ws,
      java.util.Map<Transaction.Input, UtxoEntry> utxo,
      int protocolMajor) {
    WitnessSet.PlutusScript scr = Phase2Validator.resolveScriptForRedeemer(redeemer, tx, ws, utxo);
    if (scr == null) {
      return "ERROR — no resolvable script for redeemer";
    }
    try {
      UplcAst.Program prog = UplcFlatDecoder.decode(Phase2Validator.peelToFlat(scr.cbor()));
      UplcAst.Term applied =
          ScriptContextBuilder.apply(prog, lang, redeemer, tx, ws, utxo, null, protocolMajor);
      CekMachine.EvalResult r = CekMachine.evaluateWithBudget(applied);
      return "SUCCESS cpu=" + r.budget().cpu() + " mem=" + r.budget().memory();
    } catch (RuntimeException e) {
      return "ERROR — " + e.getMessage();
    }
  }

  /**
   * Apply a V2 minting/cert script under the 2-arg convention {@code (program redeemerData ctx)}
   * and run it under bean's CEK (default variant-E cost model). Returns a one-line success/error
   * verdict — the cross-eval that proves the ScriptContext, not the CEK/flat-decoder, is the cause.
   */
  public static String evalV2TwoArg(byte[] scriptFlat, byte[] redeemerData, byte[] ctx) {
    UplcAst.Program program = UplcFlatDecoder.decode(scriptFlat);
    UplcAst.Term applied =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Apply(program.term(), dataConst(redeemerData)), dataConst(ctx));
    try {
      CekMachine.EvalResult r = CekMachine.evaluateWithBudget(applied);
      return "EVAL SUCCESS — budget cpu=" + r.budget().cpu() + " mem=" + r.budget().memory();
    } catch (RuntimeException e) {
      return "EVAL ERROR — " + e.getMessage();
    }
  }

  /**
   * Apply a V1/V2 <b>SPEND</b> script under the 3-arg convention {@code (datum, redeemer, ctx)} —
   * the spending validator's full calling convention — against a supplied {@code ScriptContext}, to
   * prove the context (not the CEK/decoder) is the cause of a divergence on a real spending
   * validator body. Unlike {@link #evalV2TwoArg} (mint/cert, 2-arg), this reaches the spending
   * branch. Diagnostic only.
   */
  public static String evalV2ThreeArg(
      byte[] scriptFlat, byte[] spendingDatum, byte[] redeemerData, byte[] ctx) {
    UplcAst.Program program = UplcFlatDecoder.decode(scriptFlat);
    UplcAst.Term applied =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Apply(
                new UplcAst.Term.Apply(program.term(), dataConst(spendingDatum)),
                dataConst(redeemerData)),
            dataConst(ctx));
    try {
      CekMachine.EvalResult r = CekMachine.evaluateWithBudget(applied);
      return "EVAL SUCCESS — budget cpu=" + r.budget().cpu() + " mem=" + r.budget().memory();
    } catch (RuntimeException e) {
      return "EVAL ERROR — " + e.getMessage();
    }
  }

  /**
   * Apply a V3 script under the 1-arg convention {@code (program ctx)} — the V3 ScriptContext is
   * the single argument — and run it under bean's CEK with the default variant-E cost model (the
   * PV11 PlutusV3 shape, matching ctxdump's "variant E" tally). Reports the consumed budget AND the
   * per-category tally even when evaluation errors (mirroring ctxdump's {@code tally} mode, which
   * tallies up to the error), so bean's per-builtin / per-step ExBudget can be diffed against the
   * node's for a cost-accounting RCA. Counting mode (no ceiling) — we compare totals, not enforce.
   */
  public static String evalV3OneArg(byte[] scriptFlat, byte[] ctx) {
    UplcAst.Program program = UplcFlatDecoder.decode(scriptFlat);
    UplcAst.Term applied = new UplcAst.Term.Apply(program.term(), dataConst(ctx));
    var cost = new com.zw3rk.bean.plutus.uplc.CostModel();
    java.util.List<String> traces = new java.util.ArrayList<>();
    cost.collectTraces(traces); // HC31: a diagnostic evaluates in Verbose mode
    String verdict;
    try {
      CekMachine.evaluateWithBudget(applied, cost);
      verdict = "EVAL SUCCESS";
    } catch (RuntimeException e) {
      verdict = "EVAL ERROR — " + e.getMessage();
    }
    var total = cost.total();
    StringBuilder sb = new StringBuilder();
    sb.append(verdict).append('\n');
    sb.append("budget cpu=")
        .append(total.cpu())
        .append(" mem=")
        .append(total.memory())
        .append('\n');
    var byCat = cost.tallyByCategory();
    if (byCat != null) {
      sb.append("per-category:\n");
      byCat.forEach(
          (cat, b) ->
              sb.append("  ")
                  .append(cat)
                  .append(" cpu=")
                  .append(b.cpu())
                  .append(" mem=")
                  .append(b.memory())
                  .append('\n'));
    } else {
      sb.append("(per-category tally disabled — set -Dcardano.bean.cek.tally=true)\n");
    }
    appendTraces(sb, traces);
    return sb.toString();
  }

  /**
   * As {@link #evalV3OneArg} but against an explicit <b>deployed</b> PlutusV3 cost vector (the flat
   * coefficient list the on-chain {@code cost_models} carry) instead of the static variant-E
   * default — so the RCA can confirm whether bean's production soak path (which DOES wire the
   * per-epoch deployed model) reproduces the node's exact budget. {@code flatV3} is the V3
   * coefficient vector; {@code protocolMajor} selects the V3 template and semantics variant as the
   * phase-2 path does (variant C before van Rossem, E from it on).
   */
  public static String evalV3OneArgDeployed(
      byte[] scriptFlat, byte[] ctx, long[] flatV3, int protocolMajor) {
    UplcAst.Program program = UplcFlatDecoder.decode(scriptFlat);
    UplcAst.Term applied = new UplcAst.Term.Apply(program.term(), dataConst(ctx));
    var template =
        com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate.forLanguageAndProtocol(
            com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage.PLUTUS_V3, protocolMajor);
    var parts =
        com.zw3rk.bean.plutus.uplc.CostModel.fromFlatList(
            com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage.PLUTUS_V3,
            flatV3,
            template);
    var cost = new com.zw3rk.bean.plutus.uplc.CostModel(parts, null, template);
    java.util.List<String> traces = new java.util.ArrayList<>();
    cost.collectTraces(traces); // HC31: a diagnostic evaluates in Verbose mode
    String verdict;
    try {
      CekMachine.evaluateWithBudget(applied, cost);
      verdict = "EVAL SUCCESS";
    } catch (RuntimeException e) {
      verdict = "EVAL ERROR — " + e.getMessage();
    }
    var total = cost.total();
    StringBuilder sb = new StringBuilder();
    sb.append(verdict).append('\n');
    sb.append("budget cpu=")
        .append(total.cpu())
        .append(" mem=")
        .append(total.memory())
        .append('\n');
    var byCat = cost.tallyByCategory();
    if (byCat != null) {
      sb.append("per-category:\n");
      byCat.forEach(
          (cat, b) ->
              sb.append("  ")
                  .append(cat)
                  .append(" cpu=")
                  .append(b.cpu())
                  .append(" mem=")
                  .append(b.memory())
                  .append('\n'));
    }
    appendTraces(sb, traces);
    return sb.toString();
  }

  /**
   * Pre-Conway V1/V2 budget RCA seam: evaluate a V1/V2 script under an explicit <b>deployed</b>
   * cost vector (the on-chain koios per-epoch {@code cost_models[langId]}) folded onto an explicit
   * semantics-variant {@code template} (variant A for Alonzo/Babbage pv&lt;9), with the per-category
   * tally — so the all-era from-genesis soak's pre-Conway budget over-count can be reproduced and
   * the diverging builtin pinned. Applies the calling convention by arg-count: {@code argData} is
   * the ordered list of {@code Data} args ({@code [datum, redeemer, ctx]} for a SPEND, {@code
   * [redeemer, ctx]} for mint/cert/reward). Counting mode (no ceiling) — totals, not enforcement.
   *
   * <p>Diagnostic only (mirrors {@link #evalV3OneArgDeployed}); never on a production path.
   *
   * @param scriptFlat the peeled flat-encoded validator
   * @param langId on-chain language id ({@code 0=V1}, {@code 1=V2})
   * @param flatVector the deployed koios cost vector for that language
   * @param variant the semantics-variant template name ({@code VARIANT_A}/{@code B}/{@code D})
   * @param argData the ordered {@code Data} arguments to apply
   */
  /** HC31: the evaluation's {@code trace} messages, one per line, when there are any. */
  private static void appendTraces(StringBuilder sb, java.util.List<String> traces) {
    if (!traces.isEmpty()) {
      sb.append("trace:\n");
      for (String t : traces) {
        sb.append("  ").append(t).append('\n');
      }
    }
  }

  public static String evalV1V2Deployed(
      byte[] scriptFlat, int langId, long[] flatVector, String variant, java.util.List<byte[]> argData) {
    UplcAst.Program program = UplcFlatDecoder.decode(scriptFlat);
    UplcAst.Term applied = program.term();
    for (byte[] d : argData) {
      applied = new UplcAst.Term.Apply(applied, dataConst(d));
    }
    var lang =
        langId == 0
            ? com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage.PLUTUS_V1
            : com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage.PLUTUS_V2;
    var template =
        com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate.valueOf(variant);
    var parts =
        com.zw3rk.bean.plutus.uplc.CostModel.fromFlatList(lang, flatVector, template);
    // The model must evaluate under the template's own semantics variant (HC34): the two-argument
    // constructor this replaced imposed variant E, so consByteString did not wrap under A/B/D.
    var cost = new com.zw3rk.bean.plutus.uplc.CostModel(parts, null, template);
    java.util.List<String> traces = new java.util.ArrayList<>();
    cost.collectTraces(traces); // HC31: a diagnostic evaluates in Verbose mode
    String verdict;
    try {
      CekMachine.evaluateWithBudget(applied, cost);
      verdict = "EVAL SUCCESS";
    } catch (RuntimeException e) {
      verdict = "EVAL ERROR — " + e.getMessage();
    }
    var total = cost.total();
    StringBuilder sb = new StringBuilder();
    sb.append(verdict).append('\n');
    sb.append("budget cpu=").append(total.cpu()).append(" mem=").append(total.memory()).append('\n');
    var byCat = cost.tallyByCategory();
    if (byCat != null) {
      sb.append("per-category:\n");
      byCat.forEach(
          (cat, b) ->
              sb.append("  ")
                  .append(cat)
                  .append(" cpu=")
                  .append(b.cpu())
                  .append(" mem=")
                  .append(b.memory())
                  .append('\n'));
    } else {
      sb.append("(per-category tally disabled — set -Dcardano.bean.cek.tally=true)\n");
    }
    appendTraces(sb, traces);
    return sb.toString();
  }

  private static UplcAst.Term dataConst(byte[] data) {
    return new UplcAst.Term.Constant(new UplcAst.Const.DataValue(data));
  }
}
