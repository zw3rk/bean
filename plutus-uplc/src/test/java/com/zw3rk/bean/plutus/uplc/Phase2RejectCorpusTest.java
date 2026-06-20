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

import com.zw3rk.bean.testkit.RejectCorpus;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * Phase-2 (Plutus) reject corpus — evaluation level (HE-D / HE-D4). Every vector is a script
 * outcome bean's phase-2 must reject: a script that evaluates to {@code (error)}, and a script that
 * exceeds its execution budget. Both surface as a {@link CekMachine.CekException}; in the ledger a
 * {@code CekException} verdict is a failed validator (the tx is phase-2-invalid).
 *
 * <p><b>Scope.</b> These are the <em>evaluation</em>-level reject vectors — the part that exists
 * today and that the live mempool phase-2 enforcement already relies on. The <em>tx</em>-level
 * vectors (wrong redeemer, missing datum, bad {@code script_data_hash}, and the budget measured
 * against the protocol-parameter ceiling) become meaningful only once the block path recomputes
 * {@code is_valid} and the budget accounting is bit-exact — they land with HE-C3 (exact budget +
 * script_data_hash) and HE-C6 (block-path phase-2 enforce, removing the {@code is_valid} trust).
 * Run by {@code make verify-rejects} once those steps wire phase-2 into the block-path gate.
 */
final class Phase2RejectCorpusTest {

  private static UplcAst.Term var(int idx) {
    return new UplcAst.Term.Variable(UplcAst.Name.deBruijn(idx));
  }

  private static UplcAst.Term lam(String n, UplcAst.Term b) {
    return new UplcAst.Term.Lambda(UplcAst.Name.text(n), b);
  }

  private static UplcAst.Term app(UplcAst.Term f, UplcAst.Term a) {
    return new UplcAst.Term.Apply(f, a);
  }

  private static UplcAst.Term conInt(long v) {
    return new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.valueOf(v)));
  }

  @Test
  void rejectsAScriptThatEvaluatesToError() {
    // A validator reducing to (error) is a script failure — the node marks the tx is_valid = false.
    RejectCorpus.expectThrows(
        "phase2/error-term",
        CekMachine.CekException.class,
        "",
        () -> CekMachine.evaluate(new UplcAst.Term.Error()));
  }

  @Test
  void rejectsAScriptThatExceedsItsBudget() {
    // Over-budget is a script failure (the node fails a script that exceeds its declared exUnits).
    // [(lam x x) 42] — a small computation with a known cost; one CPU unit short of it aborts with
    // BudgetExhausted rather than "succeeding" beyond the budget the redeemer paid for.
    UplcAst.Term term = app(lam("x", var(1)), conInt(42));
    ExBudget cost = CekMachine.evaluateWithBudget(term).budget();
    ExBudget tooSmall = new ExBudget(cost.cpu() - 1, cost.memory());
    RejectCorpus.expectThrows(
        "phase2/over-budget",
        CostModel.BudgetExhausted.class,
        "",
        () -> CekMachine.evaluateWithinBudget(term, tooSmall));
  }
}
