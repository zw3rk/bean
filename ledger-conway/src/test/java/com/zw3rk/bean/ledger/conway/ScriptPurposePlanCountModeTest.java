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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * L-DISJ count mode. L-DISJ-ENABLE (owner decision 2026-10-01, WS65): the block path now counts by
 * default ({@link ScriptPurposePlan#countConfigured()} is a kill-switch — {@code
 * -Dcardano.bean.script-plan.count=false} turns counting off). With count mode on, the block path
 * builds the plan, records a failure, and does not reject. Enforcement still rejects.
 */
final class ScriptPurposePlanCountModeTest {

  @AfterEach
  void clearCountProperty() {
    System.clearProperty(ScriptPurposePlan.COUNT_PROPERTY);
  }

  @Test
  void countModeOffDoesNotBuildThePlan() {
    // Owner approval 2026-10-01 (WS65 pinned defaults): count mode now defaults ON, so this
    // test's own intent (count mode OFF) must set the kill-switch explicitly rather than clear
    // the property (clearing now means "on"). The @AfterEach above restores it after the test.
    System.setProperty(ScriptPurposePlan.COUNT_PROPERTY, "false");
    LedgerValidator validator = validator();
    assertDoesNotThrow(() -> validator.followScriptPlan(overlapping(), noWitnesses()));
    assertEquals(0, validator.scriptPlanJudgedCount());
    assertEquals(0, validator.scriptPlanDivergenceCount());
    assertTrue(validator.scriptPlanDivergenceDetails().isEmpty());
  }

  @Test
  void countModeRecordsDisjointnessWithoutRejecting() {
    System.setProperty(ScriptPurposePlan.COUNT_PROPERTY, "true");
    LedgerValidator validator = validator();
    assertDoesNotThrow(() -> validator.followScriptPlan(overlapping(), noWitnesses()));
    assertEquals(1, validator.scriptPlanJudgedCount(), "the plan was built");
    assertEquals(1, validator.scriptPlanDivergenceCount());
    String detail = validator.scriptPlanDivergenceDetails().get(0);
    assertTrue(detail.contains("input sets overlap"), detail);
    assertTrue(detail.contains("in tx "), detail);
  }

  @Test
  void enforcementStillRejectsWhenCountModeIsAlsoOn() {
    System.setProperty(ScriptPurposePlan.COUNT_PROPERTY, "true");
    LedgerValidator validator = validator();
    validator.setScriptPlanEnforce(true);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> validator.followScriptPlan(overlapping(), noWitnesses()));
    assertTrue(rejected.getMessage().contains("input sets overlap"), rejected.getMessage());
  }

  private static WitnessSet noWitnesses() {
    return new WitnessSet(List.of());
  }

  private static LedgerValidator validator() {
    Transaction.Input shared = input(1);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(shared, UtxoEntry.ofCoin(10));
    LedgerValidator validator = new LedgerValidator(utxo);
    validator.setProtocolMajor(10);
    validator.setScriptPlanEnforce(false);
    return validator;
  }

  private static Transaction overlapping() {
    Transaction.Input shared = input(1);
    return new Transaction(
        filled(32, 99),
        List.of(shared),
        List.of(),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(shared),
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        false,
        Governance.TxGovernance.EMPTY);
  }

  private static Transaction.Input input(int value) {
    return new Transaction.Input(filled(32, value), 0);
  }

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
