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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for the <b>CONWAY-5</b> Low — {@code requireParentStateRules}, the forge/revalidate
 * re-check seam, re-runs value conservation <em>without</em> {@code requireInputs} in front of it,
 * and the conservation fold dereferenced {@code utxo.get(input)} unguarded:
 *
 * <pre>{@code
 * consumed = consumed.add(u64(utxo.get(input).coin())); // present: requireInputs ran first
 * }</pre>
 *
 * <p>That comment holds on the two apply paths but not on this seam, whose own javadoc names the
 * case where an input can be missing — a fact "supplied by a mempool predecessor omitted from the
 * packed subset". The result was a {@link NullPointerException} escaping a seam whose callers catch
 * {@link ValidationException} to drop <em>one</em> transaction, so an unresolvable input aborted the
 * whole packing pass rather than that transaction.
 *
 * <p>The verdict is unchanged in every case — an input outside the UTxO is {@code BadInputsUTxO}
 * upstream regardless ({@code allInputs ⊆ dom utxo}, cardano-ledger 9edd1c66
 * {@code eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:373-375}). This is purely about
 * which exception type carries it.
 */
final class Regression_ar2_conway5_parent_state_recheck_unresolved_input {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0x01), 0);

  /** A pool-registration transaction — the arm {@code requireParentStateRules} re-checks. */
  private static Transaction poolRegistrationTx() {
    Certificates certs = new Certificates(0, 0, true, 0, 0);
    return new Transaction(
        Blake2b.hash256(new byte[] {0x51}),
        List.of(SPENT),
        List.of(),
        0,
        0,
        0,
        certs,
        Transaction.Collateral.NONE);
  }

  @Test
  void theRecheckSeamReportsAnUnresolvedInputAsAValidationFailure() {
    // The seam's UTxO view no longer holds the spent input (the predecessor that produced it was
    // dropped from the packed subset). Before the fix this threw NullPointerException.
    LedgerValidator validator = new LedgerValidator(new HashMap<>());
    Transaction tx = poolRegistrationTx();
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validator.requireParentStateRules(tx),
            "an unresolvable input must surface as a ValidationException, not an NPE");
    assertInstanceOf(
        ConwayApplyTxErr.BadInputsUtxo.class,
        e.structuredError().orElse(null),
        "and it carries the same structured failure requireInputs raises");
  }

  @Test
  void theRecheckSeamIsUnchangedWhenTheInputResolves() {
    // Over-rejection control: with the input present the seam behaves exactly as before.
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(0L));
    LedgerValidator validator = new LedgerValidator(utxo);
    assertDoesNotThrow(() -> validator.requireParentStateRules(poolRegistrationTx()));
  }
}
