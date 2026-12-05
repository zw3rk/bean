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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * L-DISJ: the plan's input-disjointness check follows upstream {@code disjointRefInputs}
 * (cardano-ledger {@code a8202cd7f3}, {@code Babbage/Rules/Utxo.hs:222-229}): spending ∩ reference
 * is rejected only at protocol majors 9 and 10, and no rule involves collateral.
 */
final class ScriptPurposePlanDisjointnessTest {

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }

  private static Transaction.Input input(int value) {
    return new Transaction.Input(filled(32, value), 0);
  }

  private static Transaction transaction(
      List<Transaction.Input> inputs,
      List<Transaction.Input> refs,
      Transaction.Collateral collateral) {
    return new Transaction(
        filled(32, 99),
        inputs,
        List.of(),
        0,
        0,
        0,
        Certificates.NONE,
        collateral,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        refs,
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        false,
        Governance.TxGovernance.EMPTY);
  }

  private static final WitnessSet NO_WITNESSES = new WitnessSet(List.of());

  /** A key-locked input spent AND referenced: nothing else in the plan can fail. */
  private static Executable spendAndReference(int major) {
    Transaction.Input shared = input(1);
    Transaction tx = transaction(List.of(shared), List.of(shared), Transaction.Collateral.NONE);
    return () -> ScriptPurposePlan.enforce(tx, NO_WITNESSES, Map.of(shared, ofCoin()), true, major);
  }

  private static UtxoEntry ofCoin() {
    return UtxoEntry.ofCoin(10);
  }

  @ParameterizedTest
  @ValueSource(ints = {9, 10})
  void spendingAndReferenceOverlapIsRejectedAtConwayPv9And10(int major) {
    ValidationException rejected =
        assertThrows(ValidationException.class, spendAndReference(major));
    assertInstanceOf(
        ConwayApplyTxErr.BabbageNonDisjointRefInputs.class,
        rejected.structuredError().orElseThrow());
  }

  @ParameterizedTest
  @ValueSource(ints = {7, 8, 11, 12})
  void spendingAndReferenceOverlapIsAcceptedOutsidePv9To10(int major) {
    assertDoesNotThrow(spendAndReference(major), "disjointRefInputs is off at PV" + major);
  }

  @ParameterizedTest
  @ValueSource(ints = {9, 10, 11})
  void collateralOverlapIsNotAnUpstreamRule(int major) {
    Transaction.Input spent = input(2);
    Transaction.Input ref = input(3);
    Map<Transaction.Input, UtxoEntry> utxo = Map.of(spent, ofCoin(), ref, ofCoin());
    Transaction spendIsCollateral =
        transaction(
            List.of(spent), List.of(ref), new Transaction.Collateral(List.of(spent), null, 0));
    Transaction refIsCollateral =
        transaction(
            List.of(spent), List.of(ref), new Transaction.Collateral(List.of(ref), null, 0));
    assertDoesNotThrow(
        () -> ScriptPurposePlan.enforce(spendIsCollateral, NO_WITNESSES, utxo, true, major),
        "spending ∩ collateral");
    assertDoesNotThrow(
        () -> ScriptPurposePlan.enforce(refIsCollateral, NO_WITNESSES, utxo, true, major),
        "reference ∩ collateral");
  }

  @Test
  void unversionedCallersFailClosed() {
    Transaction.Input shared = input(4);
    Transaction tx = transaction(List.of(shared), List.of(shared), Transaction.Collateral.NONE);
    assertThrows(
        ValidationException.class,
        () -> ScriptPurposePlan.enforce(tx, NO_WITNESSES, Map.of(shared, ofCoin()), true));
  }

  /**
   * WB-11: the disjointness window reads the ENACTED major, not the judging era. Upstream's window
   * is the ledger versions 9-10, so on a Conway-born chain at major 8 the overlap stays legal even
   * though the birth-era floor is 9 — the mirror image of the era-indexed rules. The terminal
   * overload routes each major to its own rule.
   */
  @Test
  void disjointnessWindowReadsTheEnactedMajorNotTheEraFloor() {
    Transaction.Input shared = input(6);
    Transaction tx = transaction(List.of(shared), List.of(shared), Transaction.Collateral.NONE);
    Map<Transaction.Input, UtxoEntry> utxo = Map.of(shared, ofCoin());
    // Enacted 8 with a Conway floor: the window (9-10) is closed → no throw.
    assertDoesNotThrow(
        () ->
            ScriptPurposePlan.enforce(
                tx, NO_WITNESSES, utxo, true, 8, Set.of(), Set.of(), null, List.of(), null, 9),
        "enacted 8 with era floor 9: overlap legal");
    // Same call shape at enacted 9: the window is open → the upstream refusal.
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                ScriptPurposePlan.enforce(
                    tx, NO_WITNESSES, utxo, true, 9, Set.of(), Set.of(), null, List.of(), null, 9));
    assertInstanceOf(
        ConwayApplyTxErr.BabbageNonDisjointRefInputs.class,
        rejected.structuredError().orElseThrow());
  }

  /** The LedgerValidator call sites hand the plan the enacted major, not a constant. */
  @Test
  void ledgerValidatorPassesTheEnactedMajor() {
    Transaction.Input shared = input(5);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    // L5: key-locked, so the UTXOW script tests (failing native, TX-10), which upstream runs ahead
    // of the plan's rules, have nothing to say and the plan's PV-gated disjointness rule is what
    // speaks first. A script-locked input with no witness now reports its missing script first.
    utxo.put(shared, new UtxoEntry(10, Credential.keyHash(filled(28, 6)), MultiAsset.EMPTY));
    Transaction tx = transaction(List.of(shared), List.of(shared), Transaction.Collateral.NONE);

    LedgerValidator pv10 = new LedgerValidator(new HashMap<>(utxo));
    pv10.setScriptPlanEnforce(true);
    pv10.setProtocolMajor(10);
    ValidationException at10 =
        assertThrows(
            ValidationException.class, () -> pv10.requireInputsAndWitnesses(tx, NO_WITNESSES));
    assertTrue(at10.getMessage().contains("input sets overlap"), at10.getMessage());

    LedgerValidator pv11 = new LedgerValidator(new HashMap<>(utxo));
    pv11.setScriptPlanEnforce(true);
    pv11.setProtocolMajor(11);
    ValidationException at11 =
        assertThrows(
            ValidationException.class, () -> pv11.requireInputsAndWitnesses(tx, NO_WITNESSES));
    assertTrue(
        !at11.getMessage().contains("input sets overlap")
            && at11.getMessage().contains("missing required vkey witness"),
        "at PV11 the overlap is legal, so the next UTXOW rule speaks: " + at11.getMessage());
  }
}
