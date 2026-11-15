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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * NDC-5 (a), vector 00052: a chain-invalid ({@code is_valid=false}) transaction whose collateral
 * input does not exist is {@code BadInputsUTxO} (UTXO), not the phase-2 tag verdict. cardano-ledger
 * runs {@code feesOK} and {@code validateBadInputsUTxO utxo allInputs} (spend, collateral and
 * reference inputs) in UTXO, below UTXOW and above UTXOS where the {@code is_valid} claim is judged
 * ({@code Babbage/Rules/Utxo.hs} :386-:390 at {@code a8202cd7f3}, :393-:397 at {@code
 * cardano-ledger-conway-1.22.1.0}; {@code Alonzo/Rules/Utxos.hs} :213, :238).
 *
 * <p>Bean used to reach collateral only in {@code applyInvalid}, after the tag-mismatch throw. The
 * split now runs for both {@code is_valid} arms ahead of the phase-2 verdict. No verdict moves: a
 * chain-invalid transaction is rejected on both sides of the move and {@code applyInvalid} re-runs
 * the same read-only check.
 */
final class Regression_ndc5_00052_collateral_bad_input_before_tag_mismatch {

  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0x01), 0);
  private static final Transaction.Input COLLATERAL = new Transaction.Input(filled(32, 0x44), 0);
  private static final byte[] TX_ID = Blake2b.hash256(new byte[] {52, 1});

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction tx() {
    return new Transaction(
        TX_ID,
        List.of(SPENT),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(1_000_000))),
        0,
        0,
        0,
        Certificates.NONE,
        new Transaction.Collateral(List.of(COLLATERAL), null, 0));
  }

  private static LedgerValidator validator(boolean collateralExists) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(2_000_000));
    if (collateralExists) {
      utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000));
    }
    LedgerValidator v = new LedgerValidator(utxo);
    v.setScriptPlanEnforce(true); // the production posture: the tag verdict is judged
    return v;
  }

  private static ConwayBlockBody.BlockTransaction invalid(WitnessSet witnesses) {
    return new ConwayBlockBody.BlockTransaction(
        tx(), filled(20, 0), witnesses, filled(10, 0), null, false);
  }

  private static WitnessSet withRedeemer() {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.SPEND, 0, new byte[] {(byte) 0xF6}, null, 1, 1)));
  }

  @Test
  @DisplayName("(+) redeemer-less chain-invalid tx, collateral missing: BadInputsUTxO names it")
  void missingCollateralIsBadInputsBeforeTheTagMismatch() {
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validator(false).applyBlockTransaction(invalid(new WitnessSet(List.of()))));
    ConwayApplyTxErr.BadInputsUtxo bad =
        assertInstanceOf(ConwayApplyTxErr.BadInputsUtxo.class, e.structuredError().orElse(null));
    assertEquals(List.of(COLLATERAL), bad.inputs());
  }

  @Test
  @DisplayName("(-) same tx with resolvable collateral: still the declared is_valid verdict text")
  void resolvableCollateralKeepsTheTagVerdict() {
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validator(true).applyBlockTransaction(invalid(new WitnessSet(List.of()))));
    assertTrue(e.getMessage().contains("declared is_valid=false"), e.getMessage());
    assertTrue(e.structuredError().isEmpty());
  }

  @Test
  @DisplayName(
      "(-) redeemers-bearing chain-invalid tx, all collateral missing: NoCollateralInputs first")
  void redeemersBearingTxKeepsNoCollateralInputsFirst() {
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validator(false).applyBlockTransaction(invalid(withRedeemer())));
    assertInstanceOf(ConwayApplyTxErr.NoCollateralInputs.class, e.structuredError().orElse(null));
  }
}
