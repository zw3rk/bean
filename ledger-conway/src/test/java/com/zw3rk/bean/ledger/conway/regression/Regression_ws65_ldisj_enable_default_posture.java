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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ScriptPurposePlan;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * L-DISJ-ENABLE (owner decision 2026-10-01): the {@link ScriptPurposePlan} family is now enforced
 * by default at mempool admission and forge (count-mode replay over real preview, 5,668 txs, and
 * preprod, 94,040 txs, found zero divergences), while the follow/block path stays COUNT-ONLY.
 * Mirrors {@code ScriptPurposePlanDisjointnessTest} and {@code ScriptPurposePlanCountModeTest}'s
 * fixtures but asserts the NEW defaults with no property set.
 */
final class Regression_ws65_ldisj_enable_default_posture {

  @AfterEach
  void clearProperties() {
    System.clearProperty(ScriptPurposePlan.ENFORCE_PROPERTY);
    System.clearProperty(ScriptPurposePlan.COUNT_PROPERTY);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Input input(int value) {
    return new Transaction.Input(filled(32, value), 0);
  }

  /**
   * Spends AND references {@code shared} (coin 10): the L-DISJ disjointness violation (PV9-10
   * only). The whole 10-coin input is paid as the fee, with no output, so value conservation
   * balances regardless of which path judges it (direct {@code followScriptPlan} or the full {@code
   * applyBlockTransaction} pipeline).
   */
  private static Transaction overlapping(int id, Transaction.Input shared) {
    return new Transaction(
        filled(32, id),
        List.of(shared),
        List.of(),
        10,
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

  @Test
  void mempoolAdmissionRejectsADisjointnessViolationWithNoPropertySet() {
    assertNull(System.getProperty(ScriptPurposePlan.ENFORCE_PROPERTY), "proves the DEFAULT");
    Transaction.Input shared = input(1);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(shared, UtxoEntry.ofCoin(10));
    Mempool mempool = new Mempool(utxo, null, -1, 1 << 20);
    mempool.setProtocolMajor(10); // the disjointRefInputs window is PV9-10

    Mempool.Tx tx = new Mempool.Tx(overlapping(1, shared), new WitnessSet(List.of()), 100);
    assertFalse(
        mempool.add(tx),
        "admission enforces the plan by default: spending ∩ reference is rejected at PV10");
  }

  @Test
  void mempoolAdmissionKillSwitchRevertsToThePreFlipOptInOffShape() {
    System.setProperty(ScriptPurposePlan.ENFORCE_PROPERTY, "false");
    Transaction.Input shared = input(2);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(shared, UtxoEntry.ofCoin(10));
    Mempool mempool = new Mempool(utxo, null, -1, 1 << 20);
    mempool.setProtocolMajor(10);

    Mempool.Tx tx = new Mempool.Tx(overlapping(2, shared), new WitnessSet(List.of()), 100);
    assertTrue(
        mempool.add(tx),
        "the kill-switch (-D"
            + ScriptPurposePlan.ENFORCE_PROPERTY
            + "=false) reverts to the"
            + " pre-flip shape: the family is not even built, so nothing here can reject");
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
  }

  @Test
  void theBlockPathCountsADisjointnessViolationWithNoPropertySet() {
    assertNull(System.getProperty(ScriptPurposePlan.COUNT_PROPERTY), "proves the DEFAULT");
    Transaction.Input shared = input(3);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(shared, UtxoEntry.ofCoin(10));
    LedgerValidator v = new LedgerValidator(utxo);
    v.setProtocolMajor(10);
    // The follow/block path is UNAFFECTED by L-DISJ-ENABLE: scriptPlanEnforce still defaults off
    // (LedgerValidator's own field reads ScriptPurposePlan.enforcementConfigured() unchanged), so
    // applyBlockTransaction neither throws nor rejects — it only counts, via followScriptPlan.
    assertDoesNotThrowButDivergesOnce(v, overlapping(3, shared));
  }

  private static void assertDoesNotThrowButDivergesOnce(LedgerValidator v, Transaction tx) {
    v.applyBlockTransaction(blockTx(tx));
    assertEquals(1, v.scriptPlanJudgedCount(), "the block path now counts by default");
    assertEquals(1, v.scriptPlanDivergenceCount());
  }

  @Test
  void theBlockPathKillSwitchTurnsCountingOffToo() {
    System.setProperty(ScriptPurposePlan.COUNT_PROPERTY, "false");
    Transaction.Input shared = input(4);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(shared, UtxoEntry.ofCoin(10));
    LedgerValidator v = new LedgerValidator(utxo);
    v.setProtocolMajor(10);
    v.applyBlockTransaction(blockTx(overlapping(4, shared)));
    assertEquals(0, v.scriptPlanJudgedCount(), "count mode off: the plan is not even built");
    assertEquals(0, v.scriptPlanDivergenceCount());
  }
}
