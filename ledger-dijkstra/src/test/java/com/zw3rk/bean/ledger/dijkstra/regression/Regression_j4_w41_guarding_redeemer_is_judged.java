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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * J4, Plutus V4 step L6: under rc-2026w41 a transaction whose witness set carries a guarding
 * redeemer ({@code redeemer_tag} 6) is judged by phase 1, at the top level and in a
 * sub-transaction; under the w36 line it stays deferred.
 *
 * <p><b>The rule.</b> A redeemer key {@code [6, index]} is a {@code DijkstraGuarding} purpose
 * (cardano-ledger pin {@code a8202cd7f3}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:177}; {@code
 * cardano-ledger-conway-1.22.1.0} {@code :158}; {@code 505fa722} {@code :181}), whose script is
 * needed for each script-hash credential of the body's {@code guards} ({@code
 * getDijkstraScriptsNeeded}, pin {@code Dijkstra/UTxO.hs:190-197}, relays {@code :128-135}, {@code
 * 505fa722} {@code :191-198}). Such a transaction is an ordinary transaction of the era: UTXOW and
 * UTXO judge it like any other, and UTXOS runs its scripts (pin {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxos.hs:248}). The guarding script must be
 * PlutusV4 (PlutusV1-V3 refuse a script-hash guard, {@code GuardScriptHashesNotSupported}), and V4
 * runs only from rc-2026w41 ({@code eraMaxLanguage = PlutusV4}, {@code 505fa722} {@code
 * Dijkstra/Scripts.hs:485}; {@code PlutusV3} at the live testnet's {@code d93c6546}, {@code :469}),
 * so the owner's ruling of 2026-10-14 keeps the J4 deferral for w36 and lifts it for W41.
 *
 * <p>The guarding script is a PlutusV4 reference script on a reference input, or a PlutusV4 witness
 * script (key 8); the witness set carries the vkey witness and the guarding redeemer. The validator
 * has no protocol parameters, so the fee, size and minimum-UTxO rules are off; phase 2 is not this
 * validator's (the block path's {@code BlockValidator} runs {@code DijkstraPhase2}).
 */
final class Regression_j4_w41_guarding_redeemer_is_judged {

