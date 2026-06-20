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

import com.zw3rk.bean.testkit.RejectCorpus;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Phase-1 ledger reject corpus (HE-D / HE-D3). Every vector is a transaction bean's phase-1 must
 * reject; {@link LedgerValidator#applyTransaction} throws {@link ValidationException} for each. Run
 * by {@code make verify-rejects}; gates the phase-1 enforce-flip (HE-B6).
 *
 * <p>HE-D1 seeds the structural double-spend vector (spending an input absent from the UTxO). HE-D3
 * fills in one vector per remaining rule class: value-not-conserved, fee-too-small, max-tx-size,
 * max-val-size, missing/extraneous/bad witness, wrong-network output, expired validity interval,
 * duplicate inputs, metadata &gt; 64 B — each tightening the expected reason/verdict class.
 */
final class Phase1RejectCorpusTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  // A no-credential (bootstrap) output: spendable without a vkey witness or script, keeping a
  // vector focused on the one rule it exercises.
  private static Transaction.Output output(long coin) {
    return new Transaction.Output(filled(29, 0x00), Transaction.Value.ada(coin));
  }

  @Test
  void rejectsSpendingAnInputNotInTheUtxo() {
    Transaction.Input missing = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction tx = new Transaction(new byte[32], List.of(missing), List.of(output(1_000_000)), 0);
    // Empty UTxO: the input cannot be resolved -> BadInputsUTxO. requireInputs() is the first check
    // in applyTransaction, so an empty witness set is sufficient to exercise it.
    LedgerValidator validator = new LedgerValidator(Map.of());
    RejectCorpus.expectThrows(
        "phase1/BadInputsUTxO",
        ValidationException.class,
        "",
        () -> validator.applyTransaction(tx, new WitnessSet(List.of())));
  }
}
