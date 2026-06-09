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

import com.zw3rk.bean.plutus.uplc.ExBudget;
import java.util.BitSet;
import java.util.List;

/**
 * Bridge between the ledger and the UPLC evaluator for phase-2 script validation.
 *
 * <p>This is the seam between M2 (ledger) and M5.2 (UPLC evaluator). Full
 * ScriptContext construction and per-redeemer evaluation will be wired in
 * follow-up work. For now, scripts are deferred-authorized — always pass.
 */
public final class Phase2Validator {

  private Phase2Validator() {}

  /**
   * Evaluate all Plutus scripts required by a transaction.
   *
   * @return the result (currently always valid — deferred-auth stub)
   */
  public static Result evaluateScripts(
      Transaction tx,
      WitnessSet witnessSet,
      ProtocolParams pparams) {

    // TODO M5.3: Full implementation will:
    // 1. Resolve scripts from witness set / reference inputs
    // 2. Construct ScriptContext per redeemer purpose (spending/minting/etc.)
    // 3. Parse UPLC programs from script CBOR
    // 4. Evaluate with CekMachine.evaluateWithBudget()
    // 5. Check ex-unit budgets against pparams.maxTxExUnits/maxBlockExUnits
    // 6. Return which redeemers failed

    return new Result(true, List.of(), ExBudget.ZERO, new BitSet());
  }

  /** The result of phase-2 script evaluation. */
  public record Result(
      boolean valid,
      List<String> errors,
      ExBudget budgetUsed,
      BitSet failedRedeemers
  ) {}
}
