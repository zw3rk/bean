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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * L-DISJ-ENABLE (CIP-69): a PlutusV3 script may spend an output that carries no datum.
 *
 * <p>Upstream flags a datum-less script-locked spending input only for {@code lang < PlutusV3}
 * (cardano-ledger {@code a8202cd7f3}, {@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:
 * 269-273}, {@code getInputDataHashesTxBody}); the input then lands in UTXOW's {@code
 * UnspendableUTxONoDatumHash} set. The script-purpose plan rejected every datum-less Plutus spend,
 * which is a false reject for V3 once the plan's owner gate is on.
 */
final class Regression_l_disj_enable_v3_no_datum {

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }

  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 7), 0);

  private static Transaction spending() {
    return new Transaction(
        filled(32, 99),
        List.of(SPENT),
        List.of(),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        false,
        Governance.TxGovernance.EMPTY);
  }

  private static WitnessSet.PlutusScript script(WitnessSet.PlutusScript.Language language) {
    return new WitnessSet.PlutusScript(language, filled(3, 20 + language.ordinal()));
  }

  private static WitnessSet witnesses(WitnessSet.PlutusScript script) {
    WitnessSet.Redeemer spend =
        new WitnessSet.Redeemer(
            WitnessSet.Redeemer.Tag.SPEND, 0, null, new byte[] {(byte) 0xd8, 0x79, (byte) 0x80}, 1,
            1);
    List<WitnessSet.PlutusScript> none = List.of();
    return new WitnessSet(
        List.of(),
        List.of(),
        script.language() == WitnessSet.PlutusScript.Language.V1 ? List.of(script) : none,
        script.language() == WitnessSet.PlutusScript.Language.V2 ? List.of(script) : none,
        script.language() == WitnessSet.PlutusScript.Language.V3 ? List.of(script) : none,
        List.of(),
        List.of(spend));
  }

  private static Map<Transaction.Input, UtxoEntry> datumless(WitnessSet.PlutusScript script) {
    return Map.of(
        SPENT,
        new UtxoEntry(
            10,
            Credential.scriptHash(script.scriptHash()),
            null,
            MultiAsset.EMPTY,
            null,
            null,
            null,
            0));
  }

  /** (+) A V3 spend of a datum-less output is complete; the plan binds no spending datum. */
  @Test
  void v3SpendsADatumlessOutput() {
    WitnessSet.PlutusScript v3 = script(WitnessSet.PlutusScript.Language.V3);
    ScriptPurposePlan.Plan plan =
        assertDoesNotThrow(
            () -> ScriptPurposePlan.enforce(spending(), witnesses(v3), datumless(v3), true));
    assertNull(plan.purposes().get(0).spendingDatum());
  }

  /** (−) V1 and V2 still need a datum: upstream's {@code UnspendableUTxONoDatumHash}. */
  @ParameterizedTest
  @EnumSource(
      value = WitnessSet.PlutusScript.Language.class,
      names = {"V1", "V2"})
  void v1AndV2StillNeedADatum(WitnessSet.PlutusScript.Language language) {
    WitnessSet.PlutusScript script = script(language);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                ScriptPurposePlan.enforce(spending(), witnesses(script), datumless(script), true));
    assertTrue(rejected.getMessage().contains("missing spending datum"), rejected.getMessage());
  }

  /**
   * (regression CN102) the datum-less V1/V2 spend is UTXOW Sum 14 {@code UnspendableUTxONoDatumHash
   * [txin]} (Alonzo {@code Utxow.hs:252}, Conway {@code Utxow.hs:252}), not a message-only reason,
   * and the failure survives the wire.
   */
  @ParameterizedTest
  @EnumSource(
      value = WitnessSet.PlutusScript.Language.class,
      names = {"V1", "V2"})
  void cn102TheRefusalIsTheStructuredUnspendableInput(WitnessSet.PlutusScript.Language language) {
    WitnessSet.PlutusScript script = script(language);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                ScriptPurposePlan.enforce(spending(), witnesses(script), datumless(script), true));
    ConwayApplyTxErr.UnspendableUtxoNoDatumHash failure =
        (ConwayApplyTxErr.UnspendableUtxoNoDatumHash) rejected.structuredError().orElseThrow();
    assertTrue(failure.inputs().equals(List.of(SPENT)), failure.toString());
    assertTrue(
        HardForkApplyTxErrCodec.decodeFirst(HardForkApplyTxErrCodec.encode(failure))
            .orElseThrow()
            instanceof ConwayApplyTxErr.UnspendableUtxoNoDatumHash);
  }
}
