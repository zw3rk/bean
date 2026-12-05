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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.guards;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.input;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.keyHash;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.parentBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.scriptCredential;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.set;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.transaction;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.validator;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.witnessSet;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ScriptPurposePlan;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.Field;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * PLT-3 — a transaction carrying guards (or a guarding redeemer) used to disable the whole
 * script-purpose plan for its level ({@code disableScriptPlanIfGuarded}), dropping the phase-1
 * redeemer checks (purpose binding, missing-redeemer, extraneous-redeemer) and the datum-set
 * checks on guarded transactions.
 *
 * <p>Oracle: upstream judges guarding purposes like any other ({@code getDijkstraScriptsNeeded =
 * getConwayScriptsNeeded <> guarding}, {@code Dijkstra/Rules/Utxo.hs}): a guarded transaction is
 * an ordinary transaction of the era, so the plan stays on and now covers the GUARD needs. Each
 * fixture below is accepted by the pre-fix validator (the plan was off) and rejected by the fixed
 * one, for the named plan reason.
 */
final class Regression_sec_plt3_guarded_levels_keep_plan_enforcement {

  /** The J4 golden PlutusV4 guard script. */
  private static final WitnessSet.PlutusScript GUARD_SCRIPT =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V4, HexFormat.of().parseHex("4701000022220011"));

  private static final byte[] REF_IN = filled(32, 0xC3);
  private static final byte[] COLLATERAL_IN = filled(32, 0xD4);

  private static Field guard() {
    return guards(scriptCredential(GUARD_SCRIPT.scriptHash()));
  }

  private static Field referenceInput() {
    return new Field(18, set(input(REF_IN)));
  }

  private static Field collateral() {
    return new Field(13, set(input(COLLATERAL_IN)));
  }

  /** Key 5: {@code {[6, 0]: [I 0, [1000, 1000000]]}}, the guarding redeemer of guard 0. */
  private static Field guardingRedeemer() {
    return new Field(5, redeemerMap(redeemerKey(6, 0)));
  }

  /** Key 5: the guarding redeemer plus an extra SPEND redeemer no need consumes. */
  private static Field guardPlusSpendRedeemers() {
    return new Field(5, redeemerMap(redeemerKey(6, 0), redeemerKey(0, 0)));
  }

  private static byte[] redeemerKey(int tag, int index) {
    return new CborWriter().writeArrayHeader(2).writeUInt(tag).writeUInt(index).toByteArray();
  }

  private static byte[] redeemerMap(byte[]... keys) {
    CborWriter w = new CborWriter().writeMapHeader(keys.length);
    for (byte[] key : keys) {
      w.writeEncoded(key)
          .writeArrayHeader(2)
          .writeUInt(0)
          .writeArrayHeader(2)
          .writeUInt(1_000)
          .writeUInt(1_000_000);
    }
    return w.toByteArray();
  }

  private static Map<Transaction.Input, UtxoEntry> utxo() {
    Map<Transaction.Input, UtxoEntry> utxo = HierarchyWire.utxo();
    Credential payment = Credential.keyHash(keyHash());
    utxo.put(
        new Transaction.Input(COLLATERAL_IN, 0),
        new UtxoEntry(2_000_000L, payment, MultiAsset.EMPTY));
    utxo.put(
        new Transaction.Input(REF_IN, 0),
        new UtxoEntry(2_000_000L, payment, MultiAsset.EMPTY, GUARD_SCRIPT));
    return utxo;
  }

  private static void judge(byte[] tx) {
    validator(utxo()).validate(DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42), -1L, true);
  }

  /**
   * The plan itself is opt-in ({@code -Dcardano.bean.script-plan.enforceUnraised}); the defect was
   * that opting in still left guarded levels unjudged. These tests opt in, so the pre-fix
   * validator accepts (the plan was forced off) and the fixed one judges.
   */
  private String previousPlanProperty;

  @BeforeEach
  void enablePlanEnforcement() {
    previousPlanProperty =
        System.setProperty(ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY, "true");
  }

  @AfterEach
  void resetPlanEnforcement() {
    if (previousPlanProperty == null) {
      System.clearProperty(ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY);
    } else {
      System.setProperty(ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY, previousPlanProperty);
    }
  }

  @Test
  void guardedLevelWithAllNeedsMetIsStillAccepted() {
    byte[] body = parentBody(guard(), collateral(), referenceInput());
    byte[] tx = transaction(body, witnessSet(body, guardingRedeemer()), null);
    judge(tx);
  }

  @Test
  void extraneousRedeemerOnGuardedLevelIsRejected() {
    byte[] body = parentBody(guard(), collateral(), referenceInput());
    byte[] tx = transaction(body, witnessSet(body, guardPlusSpendRedeemers()), null);
    ValidationException refused = assertThrows(ValidationException.class, () -> judge(tx));
    assertFalse(refused.getMessage().contains("deferred"), refused.getMessage());
    assertInstanceOf(
        ConwayApplyTxErr.ExtraneousRedeemers.class,
        refused.structuredError().orElse(null),
        refused.getMessage());
  }

  @Test
  void missingGuardRedeemerIsRejected() {
    byte[] body = parentBody(guard(), collateral(), referenceInput());
    byte[] tx = transaction(body, witnessSet(body), null);
    ValidationException refused = assertThrows(ValidationException.class, () -> judge(tx));
    assertFalse(refused.getMessage().contains("deferred"), refused.getMessage());
    assertTrue(
        refused.getMessage().contains("missing redeemer"),
        () -> "expected the restored MissingRedeemers verdict, got: " + refused.getMessage());
  }
}
