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

  private static UplcAst.Term dataConst(byte[] data) {
    return new UplcAst.Term.Constant(new UplcAst.Const.DataValue(data));
  }
}