  /** An 8-byte PlutusV4 script: the script of upstream's rc-2026w41 golden {@code tx.cbor}. */
  private static final WitnessSet.PlutusScript GUARD_SCRIPT =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V4, HexFormat.of().parseHex("4701000022220011"));

  /** The reference input carrying {@link #GUARD_SCRIPT}. */
  private static final byte[] REF_IN = filled(32, 0xC3);

  /** The parent's collateral input. */
  private static final byte[] COLLATERAL_IN = filled(32, 0xD4);

  private static Field guard() {
    return guards(scriptCredential(GUARD_SCRIPT.scriptHash()));
  }

  /** Key 18: the reference input that carries the guarding script. */
  private static Field referenceInput() {
    return new Field(18, set(input(REF_IN)));
  }

  /** Key 13: the parent's collateral. */
  private static Field collateral() {
    return new Field(13, set(input(COLLATERAL_IN)));
  }

  /** Key 5: {@code {[6, 0]: [I 0, [1000, 1000000]]}}, the guarding redeemer of guard 0. */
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

  /** Key 8: {@link #GUARD_SCRIPT} as a witness script. */
  private static Field plutusV4Witness() {
    return plutusV4Witness(GUARD_SCRIPT);
  }

  /** Key 8: {@code script} as a witness script. */
  private static Field plutusV4Witness(WitnessSet.PlutusScript script) {
    return new Field(
        8,
        new CborWriter().writeTag(258).writeArrayHeader(1).writeBytes(script.cbor()).toByteArray());
  }

  /** The parent's input, the sub-transaction's, the collateral and the reference input. */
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

  /** A single-level transaction guarded by the script, its redeemer beside the vkey witness. */
  private static byte[] guardedTopLevel(Field... extra) {
    byte[] body = parentBody(concat(new Field[] {guard(), collateral()}, extra));
    return transaction(body, witnessSet(body, guardingRedeemer()), null);
  }

  /** A hierarchy whose sub-transaction is guarded by the script and carries its redeemer. */
  private static byte[] guardedSubLevel(Field... parentExtra) {
    byte[] sub = HierarchyWire.body(inputs(SUB_IN), outputs(SUB_COIN), guard(), referenceInput());
    byte[] subTx = transaction(sub, witnessSet(sub, guardingRedeemer()), null);
    byte[] parent = parentBody(concat(new Field[] {subTransactions(subTx)}, parentExtra));
    return transaction(parent, witnessSet(parent), null);
  }

  private static Field[] concat(Field[] head, Field[] tail) {
    Field[] all = java.util.Arrays.copyOf(head, head.length + tail.length);
    System.arraycopy(tail, 0, all, head.length, tail.length);
    return all;
  }

  private static void judge(LeiosPrototype generation, byte[] tx) {
    validator(utxo()).validate(DijkstraTx.decodeTransaction(tx, generation), -1L, true);
  }

  // ---- rc-2026w41: judged ---------------------------------------------------------------------

  /** (−) W41, top level: the guarded transaction is judged and accepted by phase 1. */
  @Test
  void w41JudgesATopLevelGuardingRedeemer() {
    assertDoesNotThrow(() -> judge(LeiosPrototype.W42, guardedTopLevel(referenceInput())));
  }

  /**
   * (−) W41, top level: judged means held to the rules. Without the reference input the guarding
   * script is provided nowhere, which UTXOW refuses ({@code MissingScriptWitnessesUTXOW}), not a
   * deferral.
   */
  @Test
  void w41HoldsAGuardedTransactionToItsScriptWitnesses() {
    ValidationException refused =
        assertThrows(ValidationException.class, () -> judge(LeiosPrototype.W42, guardedTopLevel()));
    assertFalse(refused.getMessage().contains("deferred"), refused.getMessage());
    assertInstanceOf(
        ConwayApplyTxErr.MissingScripts.class,
        refused.structuredError().orElse(null),
        refused.getMessage());
  }

  /** (−) W41, sub level: the guarded sub-transaction is judged; the parent pledges collateral. */
  @Test
  void w41JudgesASubLevelGuardingRedeemer() {
    assertDoesNotThrow(() -> judge(LeiosPrototype.W42, guardedSubLevel(collateral())));
  }

  /**
   * (−) W41, sub level: the sub-transaction's guarding redeemer counts as a redeemer of the batch,
   * so a parent without collateral is refused ({@code validateBatchCollateral}, pin {@code
   * Dijkstra/Rules/Utxo.hs:297-315}), not deferred.
   */
  @Test
  void w41CountsASubLevelGuardingRedeemerForTheParentsCollateral() {
    ValidationException refused =
        assertThrows(ValidationException.class, () -> judge(LeiosPrototype.W42, guardedSubLevel()));
    assertFalse(refused.getMessage().contains("deferred"), refused.getMessage());
    assertInstanceOf(
        ConwayApplyTxErr.NoCollateralInputs.class,
        refused.structuredError().orElse(null),
        refused.getMessage());
  }

  /**
   * (−) W41: the guarding script as a PlutusV4 witness script (key 8) instead of a reference script
   * is a witness script like any other ({@code 505fa722} {@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:664}): judged and accepted, at the top
   * level and in a sub-transaction.
   */
  @Test
  void w41JudgesAPlutusV4WitnessGuardScript() {
    byte[] body = parentBody(guard(), collateral());
    byte[] top = transaction(body, witnessSet(body, guardingRedeemer(), plutusV4Witness()), null);
    assertDoesNotThrow(() -> judge(LeiosPrototype.W42, top));

    byte[] sub = HierarchyWire.body(inputs(SUB_IN), outputs(SUB_COIN), guard());
    byte[] subTx = transaction(sub, witnessSet(sub, guardingRedeemer(), plutusV4Witness()), null);
    byte[] parent = parentBody(subTransactions(subTx), collateral());
    assertDoesNotThrow(
        () -> judge(LeiosPrototype.W42, transaction(parent, witnessSet(parent), null)));
  }

  /**
   * (−) W41: a PlutusV4 witness script that no level needs is extraneous ({@code
   * ExtraneousScriptWitnessesUTXOW}, {@code babbageMissingScripts}, {@code 505fa722} {@code
   * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:215-223}), not deferred: here the
   * guard is served by the reference script and the witness script is another, which nothing needs.
   */
  @Test
  void w41RefusesAnUnneededPlutusV4WitnessScript() {
    WitnessSet.PlutusScript unneeded =
        new WitnessSet.PlutusScript(
            WitnessSet.PlutusScript.Language.V4, HexFormat.of().parseHex("4701000022220012"));
    byte[] body = parentBody(guard(), collateral(), referenceInput());
    byte[] tx =
        transaction(body, witnessSet(body, guardingRedeemer(), plutusV4Witness(unneeded)), null);
    ValidationException refused =
        assertThrows(ValidationException.class, () -> judge(LeiosPrototype.W42, tx));
    assertFalse(refused.getMessage().contains("deferred"), refused.getMessage());
    assertInstanceOf(
        ConwayApplyTxErr.ExtraneousScripts.class,
        refused.structuredError().orElse(null),
        refused.getMessage());
  }

  // ---- the w36 line and earlier: deferred, unchanged ------------------------------------------

  /** (+) W35 and W36: the same transactions stay deferred and name the guarding redeemer. */
  @Test
  void beforeW41AGuardingRedeemerStaysDeferred() {
    for (LeiosPrototype before : List.of(LeiosPrototype.NONE, LeiosPrototype.W36)) {
      for (byte[] tx : List.of(guardedTopLevel(referenceInput()), guardedSubLevel(collateral()))) {
        ValidationException deferred =
            assertThrows(ValidationException.class, () -> judge(before, tx), before.toString());
        assertTrue(
            deferred.getMessage().contains("deferred")
                && deferred.getMessage().contains("guarding redeemer"),
            before + ": " + deferred.getMessage());
      }
    }
  }

  /** (+) Without a guarding redeemer a W41 transaction is typed and judged as before. */
  @Test
  void w41WithoutAGuardingRedeemerIsJudgedAsBefore() {
    byte[] body = parentBody();
    byte[] tx = transaction(body, witnessSet(body), null);
    DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42);
    assertTrue(decoded.witnessSet().isPresent());
    assertDoesNotThrow(() -> validator(utxo()).validate(decoded, -1L, true));
  }
}
