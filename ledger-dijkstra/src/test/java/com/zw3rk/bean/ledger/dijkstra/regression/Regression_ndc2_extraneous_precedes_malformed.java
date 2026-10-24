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

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.SUB_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.SUB_IN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.guards;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.input;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.inputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.keyHash;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.outputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.parentBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.scriptCredential;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.set;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.transaction;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.validator;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.witnessSet;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.Field;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * NDC-2 x NDC-5: UTXOW runs the missing / extraneous script test ({@code babbageMissingScripts},
 * cardano-ledger pin {@code d93c6546} {@code Dijkstra/Rules/Utxow.hs:277}) ahead of {@code
 * validateScriptsWellFormed} ({@code :301}), so a witness script that nothing needs and that does
 * not deserialise is reported as {@code ExtraneousScriptWitnessesUTXOW} first. In a hierarchy the
 * test is the aggregate over every level, run on the top transaction after the sub-transactions
 * ({@code SUBLEDGERS} precedes the top level's UTXOW), and the top transaction's own
 * well-formedness follows it.
 */
final class Regression_ndc2_extraneous_precedes_malformed {

  private static final WitnessSet.PlutusScript GUARD_SCRIPT =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V4, HexFormat.of().parseHex("4701000022220011"));

  /** A PlutusV4 script that does not deserialise and that nothing needs. */
  private static final WitnessSet.PlutusScript MALFORMED_UNNEEDED =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V4, HexFormat.of().parseHex("4701000022220012"));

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

  private static Field guardingRedeemer() {
    return new Field(
        5,
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(6)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(1_000)
            .writeUInt(1_000_000)
            .toByteArray());
  }

  private static Field plutusV4Witness(WitnessSet.PlutusScript script) {
    return new Field(
        8,
        new CborWriter().writeTag(258).writeArrayHeader(1).writeBytes(script.cbor()).toByteArray());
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

  private static ConwayApplyTxErr firstFailure(byte[] tx) {
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator(utxo())
                    .validate(DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42), -1L, true));
    return refused.structuredError().orElseThrow(() -> refused);
  }

  /** (+) Single level: the guard is served by the reference script; the witness is unneeded. */
  @Test
  void singleLevelReportsExtraneousBeforeMalformed() {
    byte[] body = parentBody(guard(), collateral(), referenceInput());
    byte[] tx =
        transaction(
            body,
            witnessSet(body, guardingRedeemer(), plutusV4Witness(MALFORMED_UNNEEDED)),
            null);
    assertInstanceOf(ConwayApplyTxErr.ExtraneousScripts.class, firstFailure(tx));
  }

  /**
   * (+) Hierarchy: the sub-transaction is guarded (reference script), the TOP transaction carries
   * the unneeded malformed witness script. The aggregate extraneous test wins over the top
   * transaction's own well-formedness.
   */
  @Test
  void hierarchyTopReportsExtraneousBeforeMalformed() {
    byte[] sub = HierarchyWire.body(inputs(SUB_IN), outputs(SUB_COIN), guard(), referenceInput());
    byte[] subTx = transaction(sub, witnessSet(sub, guardingRedeemer()), null);
    byte[] parent = parentBody(subTransactions(subTx), collateral());
    byte[] tx =
        transaction(parent, witnessSet(parent, plutusV4Witness(MALFORMED_UNNEEDED)), null);
    assertInstanceOf(ConwayApplyTxErr.ExtraneousScripts.class, firstFailure(tx));
  }

  /**
   * (-) The rule is kept: a NEEDED witness script that does not deserialise is still malformed (the
   * guard is served by the malformed script itself).
   */
  @Test
  void aNeededMalformedWitnessScriptIsStillMalformed() {
    Field badGuard = guards(scriptCredential(MALFORMED_UNNEEDED.scriptHash()));
    byte[] body = parentBody(badGuard, collateral());
    byte[] tx =
        transaction(
            body,
            witnessSet(body, guardingRedeemer(), plutusV4Witness(MALFORMED_UNNEEDED)),
            null);
    assertInstanceOf(ConwayApplyTxErr.MalformedScripts.class, firstFailure(tx));
  }
}
